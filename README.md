# ChatGPT STT (Android)

An unofficial Android app that turns speech into text with the same transcription endpoint
`chatgpt.com` uses in the browser. It shows the real ChatGPT website in a `WebView` so you
can sign in normally (Google / OpenAI / email), **keeps that login session on the device**
(WebView cookies + a backup copy + the access token), records the microphone natively and
uploads the recording to ChatGPT's own `/backend-api/transcribe` endpoint.

```
┌───────────────────────────────────────────────┐
│  ChatGPT STT          Home   Save   Logout    │
├───────────────────────────────────────────────┤
│                                               │
│        WebView: https://chatgpt.com/          │  ← log in here once
│        (login, Cloudflare, chat UI)           │
│                                               │
├───────────────────────────────────────────────┤
│  Signed in as you@example.com · free          │
│  [ Auto detect ▾ ]            [ ● Record ]    │
│  ┌─────────────────────────────────────────┐  │
│  │ Your transcript will appear here…       │  │
│  └─────────────────────────────────────────┘  │
│   Copy     Insert     Share     Clear         │
└───────────────────────────────────────────────┘
```

---

## 1. What the capture showed

The app is built from a saved browser capture of `https://chatgpt.com/` (747 records). The
relevant part is the dictation request the page makes when you speak:

| Item | Value from the capture |
|---|---|
| Method / URL | `POST https://chatgpt.com/backend-api/transcribe` |
| Credentials | `include` (cookies sent), `redirect: error` |
| `authorization` | `Bearer <access token>` (RS256 JWT, ~10 day expiry) |
| `chatgpt-account-id` | UUID, same as JWT claim `https://api.openai.com/auth.chatgpt_account_id` |
| `content-type` | `multipart/form-data; boundary=----codex-upload-<uuid>` |
| Body start (hex) | `2d2d 2d2d 2d2d 636f6465782d75706c6f6164…` → `------codex-upload-<uuid>\r\n` |
| `oai-client-session` | `{"client_session_id":"<uuid>","client_session_start_ts":<ms>}` |
| `oai-device-id` / `oai-did` | same UUID in both headers |
| `oai-language` | e.g. `en-US` |
| `originator` | `Codex Browser` |
| `x-openai-codex-window-type` | `browser` |
| `x-openai-web-frontend` | `codex_webview` |
| `x-openai-rate-limit-join-workspace` | `1` |
| `x-openai-rejoin-pro-cta` | `1` |
| Response (200) | `{"text":"…","asset_pointer":"sediment://…","asset_ttl":"30d","asset_format":"webm"}` |

Two successful calls were captured (records #530 and #774: 92 KB and 43 KB bodies, HTTP 200,
~0.8–1.8 s). The capture truncates request bodies to their first 64 bytes, so the first
boundary line is visible but the part names are not. In the app the multipart body is built
to match the captured envelope:

```
--<boundary>                              (boundary = ----codex-upload-<uuid>)
Content-Disposition: form-data; name="file"; filename="audio.webm"
Content-Type: audio/webm

<bytes of the recording>
--<boundary>
Content-Disposition: form-data; name="language"

fa                                        (omitted for "Auto detect")
--<boundary>--
```

`audio.webm` / `audio/webm` matches the captured `asset_format: "webm"`; if a phone's
`MediaRecorder` cannot produce WebM/Opus the app falls back to `audio.m4a` / `audio/mp4`
(AAC). The captured requests only used WebM, so the fallback is a best-effort compatibility
path; if the server rejects it, the error text is shown in the status line. The extra
browser headers (`Origin`, `Referer`,
`User-Agent`, `Cookie`) are added by the app because native HTTP clients do not send them
automatically.

### Where the token comes from

The captured page embeds the session in
`<script id="client-bootstrap" type="application/json">`:

```json
{
  "authStatus": "logged_in",
  "session": {
    "accessToken": "eyJhbGciOi…",
    "account": { "id": "1fdc5d27-…", "planType": "free" },
    "user": { "email": "…", "name": "…" }
  }
}
```

On every load of a `chatgpt.com` page the app runs a small script that:

1. reads `accessToken` from `#client-bootstrap` (if it is missing or already expired it
   falls back to `fetch('/api/auth/session', {credentials:'include'})`);
2. sends the data back through a `@JavascriptInterface` bridge (`window.ChatGPTSTT`);
3. decodes the JWT for `chatgpt_account_id`, `chatgpt_plan_type`, email, name and `exp`
   (the claims are only used as a fallback / for the displayed expiry);
