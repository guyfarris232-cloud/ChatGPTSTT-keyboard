package com.chatgptstt.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Client for ChatGPT's dictation endpoint, reconstructed from the captured browser session:
 *
 *   POST https://chatgpt.com/backend-api/transcribe
 *   Authorization: Bearer <accessToken from /api/auth/session or #client-bootstrap>
 *   ChatGPT-Account-Id: <chatgpt_account_id claim>
 *   Content-Type: multipart/form-data; boundary=----codex-upload-<uuid>
 *   parts: file (audio.webm / audio/webm) and optional language (ISO-639-1)
 *   -> {"text":"...","asset_pointer":"sediment://...","asset_ttl":"30d","asset_format":"webm"}
 *
 * The same headers the web client sends (oai-client-session, oai-did, oai-language,
 * originator, codex webview markers) are included so Cloudflare/ChatGPT accept the call.
 */
object TranscribeApi {
    const val ORIGIN = "https://chatgpt.com"
    const val TRANSCRIBE_URL = "$ORIGIN/backend-api/transcribe"

    const val MAX_AUDIO_BYTES = 25_000_000L

    private const val CONNECT_TIMEOUT_MS = 30_000
    private const val READ_TIMEOUT_MS = 180_000
    private const val TRANSPORT_ATTEMPTS = 2
    private const val RETRY_DELAY_MS = 500L

    /**
     * Chrome-on-Android style user agent (no "; wv" / "Version/4.0" markers), matching the
     * captured session as closely as possible.
     */
    @Volatile
    var userAgent: String =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/126.0.0.0 Mobile Safari/537.36"

    data class Transcription(
        val text: String,
        val assetPointer: String,
        val assetFormat: String
    )

    class ApiException(val httpCode: Int, message: String) : IOException(message)
    class SessionExpiredException(message: String) : IOException(message)

    private class HttpResult(val code: Int, val body: String)

    /**
     * Uploads a recording and returns the transcript. Retries one network failure, and
     * 408/429/5xx responses, like the browser client. Throws SessionExpiredException on
     * HTTP 401 so the caller can refresh the token from the WebView and retry once.
     */
    fun transcribe(
        file: File,
        fileName: String,
        mimeType: String,
        languageCode: String,
        accessToken: String,
        accountId: String,
        deviceId: String,
        clientSessionJson: String,
        oaiLanguage: String,
        cookies: String
    ): Transcription {
        if (accessToken.isBlank()) throw SessionExpiredException("Not signed in.")
        if (!file.exists() || file.length() == 0L) {
            throw ApiException(0, "The recording file is missing.")
        }
        if (file.length() > MAX_AUDIO_BYTES) {
            throw ApiException(413, "The audio is too large.")
        }

        var transportAttempts = 0
        while (true) {
            val resp: HttpResult = try {
                postAudio(
                    file, fileName, mimeType, languageCode, accessToken, accountId,
                    deviceId, clientSessionJson, oaiLanguage, cookies
                )
            } catch (e: IOException) {
                if (transportAttempts < TRANSPORT_ATTEMPTS - 1) {
                    transportAttempts++
                    sleepQuietly(RETRY_DELAY_MS)
                    continue
                }
                throw IOException("Network error: ${e.message ?: "request failed"}", e)
            }

            if (resp.code in 200..299) {
                return parseSuccess(resp.body)
            }

            if (resp.code == 401) {
                throw SessionExpiredException(
                    errorFromBody(resp.body) ?: "Session expired (HTTP 401)."
                )
            }

            val retryable = resp.code == 408 || resp.code == 429 || resp.code >= 500
            if (retryable && transportAttempts < TRANSPORT_ATTEMPTS - 1) {
                transportAttempts++
                sleepQuietly(RETRY_DELAY_MS)
                continue
            }

            throw ApiException(
                resp.code,
                errorFromBody(resp.body) ?: "Transcription failed (HTTP ${resp.code})."
            )
        }
    }

    // ---------------------------------------------------------------------------------------

    private fun parseSuccess(body: String): Transcription {
        if (body.isBlank()) throw ApiException(200, "The server returned an empty response.")
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (json != null) {
            if (json.has("text") && !json.isNull("text")) {
                return Transcription(
                    text = json.optString("text", ""),
                    assetPointer = json.optString("asset_pointer", ""),
                    assetFormat = json.optString("asset_format", "")
                )
            }
            val err = errorFromJson(json)
            if (err != null && (json.has("error") || json.has("detail") || json.has("message"))) {
                throw ApiException(200, err)
            }
            throw ApiException(200, "Unexpected server response.")
        }
        // Some proxies return plain text instead of the JSON wrapper.
        val plain = body.trim()
        if (plain.isNotEmpty()) return Transcription(plain, "", "")
        throw ApiException(200, "The server returned an empty response.")
    }

