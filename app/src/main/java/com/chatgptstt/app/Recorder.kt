package com.chatgptstt.app

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File
import java.io.IOException

/**
 * Records the microphone to a file in cacheDir.
 *
 * Primary format matches what the web app uploads: WebM/Opus ("audio.webm",
 * "audio/webm"). On devices where the platform MediaRecorder cannot mux WebM/Opus
 * we fall back to MP4/AAC ("audio.m4a", "audio/mp4").
 */
class Recorder(private val context: Context) {

    data class Spec(val fileName: String, val mimeType: String)

    private var mediaRecorder: MediaRecorder? = null

    var file: File? = null
        private set

    var spec: Spec? = null
        private set

    /** Starts recording. Throws IOException if no format/encoder combination works. */
    @Throws(IOException::class)
    fun start(): Spec {
        val dir = context.cacheDir
        tryStart(dir, "audio.webm", "audio/webm", webm = true)?.let { return it }
        tryStart(dir, "audio.m4a", "audio/mp4", webm = false)?.let { return it }
        throw IOException("No supported audio encoder on this device.")
    }

    private fun tryStart(dir: File, name: String, mime: String, webm: Boolean): Spec? {
        val f = File(dir, name)
        if (f.exists()) f.delete()

        @Suppress("DEPRECATION")
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            MediaRecorder()
        }

        return try {
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            if (webm) {
                rec.setOutputFormat(MediaRecorder.OutputFormat.WEBM)
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
                rec.setAudioChannels(1)
                rec.setAudioSamplingRate(48_000)
                rec.setAudioEncodingBitRate(64_000)
            } else {
                rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioChannels(1)
                rec.setAudioSamplingRate(44_100)
                rec.setAudioEncodingBitRate(96_000)
            }
            rec.setOutputFile(f.absolutePath)
            rec.prepare()
            rec.start()
            mediaRecorder = rec
            file = f
            Spec(name, mime).also { spec = it }
        } catch (_: Throwable) {
            runCatching { rec.release() }
            runCatching { f.delete() }
            null
        }
    }

    /**
     * Stops recording and returns the finished file, or null if stopping failed or the
     * output is unusably small. The MediaRecorder is always released.
     */
    fun stop(): File? {
        val rec = mediaRecorder ?: return null
        val f = file
        mediaRecorder = null
        var ok = true
        try {
            rec.stop()
        } catch (_: Throwable) {
            ok = false
        }
        runCatching { rec.release() }
        if (!ok || f == null || !f.exists() || f.length() < 256L) {
            runCatching { f?.delete() }
            return null
        }
        return f
    }

    fun maxAmplitude(): Int = runCatching { mediaRecorder?.maxAmplitude ?: 0 }.getOrDefault(0)

    /** Aborts the recording and removes the partial file. */
    fun cancel() {
        val rec = mediaRecorder
        mediaRecorder = null
        if (rec != null) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        runCatching { file?.delete() }
    }
}
