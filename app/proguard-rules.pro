# Rules for Daymark release builds. The app uses no reflection, so R8 defaults are enough.

# The Claude SDK pulls in OpenTelemetry's API, whose AutoValue annotations are compile-time only.
-dontwarn com.google.auto.value.**

# LiteRT-LM's native code calls back into its Kotlin classes by name (e.g. SamplerConfig.getTopK), so keep them whole.
-keep class com.google.ai.edge.litertlm.** { *; }

# Today artifact widgets talk back to Kotlin (height + chat prompts) via @JavascriptInterface.
-keepattributes *Annotation*
-keepclassmembers class com.anmol.daymark.** {
    @android.webkit.JavascriptInterface <methods>;
}