4. stores token, account id, email, plan, expiry, device id, client-session id, language and
   the last transcript in `SharedPreferences` (`chatgpt_stt_session`).

---

## 2. Session persistence

* **WebView storage**: cookies, DOM storage and the WebView database stay in the app's
  private data directory, and `CookieManager.flush()` is called on pause and after each page
  load so cookies are written to disk immediately.
* **Cookie backup**: the cookie strings for `https://chatgpt.com/`,
  `https://auth.openai.com/` and `https://chat.openai.com/` (including HttpOnly cookies
  such as `__Secure-next-auth.session-token`) are also saved in `SharedPreferences`. On
  startup any cookie that is missing from `CookieManager` is restored; cookies that are
  still present are never overwritten, so newer values from the site always win.
* **Access token**: saved with its expiry and reused across restarts. On launch the app
  shows "Signed in as … · token until …" if the saved token is still valid.
* **Device id**: `oai-did` is seeded as a cookie and reused in `oai-did` / `oai-device-id`
  headers, staying consistent with the WebView.
* **Logout**: clears SharedPreferences, all WebView cookies, WebStorage, cache and history,
  and generates a fresh device id.

The session is only as long-lived as ChatGPT allows it: when the access token eventually
expires, the app reloads `https://chatgpt.com/` and picks up the freshly issued token from
the still-valid WebView login. If the login itself has expired you will need to sign in
again in the WebView (the app never sees or stores your password).

---

## 3. Recording and transcription flow

1. Tap **● Record**. The first time, Android asks for microphone permission. The app checks
   for a usable saved token; if there is none it asks you to sign in first.
2. Audio is recorded with `MediaRecorder` (mono Opus, 48 kHz, 64 kbps in WebM; AAC 44.1 kHz
   fallback) to a cache file. Maximum length is 120 s; the screen is kept on and the elapsed
   time is shown in the status line.
3. Tap **■ Stop**. Recordings shorter than 350 ms are rejected.
4. The file is uploaded on a background thread with `HttpURLConnection` using the captured
   headers, the saved token/account id, the cookie string read from `CookieManager`, the
   language you picked and the `oai-client-session` values. Network errors, HTTP 408/429/5xx
   are retried once; HTTP 401 triggers a reload of `chatgpt.com` to refresh the token and
   one automatic retry of the pending recording.
5. On success the returned `text` appears in the transcript box and is saved as the last
   transcript.
6. **Copy** puts it on the clipboard, **Share** opens the Android share sheet, **Insert**
   types it into ChatGPT's own message box (`#prompt-textarea` / ProseMirror editor) on the
   page, **Clear** empties the box.

The language spinner sends the two-letter code as the `language` form field and its
`xx-YY` form as the `oai-language` header. "Auto detect" omits the form field and sends the
device locale as `oai-language`.

---

## 4. Project layout

```
ChatGPTSTT/
├── .github/workflows/build.yml          # builds debug APK on GitHub Actions
├── build.gradle.kts, settings.gradle.kts, gradle.properties
├── gradlew, gradlew.bat, gradle/wrapper/ # Gradle 8.2 wrapper
├── app/
│   ├── build.gradle.kts                 # AGP 8.2.2, Kotlin 1.9.22, minSdk 29, target/compile 34
│   ├── proguard-rules.pro               # keeps the WebView JS bridge in release builds
│   └── src/main/
│       ├── AndroidManifest.xml          # INTERNET + RECORD_AUDIO, cleartext disabled
│       ├── java/com/chatgptstt/app/
│       │   ├── MainActivity.kt          # UI, WebView, JS bridge, session + record flow
│       │   ├── SessionStore.kt          # SharedPreferences, cookie backup, JWT parsing
│       │   ├── TranscribeApi.kt         # multipart POST to /backend-api/transcribe
│       │   └── Recorder.kt              # MediaRecorder wrapper (WebM/Opus, MP4/AAC fallback)
│       └── res/                         # layout, strings, colors, themes, drawables, icon
└── README.md
```

No AndroidX, Compose or third-party libraries are used: plain framework views, the system
WebView, `HttpURLConnection` and `org.json`. There are no external dependencies to download
other than the Android Gradle Plugin and Kotlin plugin themselves.

---

## 5. Building

