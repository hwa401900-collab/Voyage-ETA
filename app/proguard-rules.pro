# Keep JavaScriptInterface methods intact
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
