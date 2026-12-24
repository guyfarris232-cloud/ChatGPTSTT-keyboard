# Keep the WebView JavaScript bridge so @JavascriptInterface methods survive R8.
-keep class com.chatgptstt.app.MainActivity$Bridge { *; }
-keepclassmembers class com.chatgptstt.app.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}

-dontwarn kotlin.**