The APK was **not** compiled when this source archive was produced (the authoring
environment had no Android SDK). Build it with either option below.

### Option A — GitHub Actions (no local setup)

1. Create a new repository and push this folder:

   ```bash
   cd ChatGPTSTT
   git init
   git add .
   git commit -m "ChatGPT STT Android app"
   git branch -M main
   git remote add origin https://github.com/<you>/ChatGPTSTT.git
   git push -u origin main
   ```

2. The workflow `.github/workflows/build.yml` runs on every push to `main`/`master` and can
   also be started manually from the **Actions** tab → **Build APK** → **Run workflow**.
3. When it finishes, download the `ChatGPTSTT-debug` artifact from the run page and unzip
   it to get `app-debug.apk`.

### Option B — Android Studio

Open the `ChatGPTSTT` folder, let Gradle sync (JDK 17, Android SDK 34), then **Build →
Build Bundle(s) / APK(s) → Build APK(s)**.

### Option C — Command line

Requirements: JDK 17 and the Android SDK with platform 34 (`ANDROID_HOME` set or
`local.properties` with `sdk.dir=…`).

```bash
cd ChatGPTSTT
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease      # minified, signed with the local debug keystore
```

Install on a phone with USB debugging:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The release build is convenient for sideloading (it is signed with the debug keystore);
if you publish it anywhere, configure your own signing key first and consider disabling
the debug-keystore shortcut in `app/build.gradle.kts`.

---

## 6. Usage

1. Open the app. The WebView loads `https://chatgpt.com/`.
2. Sign in normally. Complete any Cloudflare / "verify you are human" check inside the
   WebView. After login the status line switches to `Signed in as …` and the session is
   saved automatically (the **Save** button forces a re-read at any time).
3. Close and reopen the app — you stay signed in, and the transcript box still shows your
   last transcript.
4. Pick a language (or leave **Auto detect**), tap **● Record**, speak, then **■ Stop**.
5. Use **Insert** to drop the text into ChatGPT's message box, **Copy** / **Share** to send
   it elsewhere.

Links that lead outside the login providers (for example Google's account-help pages) open
in your normal browser; allowed hosts (ChatGPT/OpenAI, Google, gstatic, Apple, Microsoft,
GitHub) stay in the WebView so the login redirects work.

---

## 7. Troubleshooting

| Symptom | What to try |
|---|---|
| "Not logged in yet" | Wait for `chatgpt.com` to finish loading, sign in completely, then tap **Save**. |
| Stuck on a Cloudflare / robot check | Complete it in the WebView; if it loops, open the site in Chrome, sign in, and try again later — the endpoint is protected by Cloudflare. |
| `HTTP 401` / "Session expired" during transcription | The app reloads `chatgpt.com` and retries once. If it still fails, sign in again in the WebView. |
| `HTTP 403` with an HTML body / "Unexpected server response" | Usually a Cloudflare challenge or a changed endpoint. Open `chatgpt.com` in the WebView to refresh cookies, or update the app. |
| "Could not start recording" | Another app may be using the microphone; close it and retry. |
| Transcription fails on one device but not another | Some devices only support MP4/AAC recording; the app falls back automatically. |
| "The server returned an empty transcript" | Nothing intelligible was recognised — speak closer to the mic and retry. |

The transcribe endpoint and its headers are undocumented and can change at any time; the
code that builds the request lives in `TranscribeApi.kt` if a future update is needed.

---

## 8. Privacy and security

* Nothing is sent anywhere except `chatgpt.com`. The recording is uploaded only to
  ChatGPT's own endpoint and the local file is deleted after the request finishes.
* All app data (cookies, token, transcript) lives in the app's private storage. Backups are
  disabled (`android:allowBackup="false"`) and cleartext HTTP is disabled.
* A ChatGPT access token and session cookies are sensitive — anyone holding them can use
  your account. Do not share the `chatgpt_stt_session` preferences, WebView data or a
  capture/log that contains them. If you ever shared a capture of an authenticated session,
  sign out of all devices in ChatGPT to revoke it.
* This app does not bypass authentication: it uses the session you create yourself in the
  WebView. Keep your own account's terms and usage limits in mind.

---

## 9. Disclaimer

This is an unofficial, personal-use client reconstructed from a saved browser capture. It
is not affiliated with or endorsed by OpenAI. The private endpoint, header requirements
and session format may change or stop working without notice, and using third-party
clients can carry account risk; use it at your own discretion.
