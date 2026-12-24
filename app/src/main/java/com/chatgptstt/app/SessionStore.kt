package com.chatgptstt.app

import android.content.Context
import android.util.Base64
import android.webkit.CookieManager
import org.json.JSONObject
import java.util.UUID

/**
 * Persistent session state.
 *
 * WebView's CookieManager is the source of truth while the app runs, and WebView keeps
 * its own cookie/localStorage database on disk between launches. As an extra safety net
 * we also keep a backup of the cookie strings (including HttpOnly cookies), the ChatGPT
 * access token, account info and a stable device id in app-private SharedPreferences.
 */
class SessionStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("chatgpt_stt_session", Context.MODE_PRIVATE)

    val accessToken: String get() = prefs.getString(KEY_TOKEN, "") ?: ""
    val accountId: String get() = prefs.getString(KEY_ACCOUNT_ID, "") ?: ""
    val email: String get() = prefs.getString(KEY_EMAIL, "") ?: ""
    val name: String get() = prefs.getString(KEY_NAME, "") ?: ""
    val planType: String get() = prefs.getString(KEY_PLAN, "") ?: ""
    val tokenExpSec: Long get() = prefs.getLong(KEY_TOKEN_EXP, 0L)

    /** Stable oai-did / oai-device-id value shared with the WebView cookie. */
    var deviceId: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_ID, "") ?: ""
            if (existing.isNotBlank()) return existing
            val fresh = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, fresh).apply()
            return fresh
        }
        set(value) {
            prefs.edit().putString(KEY_DEVICE_ID, value).apply()
        }

    private val clientSessionId: String
        get() {
            val existing = prefs.getString(KEY_CLIENT_SESSION_ID, "") ?: ""
            if (existing.isNotBlank()) return existing
            val fresh = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_CLIENT_SESSION_ID, fresh).apply()
            return fresh
        }

    private val clientSessionStartTs: Long
        get() {
            val existing = prefs.getLong(KEY_CLIENT_SESSION_START, 0L)
            if (existing > 0L) return existing
            val now = System.currentTimeMillis()
            prefs.edit().putLong(KEY_CLIENT_SESSION_START, now).apply()
            return now
        }

    /** Same shape as the web client's oai-client-session header. */
    fun clientSessionJson(): String =
        "{\"client_session_id\":\"${clientSessionId}\",\"client_session_start_ts\":$clientSessionStartTs}"

    fun hasUsableToken(): Boolean {
        val token = accessToken
        if (token.isBlank()) return false
        val exp = tokenExpSec
        return exp == 0L || exp > System.currentTimeMillis() / 1000L + 30L
    }

    fun saveAuth(
        token: String,
        accountId: String,
        email: String,
        name: String,
        plan: String,
        expSec: Long
    ) {
        prefs.edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_ACCOUNT_ID, accountId)
            .putString(KEY_EMAIL, email)
            .putString(KEY_NAME, name)
            .putString(KEY_PLAN, plan)
            .putLong(KEY_TOKEN_EXP, expSec)
            .putLong(KEY_TOKEN_SAVED_AT, System.currentTimeMillis())
            .apply()
    }

    fun clearAuth() {
        prefs.edit()
            .remove(KEY_TOKEN)
            .remove(KEY_ACCOUNT_ID)
            .remove(KEY_EMAIL)
            .remove(KEY_NAME)
            .remove(KEY_PLAN)
            .remove(KEY_TOKEN_EXP)
            .remove(KEY_TOKEN_SAVED_AT)
            .apply()
    }

    var lastTranscript: String
        get() = prefs.getString(KEY_TRANSCRIPT, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_TRANSCRIPT, value).apply()
        }

    var languageCode: String
        get() = prefs.getString(KEY_LANGUAGE, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_LANGUAGE, value).apply()
        }

    fun clearAll() {
        prefs.edit().clear().apply()
    }

    fun saveCookieBackup(cookies: Map<String, String>) {
        val obj = JSONObject()
        for ((url, value) in cookies) {
            if (value.isNotBlank()) obj.put(url, value)
        }
        prefs.edit().putString(KEY_COOKIE_BACKUP, obj.toString()).apply()
    }

    private fun cookieBackup(): JSONObject {
        val raw = prefs.getString(KEY_COOKIE_BACKUP, "{}") ?: "{}"
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    /**
     * Re-adds saved cookies that are missing from CookieManager (for example if WebView's
     * cookie database was cleared). Existing cookies are never overwritten, so refreshed
     * values from the WebView always win.
     */
    fun restoreMissingCookies() {
        val backup = cookieBackup()
        val cm = CookieManager.getInstance()
        for (url in COOKIE_URLS) {
            val saved = backup.optString(url, "")
            if (saved.isBlank()) continue
            val current = cm.getCookie(url) ?: ""
            val existingNames = current.split(';').mapNotNull { part ->
                val t = part.trim()
                if (t.isEmpty()) null else t.substringBefore('=')
            }.toSet()
            for (part in saved.split(';')) {
                val t = part.trim()
                if (t.isEmpty()) continue
                val name = t.substringBefore('=')
                val value = t.substringAfter('=', "")
                if (name.isBlank() || name in existingNames) continue
                runCatching { cm.setCookie(url, "$name=$value; Path=/; Secure") }
            }
        }
        runCatching { cm.flush() }
    }

    data class JwtInfo(
        val accountId: String,
        val email: String,
        val name: String,
        val plan: String,
        val expSec: Long
    )

    companion object {
        val COOKIE_URLS = listOf(
            "https://chatgpt.com/",
            "https://auth.openai.com/",
            "https://chat.openai.com/"
        )

        private const val KEY_TOKEN = "access_token"
        private const val KEY_ACCOUNT_ID = "account_id"
        private const val KEY_EMAIL = "email"
        private const val KEY_NAME = "name"
        private const val KEY_PLAN = "plan_type"
        private const val KEY_TOKEN_EXP = "token_exp"
        private const val KEY_TOKEN_SAVED_AT = "token_saved_at"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_CLIENT_SESSION_ID = "client_session_id"
        private const val KEY_CLIENT_SESSION_START = "client_session_start"
        private const val KEY_COOKIE_BACKUP = "cookie_backup"
        private const val KEY_TRANSCRIPT = "last_transcript"
        private const val KEY_LANGUAGE = "language_code"

        /** All cookies for chatgpt.com visible to CookieManager. */
        fun currentCookies(): String =
            runCatching { CookieManager.getInstance().getCookie("https://chatgpt.com/") }.getOrNull() ?: ""

        fun persistCookies() {
            runCatching { CookieManager.getInstance().flush() }
        }

        /** Decodes the account id / expiry / profile claims from ChatGPT's RSA access token. */
        fun parseJwt(token: String): JwtInfo? {
            val parts = token.split('.')
            if (parts.size < 2) return null
            return runCatching {
                val bytes = Base64.decode(
                    parts[1],
                    Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
                )
                val json = JSONObject(String(bytes, Charsets.UTF_8))
                val auth = json.optJSONObject("https://api.openai.com/auth") ?: JSONObject()
                val profile = json.optJSONObject("https://api.openai.com/profile") ?: JSONObject()
                JwtInfo(
                    accountId = auth.optString("chatgpt_account_id", ""),
                    email = profile.optString("email", ""),
                    name = profile.optString("name", ""),
                    plan = auth.optString("chatgpt_plan_type", ""),
                    expSec = json.optLong("exp", 0L)
                )
            }.getOrNull()
        }
    }
}