    private fun postAudio(
        file: File,
        fileName: String,
        mimeType: String,
        languageCode: String,
        accessToken: String,
        accountId: String,
        deviceId: String,
        clientSessionJson: String,
        oaiLanguage: String,
        cookies: String
    ): HttpResult {
        // Matches the captured boundary style: ----codex-upload-<uuid> (body lines add "--").
        val boundary = "----codex-upload-" + UUID.randomUUID()
        val fileHeader = (
            "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n" +
                "Content-Type: $mimeType\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        val languagePart = if (languageCode.isNotBlank()) (
            "\r\n--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"language\"\r\n\r\n" +
                languageCode + "\r\n"
            ).toByteArray(Charsets.UTF_8) else "\r\n".toByteArray(Charsets.UTF_8)
        val closing = "--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val totalLength = fileHeader.size.toLong() + file.length() +
            languagePart.size.toLong() + closing.size.toLong()

        val conn = URL(TRANSCRIBE_URL).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.doOutput = true
            conn.useCaches = false
            conn.instanceFollowRedirects = false

            safeHeader(conn, "Accept", "application/json")
            safeHeader(conn, "Authorization", "Bearer $accessToken")
            if (accountId.isNotBlank()) {
                safeHeader(conn, "ChatGPT-Account-Id", accountId)
            }
            safeHeader(conn, "Content-Type", "multipart/form-data; boundary=$boundary")
            safeHeader(conn, "oai-client-session", clientSessionJson)
            safeHeader(conn, "oai-device-id", deviceId)
            safeHeader(conn, "oai-did", deviceId)
            safeHeader(conn, "oai-language", oaiLanguage)
            safeHeader(conn, "originator", "Codex Browser")
            safeHeader(conn, "x-openai-codex-window-type", "browser")
            safeHeader(conn, "x-openai-web-frontend", "codex_webview")
            safeHeader(conn, "x-openai-rate-limit-join-workspace", "1")
            safeHeader(conn, "x-openai-rejoin-pro-cta", "1")
            safeHeader(conn, "User-Agent", userAgent)
            safeHeader(conn, "Origin", ORIGIN)
            safeHeader(conn, "Referer", "$ORIGIN/")
            if (cookies.isNotBlank()) safeHeader(conn, "Cookie", cookies)

            conn.setFixedLengthStreamingMode(totalLength)
            conn.connect()
            conn.outputStream.use { out ->
                out.write(fileHeader)
                file.inputStream().use { input -> input.copyTo(out, 16 * 1024) }
                out.write(languagePart)
                out.write(closing)
                out.flush()
            }
            val code = conn.responseCode
            return HttpResult(code, readBody(conn, code))
        } finally {
            conn.disconnect()
        }
    }

    /** Some JDK header names are restricted; never let one abort the whole request. */
    private fun safeHeader(conn: HttpURLConnection, name: String, value: String) {
        try {
            conn.setRequestProperty(name, value)
        } catch (_: IllegalArgumentException) {
            // Ignore restricted header; the request can still proceed.
        }
    }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        val stream: InputStream? = if (code in 200..299) conn.inputStream else conn.errorStream
        if (stream == null) return ""
        return stream.use { input ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                total += n
                if (total > 4_000_000) break
                buffer.write(chunk, 0, n)
            }
            buffer.toString("UTF-8")
        }
    }

    private fun errorFromBody(body: String): String? {
        if (body.isBlank()) return null
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: return body.trim().take(300)
        return errorFromJson(json) ?: body.trim().take(300)
    }

    private fun errorFromJson(json: JSONObject?): String? {
        if (json == null) return null
        for (key in listOf("detail", "message", "error", "text")) {
            if (!json.has(key) || json.isNull(key)) continue
            val value = json.opt(key)
            val text = when (value) {
                is String -> value
                is JSONArray -> {
                    val parts = ArrayList<String>()
                    for (i in 0 until value.length()) parts.add(value.optString(i))
                    parts.joinToString("; ")
                }
                is JSONObject -> value.optString("message", value.toString())
                else -> value?.toString() ?: ""
            }.trim()
            if (text.isNotEmpty()) return text.take(500)
        }
        return null
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
