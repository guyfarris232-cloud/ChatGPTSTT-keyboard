package com.chatgptstt.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        private const val HOME_URL = "https://chatgpt.com/"
        private const val REQ_RECORD_AUDIO = 101
        private const val REQ_KEYBOARD_MIC = 102
        private const val MAX_RECORD_MS = 120_000L
        private const val MIN_RECORD_MS = 350L
        private const val SYNC_TIMEOUT_MS = 15_000L
    }

    private enum class RecState { IDLE, RECORDING, TRANSCRIBING }
    private data class PendingRecording(val file: File, val fileName: String, val mimeType: String)

    private lateinit var prefs: SessionStore
    private lateinit var webContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var webProgress: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var spLanguage: Spinner
    private lateinit var btnRecord: TextView
    private lateinit var etTranscript: EditText

    private val mainHandler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private val languages = listOf(
        "Auto detect" to "",
        "English" to "en",
        "فارسی (Persian)" to "fa",
        "العربية (Arabic)" to "ar",
        "Türkçe (Turkish)" to "tr",
        "Русский (Russian)" to "ru",
        "Español (Spanish)" to "es",
        "Français (French)" to "fr",
        "Deutsch (German)" to "de",
        "中文 (Chinese)" to "zh",
        "हिन्दी (Hindi)" to "hi",
        "اردو (Urdu)" to "ur",
        "日本語 (Japanese)" to "ja",
        "한국어 (Korean)" to "ko",
        "Português (Portuguese)" to "pt",
        "Italiano (Italian)" to "it"
    )

    private val languageByCode = mapOf(
        "en" to "en-US",
        "fa" to "fa-IR",
        "ar" to "ar-SA",
        "tr" to "tr-TR",
        "ru" to "ru-RU",
        "es" to "es-ES",
        "fr" to "fr-FR",
        "de" to "de-DE",
        "zh" to "zh-CN",
        "hi" to "hi-IN",
        "ur" to "ur-PK",
        "ja" to "ja-JP",
        "ko" to "ko-KR",
        "pt" to "pt-BR",
        "it" to "it-IT"
    )

    private var recState = RecState.IDLE
    private var recorder: Recorder? = null
    private var recordStartMs = 0L
    private var tickRunnable: Runnable? = null

    private var currentSyncSeq = 0
    private var pendingSync = false
    private var manualSync = false
    private var pendingRecording: PendingRecording? = null
    private var retriedAfterAuth = false

    // ---------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = SessionStore(this)

        webContainer = findViewById(R.id.webContainer)
        webView = findViewById(R.id.webView)
        webProgress = findViewById(R.id.webProgress)
        tvStatus = findViewById(R.id.tvStatus)
        spLanguage = findViewById(R.id.spLanguage)
        btnRecord = findViewById(R.id.btnRecord)
        etTranscript = findViewById(R.id.etTranscript)

        val defaultUa = runCatching { WebSettings.getDefaultUserAgent(this) }
            .getOrDefault(TranscribeApi.userAgent)
        TranscribeApi.userAgent = normalizeUserAgent(defaultUa)

        CookieManager.getInstance().setAcceptCookie(true)
        prefs.restoreMissingCookies()
        setupDeviceId()

        setupLanguageSpinner()
        wireListeners()
        setupTranscript()
        updateRecordUi()
        updateStatusFromPrefs()
        setupWebView()

        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            runCatching { WebView.setWebContentsDebuggingEnabled(true) }
        }
        webView.loadUrl(HOME_URL)
    }

    override fun onResume() {
        super.onResume()
        // The keyboard sends the user here when the token is missing or expired.
        if (recState == RecState.IDLE && !prefs.hasUsableToken() && isChatGptUrl(webView.url ?: "")) {
            requestSession(false)
        }
    }

    override fun onPause() {
        super.onPause()
        SessionStore.persistCookies()
        saveCookieBackup()
        if (recState == RecState.RECORDING) {
            cancelRecordingSilently()
            setStatus(getString(R.string.status_recording_cancelled))
        }
    }

    override fun onDestroy() {
        stopTick()
        currentSyncSeq++
        pendingSync = false
        runCatching { recorder?.cancel() }
        recorder = null
        pendingRecording?.file?.let { runCatching { it.delete() } }
        pendingRecording = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mainHandler.removeCallbacksAndMessages(null)
        io.shutdownNow()
        runCatching {
            webView.removeJavascriptInterface("ChatGPTSTT")
            webContainer.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
            return
        }
        if (recState == RecState.RECORDING) {
            cancelRecordingSilently()
            setStatus(getString(R.string.status_recording_cancelled))
            return
        }
        if (recState == RecState.TRANSCRIBING) {
            showToast(getString(R.string.please_wait))
            return
        }
        super.onBackPressed()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_KEYBOARD_MIC) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) setUpKeyboard()
            else showToast(getString(R.string.mic_permission_denied))
        }
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startRecording()
            } else {
                setStatus(getString(R.string.mic_permission_denied))
                showToast(getString(R.string.mic_permission_denied))
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // UI setup
    // ---------------------------------------------------------------------------------------

    private fun wireListeners() {
        findViewById<TextView>(R.id.btnHome).setOnClickListener { webView.loadUrl(HOME_URL) }
        findViewById<TextView>(R.id.btnKeyboard).setOnClickListener { setUpKeyboard() }
        findViewById<TextView>(R.id.btnSave).setOnClickListener { saveSessionNow() }
        findViewById<TextView>(R.id.btnLogout).setOnClickListener { confirmLogout() }
        btnRecord.setOnClickListener { onRecordClicked() }
        findViewById<TextView>(R.id.btnCopy).setOnClickListener { copyTranscript() }
        findViewById<TextView>(R.id.btnInsert).setOnClickListener { insertTranscript() }
        findViewById<TextView>(R.id.btnShare).setOnClickListener { shareTranscript() }
        findViewById<TextView>(R.id.btnClear).setOnClickListener {
            etTranscript.setText("")
            prefs.lastTranscript = ""
        }
    }

    /** Mic permission, then enable the keyboard, then pick it. */
    private fun setUpKeyboard() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_KEYBOARD_MIC)
            return
        }
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        if (imm.enabledInputMethodList.none { it.packageName == packageName }) {
            showToast("Turn on ChatGPT Voice, then come back and tap Keyboard again")
            startActivity(Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS))
        } else {
            imm.showInputMethodPicker()
        }
    }

    private fun setupLanguageSpinner() {
        val labels = languages.map { it.first }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spLanguage.adapter = adapter
        val saved = prefs.languageCode
        val index = languages.indexOfFirst { it.second == saved }.coerceAtLeast(0)
        spLanguage.setSelection(index, false)
        spLanguage.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position in languages.indices) prefs.languageCode = languages[position].second
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun setupTranscript() {
        val saved = prefs.lastTranscript
        if (saved.isNotBlank()) {
            etTranscript.setText(saved)
            etTranscript.setSelection(saved.length)
        }
    }

    private fun setupDeviceId() {
        val cm = CookieManager.getInstance()
        val current = runCatching { cm.getCookie("https://chatgpt.com/") }.getOrNull() ?: ""
        val cookieDid = cookieValue(current, "oai-did")
        if (!cookieDid.isNullOrBlank()) {
            prefs.deviceId = cookieDid
        } else {
            val did = prefs.deviceId
            runCatching { cm.setCookie("https://chatgpt.com/", "oai-did=$did; Path=/; Secure") }
            runCatching { cm.flush() }
        }
    }

    private fun cookieValue(cookies: String, name: String): String? {
        for (part in cookies.split(';')) {
            val t = part.trim()
            if (t.startsWith("$name=")) return t.substringAfter('=', "").ifBlank { null }
        }
        return null
    }

    private fun normalizeUserAgent(ua: String): String =
        ua.replace("; wv", "").replace(" Version/4.0", "").trim()

    // ---------------------------------------------------------------------------------------
    // WebView + session capture
    // ---------------------------------------------------------------------------------------

    private fun setupWebView() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.loadsImagesAutomatically = true
        s.javaScriptCanOpenWindowsAutomatically = true
        s.setSupportMultipleWindows(false)
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.userAgentString = TranscribeApi.userAgent

        webView.setBackgroundColor(Color.parseColor("#212121"))
        webView.addJavascriptInterface(Bridge(), "ChatGPTSTT")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (request == null || !request.isForMainFrame) return false
                val uri = request.url
                val scheme = uri.scheme?.lowercase(Locale.US)
                if (scheme != "https" && scheme != "http") {
                    if (request.hasGesture()) openInBrowser(uri)
                    return true
                }
                // Sign-in hops across several hosts and depends on this WebView's cookies, so it
                // must never leave the app. Only a link tapped on ChatGPT while signed in does.
                val external = prefs.hasUsableToken() && isChatGptUrl(view?.url ?: "") &&
                    request.hasGesture() && !request.isRedirect && !isAllowedHost(uri.host)
                if (external) openInBrowser(uri)
                return external
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (url != null && isChatGptUrl(url)) {
                    setStatus(getString(R.string.status_starting))
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (url == null) return
                SessionStore.persistCookies()
                saveCookieBackup()
                if (isChatGptUrl(url)) {
                    requestSession(false)
                } else {
                    if (pendingRecording != null) {
                        failPendingTranscription(getString(R.string.session_expired))
                        return
                    }
                    if (!prefs.hasUsableToken()) {
                        setStatus(getString(R.string.status_login_hint))
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    if (pendingRecording != null) {
                        failPendingTranscription(getString(R.string.web_load_error))
                    } else {
                        setStatus(getString(R.string.web_load_error))
                    }
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.cancel()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                webProgress.progress = newProgress
                webProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }
    }

    private fun isChatGptUrl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return scheme == "https" && (host == "chatgpt.com" || host.endsWith(".chatgpt.com"))
    }

    private fun isAllowedHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.lowercase(Locale.US)
        return h == "chatgpt.com" || h.endsWith(".chatgpt.com") ||
            h == "openai.com" || h.endsWith(".openai.com") ||
            h == "google.com" || h.endsWith(".google.com") ||
            h == "gstatic.com" || h.endsWith(".gstatic.com") ||
            h == "accounts.youtube.com" ||
            h == "apple.com" || h.endsWith(".apple.com") ||
            h == "microsoftonline.com" || h.endsWith(".microsoftonline.com") ||
            h == "live.com" || h.endsWith(".live.com") ||
            h == "github.com" || h.endsWith(".github.com")
    }

    private fun openInBrowser(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            showToast(getString(R.string.link_open_failed))
        }
    }

    private fun saveCookieBackup() {
        val cm = CookieManager.getInstance()
        val map = LinkedHashMap<String, String>()
        for (url in SessionStore.COOKIE_URLS) {
            val value = runCatching { cm.getCookie(url) }.getOrNull() ?: ""
            if (value.isNotBlank()) map[url] = value
        }
        if (map.isNotEmpty()) prefs.saveCookieBackup(map)
    }

    /**
     * Reads the logged-in session out of the ChatGPT page.
     *
     * The server-rendered page embeds `<script id="client-bootstrap" type="application/json">`
     * with `session.accessToken`, `session.account` and `session.user` (seen in the capture).
     * If that is missing or the token looks expired, we fall back to GET /api/auth/session.
     */
    private fun sessionScript(seq: Int): String = """
        (function(){
          var seq = $seq;
          function sendBootstrap(d){
            try {
              if (d && d.session && d.session.accessToken) {
                ChatGPTSTT.onSessionData(seq, JSON.stringify({
                  source: 'bootstrap',
                  authStatus: d.authStatus || '',
                  session: d.session
                }));
                return true;
              }
              if (d && typeof d.authStatus === 'string' && d.authStatus !== 'logged_in') {
                ChatGPTSTT.onSessionData(seq, JSON.stringify({
                  source: 'bootstrap',
                  authStatus: d.authStatus,
                  session: null
                }));
                return true;
              }
            } catch (e) {}
            return false;
          }
          function fetchApi(fallback, alwaysFallback){
            fetch('/api/auth/session', {credentials: 'include', cache: 'no-store'})
              .then(function(r){
                return r.text().then(function(t){ return {status: r.status, text: t}; });
              })
              .then(function(x){
                if (x.status !== 200) {
                  if (fallback) { fallback(); return; }
                  ChatGPTSTT.onSessionError(seq, 'HTTP ' + x.status);
                  return;
                }
                ChatGPTSTT.onSessionData(seq, JSON.stringify({source: 'api', raw: x.text}));
              })
              .catch(function(e){
                if (fallback) { fallback(); return; }
                ChatGPTSTT.onSessionError(seq, String(e));
              });
          }
          try {
            var el = document.getElementById('client-bootstrap');
            var d = null;
            if (el && el.textContent) {
              try { d = JSON.parse(el.textContent); } catch (e) {}
            }
            if (d && d.session && d.session.accessToken) {
              var exp = 0;
              try {
                var parts = d.session.accessToken.split('.');
                if (parts.length > 1) {
                  var p = parts[1].replace(/-/g, '+').replace(/_/g, '/');
                  while (p.length % 4) p += '=';
                  exp = JSON.parse(atob(p)).exp || 0;
                }
              } catch (e) {}
              if (exp === 0 || exp * 1000 > Date.now() + 60000) {
                sendBootstrap(d);
              } else {
                fetchApi(function(){ sendBootstrap(d); }, true);
              }
              return;
            }
            if (sendBootstrap(d)) return;
            fetchApi(null, false);
          } catch (e) {
            ChatGPTSTT.onSessionError(seq, String(e));
          }
        })();
    """.trimIndent()

    private fun requestSession(manual: Boolean) {
        if (isFinishing || isDestroyed) return
        val url = webView.url ?: ""
        if (!isChatGptUrl(url)) {
            if (manual) {
                showToast(getString(R.string.open_chatgpt_first))
                setStatus(getString(R.string.status_not_logged_in))
            }
            if (pendingRecording != null) failPendingTranscription(getString(R.string.session_expired))
            return
        }
        currentSyncSeq++
        val seq = currentSyncSeq
        pendingSync = true
        manualSync = manual
        if (manual) setStatus(getString(R.string.status_saving_session))
        webView.evaluateJavascript(sessionScript(seq), null)
        mainHandler.postDelayed({
            if (seq == currentSyncSeq && pendingSync) {
                handleSessionError(seq, "Timed out")
            }
        }, SYNC_TIMEOUT_MS)
    }

    private fun handleSessionData(seq: Int, envelope: String) {
        if (isFinishing || isDestroyed) return
        if (seq != currentSyncSeq) return
        pendingSync = false
        val manual = manualSync
        manualSync = false

        val env = runCatching { JSONObject(envelope) }.getOrNull()
        if (env == null) {
            handleSessionFailure(manual, "Invalid session data")
            return
        }
        val source = env.optString("source", "")
        val session: JSONObject? = if (source == "bootstrap") {
            env.optJSONObject("session")
        } else {
            val rawObj = runCatching { JSONObject(env.optString("raw", "")) }.getOrNull()
            if (rawObj == null) {
                // Not JSON (e.g. a Cloudflare challenge page): keep the saved session and
                // report it as a refresh error instead of logging the user out.
                handleSessionFailure(manual, "Unexpected session response")
                return
            }
            if (rawObj.has("accessToken")) rawObj else (rawObj.optJSONObject("session") ?: rawObj)
        }

        val token = session?.optString("accessToken", "").orEmpty()
        if (token.isBlank()) {
            prefs.clearAuth()
            if (pendingRecording != null) {
                failPendingTranscription(getString(R.string.session_expired))
                return
            }
            if (manual) showToast(getString(R.string.not_logged_in_yet))
            setStatus(getString(R.string.status_not_logged_in))
            return
        }

        val jwt = SessionStore.parseJwt(token)
        val accountObj = session?.optJSONObject("account")
        val userObj = session?.optJSONObject("user")
        val accountId = accountObj?.optString("id", "").orEmpty()
            .ifBlank { jwt?.accountId.orEmpty() }
        val plan = accountObj?.optString("planType", "").orEmpty()
            .ifBlank { jwt?.plan.orEmpty() }
        val email = userObj?.optString("email", "").orEmpty()
            .ifBlank { jwt?.email.orEmpty() }
        val name = userObj?.optString("name", "").orEmpty()
            .ifBlank { jwt?.name.orEmpty() }
        var exp = jwt?.expSec ?: 0L
        if (exp <= 0L) exp = System.currentTimeMillis() / 1000L + 3600L

        prefs.saveAuth(token, accountId, email, name, plan, exp)
        SessionStore.persistCookies()
        saveCookieBackup()

        val pending = pendingRecording
        if (pending != null) {
            pendingRecording = null
            if (prefs.hasUsableToken()) {
                transcribeAsync(pending)
            } else {
                runCatching { pending.file.delete() }
                recState = RecState.IDLE
                updateRecordUi()
                setStatus(getString(R.string.session_expired))
                showToast(getString(R.string.session_expired))
            }
            return
        }

        if (manual) showToast(getString(R.string.session_saved))
        updateStatusLoggedIn()
    }

    private fun handleSessionError(seq: Int, message: String) {
        if (isFinishing || isDestroyed) return
        if (seq != currentSyncSeq) return
        pendingSync = false
        val manual = manualSync
        manualSync = false
        handleSessionFailure(manual, message)
    }

    private fun handleSessionFailure(manual: Boolean, message: String) {
        if (pendingRecording != null) {
            failPendingTranscription("${getString(R.string.session_expired)} ($message)")
            return
        }
        if (manual) showToast(getString(R.string.session_save_failed, message))
        if (prefs.hasUsableToken()) {
            setStatus(getString(R.string.status_using_saved, message))
        } else {
            setStatus(getString(R.string.status_not_logged_in_reason, message))
        }
    }

    private fun saveSessionNow() {
        val url = webView.url ?: ""
        if (!isChatGptUrl(url)) {
            showToast(getString(R.string.open_chatgpt_first))
            return
        }
        requestSession(true)
    }

    private fun confirmLogout() {
        AlertDialog.Builder(this)
            .setTitle(R.string.logout_title)
            .setMessage(R.string.logout_message)
            .setPositiveButton(R.string.logout) { _, _ -> doLogout() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun doLogout() {
        cancelRecordingSilently()
        pendingRecording?.file?.let { runCatching { it.delete() } }
        pendingRecording = null
        pendingSync = false
        manualSync = false
        currentSyncSeq++

        prefs.clearAll()
        etTranscript.setText("")

        val cm = CookieManager.getInstance()
        cm.removeAllCookies {
            val did = UUID.randomUUID().toString()
            prefs.deviceId = did
            runCatching { cm.setCookie("https://chatgpt.com/", "oai-did=$did; Path=/; Secure") }
            runCatching { cm.flush() }
        }
        runCatching { cm.flush() }
        runCatching { WebStorage.getInstance().deleteAllData() }
        runCatching { webView.clearCache(true) }
        runCatching { webView.clearHistory() }

        recState = RecState.IDLE
        updateRecordUi()
        setStatus(getString(R.string.status_logged_out))
        webView.loadUrl(HOME_URL)
    }

    // ---------------------------------------------------------------------------------------
    // Recording + transcription flow
    // ---------------------------------------------------------------------------------------

    private fun onRecordClicked() {
        when (recState) {
            RecState.IDLE -> {
                if (!prefs.hasUsableToken()) {
                    showToast(getString(R.string.not_logged_in_yet))
                    requestSession(true)
                    return
                }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
                    return
                }
                startRecording()
            }
            RecState.RECORDING -> stopRecordingAndTranscribe()
            RecState.TRANSCRIBING -> showToast(getString(R.string.please_wait))
        }
    }

    private fun startRecording() {
        if (recState != RecState.IDLE) return
        val rec = Recorder(this)
        try {
            rec.start()
            recorder = rec
            recState = RecState.RECORDING
            recordStartMs = SystemClock.elapsedRealtime()
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            updateRecordUi()
            startTick()
            setStatus(getString(R.string.status_recording, "0:00"))
        } catch (e: Exception) {
            recorder = null
            recState = RecState.IDLE
            updateRecordUi()
            val msg = e.message ?: "unknown error"
            setStatus(getString(R.string.status_recording_failed, msg))
            showToast(getString(R.string.status_recording_failed, msg))
        }
    }

    private fun startTick() {
        stopTick()
        val runnable = object : Runnable {
            override fun run() {
                if (recState != RecState.RECORDING) return
                val elapsed = SystemClock.elapsedRealtime() - recordStartMs
                val totalSec = (elapsed / 1000L).toInt()
                val label = String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
                setStatus(getString(R.string.status_recording, label))
                if (elapsed >= MAX_RECORD_MS) {
                    stopRecordingAndTranscribe()
                    return
                }
                mainHandler.postDelayed(this, 250L)
            }
        }
        tickRunnable = runnable
        mainHandler.postDelayed(runnable, 250L)
    }

    private fun stopTick() {
        tickRunnable?.let { mainHandler.removeCallbacks(it) }
        tickRunnable = null
    }

    private fun stopRecordingAndTranscribe() {
        if (recState != RecState.RECORDING) return
        stopTick()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val rec = recorder
        recorder = null
        val elapsed = SystemClock.elapsedRealtime() - recordStartMs
        val file = rec?.stop()
        val spec = rec?.spec
        if (file == null || spec == null || elapsed < MIN_RECORD_MS || file.length() < 256L) {
            runCatching { file?.delete() }
            recState = RecState.IDLE
            updateRecordUi()
            setStatus(getString(R.string.status_too_short))
            return
        }

        recState = RecState.TRANSCRIBING
        retriedAfterAuth = false
        updateRecordUi()
        setStatus(getString(R.string.status_transcribing))

        val pending = PendingRecording(file, spec.fileName, spec.mimeType)
        if (prefs.hasUsableToken()) {
            transcribeAsync(pending)
        } else {
            pendingRecording = pending
            setStatus(getString(R.string.status_refreshing))
            if (isChatGptUrl(webView.url ?: "")) {
                requestSession(false)
            } else {
                failPendingTranscription(getString(R.string.session_expired))
            }
        }
    }

    private fun cancelRecordingSilently() {
        stopTick()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { recorder?.cancel() }
        recorder = null
        recState = RecState.IDLE
        updateRecordUi()
    }

    private fun selectedLanguageCode(): String {
        val pos = spLanguage.selectedItemPosition
        return if (pos in languages.indices) languages[pos].second else ""
    }

    private fun oaiLanguageFor(code: String): String {
        if (code.isBlank()) {
            val tag = Locale.getDefault().toLanguageTag()
            return if (tag.isBlank() || tag == "und") "en-US" else tag
        }
        return languageByCode[code] ?: code
    }

    private fun transcribeAsync(pending: PendingRecording) {
        val languageCode = selectedLanguageCode()
        val oaiLanguage = oaiLanguageFor(languageCode)
        val token = prefs.accessToken
        val accountId = prefs.accountId
        val deviceId = prefs.deviceId
        val clientSession = prefs.clientSessionJson()
        // Read CookieManager on the UI thread; the HTTP call then runs on the worker thread.
        val cookies = runCatching { SessionStore.currentCookies() }.getOrDefault("")
        setStatus(getString(R.string.status_transcribing))

        io.execute {
            val result = runCatching {
                TranscribeApi.transcribe(
                    file = pending.file,
                    fileName = pending.fileName,
                    mimeType = pending.mimeType,
                    languageCode = languageCode,
                    accessToken = token,
                    accountId = accountId,
                    deviceId = deviceId,
                    clientSessionJson = clientSession,
                    oaiLanguage = oaiLanguage,
                    cookies = cookies
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.fold(
                    onSuccess = { onTranscriptReady(pending, it) },
                    onFailure = { err -> onTranscribeFailure(pending, err) }
                )
            }
        }
    }

    private fun onTranscriptReady(pending: PendingRecording, result: TranscribeApi.Transcription) {
        runCatching { pending.file.delete() }
        recState = RecState.IDLE
        updateRecordUi()
        val text = result.text.trim()
        if (text.isEmpty()) {
            setStatus(getString(R.string.status_empty_transcript))
            return
        }
        etTranscript.setText(text)
        etTranscript.setSelection(text.length)
        prefs.lastTranscript = text
        setStatus(getString(R.string.status_ready))
    }

    private fun onTranscribeFailure(pending: PendingRecording, err: Throwable) {
        if (err is TranscribeApi.SessionExpiredException && !retriedAfterAuth) {
            // Reload chatgpt.com so the fresh server-rendered bootstrap token is read,
            // then the pending audio is transcribed automatically.
            retriedAfterAuth = true
            pendingRecording = pending
            setStatus(getString(R.string.status_refreshing))
            webView.loadUrl(HOME_URL)
            mainHandler.postDelayed({
                if (pendingRecording === pending) {
                    failPendingTranscription(getString(R.string.session_expired))
                }
            }, 30_000L)
            return
        }
        runCatching { pending.file.delete() }
        recState = RecState.IDLE
        updateRecordUi()
        val msg = err.message ?: "unknown error"
        setStatus(getString(R.string.status_transcribe_failed, msg))
        showToast(getString(R.string.status_transcribe_failed, msg))
    }

    private fun failPendingTranscription(message: String) {
        val pending = pendingRecording
        pendingRecording = null
        runCatching { pending?.file?.delete() }
        recState = RecState.IDLE
        updateRecordUi()
        setStatus(message)
        showToast(message)
    }

    // ---------------------------------------------------------------------------------------
    // Transcript actions
    // ---------------------------------------------------------------------------------------

    private fun transcriptText(): String = etTranscript.text?.toString()?.trim().orEmpty()

    private fun copyTranscript() {
        val text = transcriptText()
        if (text.isEmpty()) {
            showToast(getString(R.string.nothing_to_copy))
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ChatGPT transcript", text))
        showToast(getString(R.string.copied))
    }

    private fun shareTranscript() {
        val text = transcriptText()
        if (text.isEmpty()) {
            showToast(getString(R.string.nothing_to_share))
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.share)))
        } catch (_: ActivityNotFoundException) {
            showToast(getString(R.string.share_failed))
        }
    }

    private fun insertTranscript() {
        val text = transcriptText()
        if (text.isEmpty()) {
            showToast(getString(R.string.nothing_to_insert))
            return
        }
        if (!isChatGptUrl(webView.url ?: "")) {
            showToast(getString(R.string.open_chatgpt_first))
            return
        }
        val quoted = JSONObject.quote(text)
        val js = """
            (function(){
              try {
                var el = document.querySelector('#prompt-textarea') ||
                         document.querySelector('div.ProseMirror[contenteditable="true"]') ||
                         document.querySelector('[contenteditable="true"]');
                if (!el) {
                  ChatGPTSTT.onInsertResult('Editor not found. Open a chat on the page first.');
                  return;
                }
                el.focus();
                try {
                  var sel = window.getSelection();
                  if (sel) {
                    var r = document.createRange();
                    r.selectNodeContents(el);
                    r.collapse(false);
                    sel.removeAllRanges();
                    sel.addRange(r);
                  }
                } catch (e) {}
                var ok = false;
                try { ok = document.execCommand('insertText', false, $quoted); } catch (e) {}
                if (!ok) {
                  try {
                    var esc = $quoted.replace(/&/g, '&amp;')
                      .replace(/</g, '&lt;')
                      .replace(/>/g, '&gt;')
                      .replace(/\n/g, '<br>');
                    ok = document.execCommand('insertHTML', false, esc);
                  } catch (e) {}
                }
                ChatGPTSTT.onInsertResult(ok ? 'Inserted into the message box.' : 'Could not insert text.');
              } catch (e) {
                ChatGPTSTT.onInsertResult('Insert failed: ' + e);
              }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    // ---------------------------------------------------------------------------------------
    // Small UI helpers
    // ---------------------------------------------------------------------------------------

    private fun updateRecordUi() {
        when (recState) {
            RecState.IDLE -> {
                btnRecord.text = getString(R.string.record)
                btnRecord.setBackgroundResource(R.drawable.bg_record)
                btnRecord.isEnabled = true
                btnRecord.alpha = 1f
            }
            RecState.RECORDING -> {
                btnRecord.text = getString(R.string.stop)
                btnRecord.setBackgroundResource(R.drawable.bg_record_stop)
                btnRecord.isEnabled = true
                btnRecord.alpha = 1f
            }
            RecState.TRANSCRIBING -> {
                btnRecord.text = getString(R.string.transcribing_button)
                btnRecord.setBackgroundResource(R.drawable.bg_record_busy)
                btnRecord.isEnabled = false
                btnRecord.alpha = 0.85f
            }
        }
    }

    private fun updateStatusFromPrefs() {
        if (prefs.hasUsableToken()) {
            updateStatusLoggedIn()
        } else {
            setStatus(getString(R.string.status_login_hint))
        }
    }

    private fun updateStatusLoggedIn() {
        val who = prefs.email.ifBlank { prefs.name.ifBlank { "ChatGPT account" } }
        val planSuffix = if (prefs.planType.isNotBlank()) {
            getString(R.string.status_plan_suffix, prefs.planType)
        } else ""
        var text = getString(R.string.status_signed_in, who, planSuffix)
        val exp = prefs.tokenExpSec
        if (exp > 0L) {
            val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
            text += " · token until " + fmt.format(Date(exp * 1000L))
        }
        setStatus(text)
    }

    private fun setStatus(text: String) {
        tvStatus.text = text
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    // ---------------------------------------------------------------------------------------
    // JavaScript bridge
    // ---------------------------------------------------------------------------------------

    // Must not be private: the WebView JS bridge invokes these methods through reflection.
    inner class Bridge {
        @JavascriptInterface
        fun onSessionData(seq: Int, envelope: String) {
            runOnUiThread { if (isChatGptUrl(webView.url ?: "")) handleSessionData(seq, envelope) }
        }

        @JavascriptInterface
        fun onSessionError(seq: Int, message: String) {
            runOnUiThread { handleSessionError(seq, message) }
        }

        @JavascriptInterface
        fun onInsertResult(message: String) {
            runOnUiThread { showToast(message) }
        }
    }
}
