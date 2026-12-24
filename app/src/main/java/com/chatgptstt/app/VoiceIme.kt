package com.chatgptstt.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors

/** Voice keyboard: listens as soon as it opens, types the text, then returns to the previous keyboard. */
class VoiceIme : InputMethodService() {
    private val IDLE_TEXT = "Tap the mic to speak"
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var recorder: Recorder? = null
    private var startMs = 0L
    private var busy = false
    private var session = 0

    private lateinit var status: TextView
    private lateinit var wave: WaveformView
    private lateinit var mic: FrameLayout
    private lateinit var micIcon: ImageView
    private lateinit var spinner: ProgressBar

    private val green = Color.parseColor("#3FB950")
    private val red = Color.parseColor("#F85149")

    private val tick = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            val ms = SystemClock.elapsedRealtime() - startMs
            wave.pushAmplitude(r.maxAmplitude())
            status.text = "Listening  %d:%02d  ·  tap to finish".format(ms / 60000, ms / 1000 % 60)
            if (ms >= 120_000) finishRecording() else main.postDelayed(this, 80)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun key(label: String, onTap: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 16f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        background = shape(Color.parseColor("#21262D"), 10)
        isClickable = true
        setOnClickListener { onTap() }
    }

    private fun row(vararg keys: Pair<View, Float>) = LinearLayout(this).apply {
        keys.forEach { (view, weight) ->
            addView(view, LinearLayout.LayoutParams(0, dp(46), weight).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
    }

    override fun onCreateInputView(): View {
        status = TextView(this).apply {
            setTextColor(Color.parseColor("#C9D1D9"))
            textSize = 14f
            gravity = Gravity.CENTER
        }
        wave = WaveformView(this)
        micIcon = ImageView(this)
        spinner = ProgressBar(this).apply { visibility = View.GONE }
        mic = FrameLayout(this).apply {
            contentDescription = "Microphone"
            addView(micIcon, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
            addView(spinner, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
            setOnClickListener { if (recorder != null) finishRecording() else startRecording() }
        }
        idle(IDLE_TEXT)

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            setPadding(dp(8), dp(8), dp(8), dp(10))
            addView(row(key("⌨ Back") { cancel(); goBack() } to 1f, status to 3f))
            addView(wave, LinearLayout.LayoutParams(-1, dp(44)))
            addView(mic, LinearLayout.LayoutParams(dp(92), dp(92)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(6), 0, dp(12))
            })
            addView(row(
                key("✕") { cancel(); idle("Cancelled. Tap the mic to retry") } to 1f,
                key("space") { currentInputConnection?.commitText(" ", 1) } to 2.5f,
                key("⌫") { sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) } to 1f,
                key("⏎") { if (!sendDefaultEditorAction(true)) sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER) } to 1f
            ))
        }
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (recorder != null || busy) return
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        val password = variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        if (password) idle("Password field: tap the mic if you want to speak") else startRecording()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        if (recorder != null) cancel()
        session++ // a late transcript must not land in another field
    }

    override fun onDestroy() {
        cancel()
        io.shutdown()
        super.onDestroy()
    }

    private fun openApp(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun startRecording() {
        if (busy || recorder != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            idle("Microphone permission needed")
            openApp("Tap Keyboard in ChatGPT STT to allow the microphone")
            return
        }
        if (!SessionStore(this).hasUsableToken()) {
            idle("Sign in first")
            openApp("Sign in to use voice typing")
            return
        }
        val r = Recorder(this)
        try {
            r.start()
        } catch (e: Exception) {
            idle("Mic unavailable. Tap to retry")
            return
        }
        recorder = r
        startMs = SystemClock.elapsedRealtime()
        mic.background = shape(red, 46)
        micIcon.setImageResource(R.drawable.ic_stop)
        mic.keepScreenOn = true
        wave.setActive(true, red)
        main.post(tick)
    }

    private fun finishRecording() {
        val r = recorder ?: return
        recorder = null
        main.removeCallbacks(tick)
        val ms = SystemClock.elapsedRealtime() - startMs
        val file = r.stop()
        val spec = r.spec
        if (file == null || spec == null || ms < 350) {
            file?.delete()
            idle("Too short. Tap to retry")
            return
        }
        idle("Transcribing…")
        busy = true
        mic.background = shape(Color.parseColor("#30363D"), 46)
        micIcon.visibility = View.GONE
        spinner.visibility = View.VISIBLE

        val store = SessionStore(this)
        runCatching {
            TranscribeApi.userAgent = WebSettings.getDefaultUserAgent(this)
                .replace("; wv", "").replace(" Version/4.0", "").trim()
        }
        val language = store.languageCode
        val cookies = SessionStore.currentCookies()
        val token = store.accessToken
        val accountId = store.accountId
        val deviceId = store.deviceId
        val clientSession = store.clientSessionJson()
        val mySession = session
        io.execute {
            val result = runCatching {
                TranscribeApi.transcribe(
                    file, spec.fileName, spec.mimeType, language, token, accountId, deviceId,
                    clientSession, language.ifBlank { Locale.getDefault().toLanguageTag() }, cookies
                )
            }
            file.delete()
            main.post {
                busy = false
                result.onSuccess {
                    deliver(it.text.trim(), mySession)
                }.onFailure {
                    if (it is TranscribeApi.SessionExpiredException) {
                        store.clearAuth()
                        openApp("Session expired. Open ChatGPT STT to refresh it")
                    }
                    idle("Failed: ${it.message}. Tap to retry")
                }
            }
        }
    }

    private fun deliver(text: String, mySession: Int) {
        if (text.isEmpty()) return idle("Heard nothing. Tap to retry")
        val input = currentInputConnection
        if (mySession != session || input == null) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Transcript", text))
            Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
            return idle(IDLE_TEXT)
        }
        val before = input.getTextBeforeCursor(1, 0)
        val space = if (before.isNullOrEmpty() || before.last().isWhitespace()) "" else " "
        input.commitText(space + text, 1)
        idle(IDLE_TEXT)
        goBack()
    }

    private fun goBack() {
        if (!switchToPreviousInputMethod()) {
            getSystemService(InputMethodManager::class.java).showInputMethodPicker()
        }
    }

    private fun cancel() {
        main.removeCallbacks(tick)
        recorder?.cancel()
        recorder = null
        session++
        if (::status.isInitialized) idle(IDLE_TEXT)
    }

    private fun idle(message: String) {
        status.text = message
        mic.background = shape(green, 46)
        mic.keepScreenOn = false
        micIcon.visibility = View.VISIBLE
        micIcon.setImageResource(R.drawable.ic_mic)
        spinner.visibility = View.GONE
        wave.setActive(false, green)
    }
}
