# Add project specific ProGuard rules here.
# Keep the JS bridge methods reachable from WebView's JavaScript engine.
-keepclassmembers class com.marlip.app.MainActivity$WebAppInterface {
    public *;
}
