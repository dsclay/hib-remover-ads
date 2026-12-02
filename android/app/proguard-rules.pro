# R8 keeps framework overrides (WebViewClient, WebChromeClient) and Compose automatically.
# Nothing extra is needed yet; add -keep rules here if a release build misbehaves.

# On-device AI: native code looks these up by name.
-keep class com.dex.adfree.ai.** { *; }
