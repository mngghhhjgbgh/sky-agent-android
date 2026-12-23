# Sky Agent — Release R8/ProGuard rules (v1.1.11)
#
# The release build enables R8 code shrinking/obfuscation and resource shrinking
# (isMinifyEnabled = true, isShrinkResources = true).
# This app uses org.json (not Gson) for JSON, OkHttp for WebSocket networking,
# AndroidX Security Crypto (EncryptedSharedPreferences/Tink) for the API key,
# Kotlin Coroutines and Jetpack Compose.

# Keep metadata that reflection, Kotlin, Compose, Tink and AndroidX rely on.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,MethodParameters,Exceptions,AnnotationDefault
-keepattributes RuntimeVisibleAnnotations,RuntimeInvisibleAnnotations,RuntimeVisibleParameterAnnotations,RuntimeInvisibleParameterAnnotations

# ---------------------------------------------------------------------------
# App code — keep all app classes/members unobfuscated.
# Several places depend on stable runtime class names (for example MainActivity
# compares SkyAccessibilityService::class.java.simpleName with the enabled
# accessibility service list), and Android instantiates manifest components
# (SkyAgentApp, MainActivity, SkyForegroundService, SkyAccessibilityService)
# by their class names.
# ---------------------------------------------------------------------------
-keep class com.skyagent.app.** { *; }

# Explicit keeps for manifest components and reflection/class-name sensitive classes.
-keep class com.skyagent.app.SkyAgentApp { *; }
-keep class com.skyagent.app.MainActivity { *; }
-keep class com.skyagent.app.service.SkyForegroundService { *; }
-keep class com.skyagent.app.accessibility.SkyAccessibilityService { *; }
-keep class com.skyagent.app.AgentState { *; }
-keep class com.skyagent.app.TranscriptSanitizer { *; }
-keep class com.skyagent.app.overlay.OverlayController { *; }
-keep class com.skyagent.app.overlay.EdgeGlowView { *; }
-keep class com.skyagent.app.overlay.CornerGlowView { *; }
-keep class com.skyagent.app.overlay.ClickCursorView { *; }
-keep class com.skyagent.app.overlay.HighlightOverlayView { *; }

# JSON / serialization models (AgentMemoryStore parses/saves with org.json).
-keep class com.skyagent.app.memory.TaskMemory { *; }
-keep class com.skyagent.app.memory.FactMemory { *; }
-keep class com.skyagent.app.memory.MemorySnapshot { *; }
-keep class com.skyagent.app.memory.AgentMemoryStore { *; }
-keep class com.skyagent.app.live.LiveProtocol { *; }
-keep class com.skyagent.app.live.GeminiLiveClient { *; }
-keep class com.skyagent.app.live.GeminiLiveClient$* { *; }

# BuildConfig (if generated in a future build) and R classes used by RemoteViews.
-keep class com.skyagent.app.BuildConfig { *; }
-keep class com.skyagent.app.R$* { *; }
-keepclassmembers class **.R$* {
    public static <fields>;
}

# ---------------------------------------------------------------------------
# OkHttp / Okio — keep all networking classes (WebSocket listener callbacks are
# invoked through OkHttp internals and platform detection uses reflection).
# ---------------------------------------------------------------------------
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }
-keep interface okio.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ---------------------------------------------------------------------------
# AndroidX Security Crypto / Tink — EncryptedSharedPreferences(MasterKey,
# AES256_SIV/AES256_GCM) uses Tink key managers and Android Keystore.
# ---------------------------------------------------------------------------
-keep class androidx.security.crypto.** { *; }
-keep interface androidx.security.crypto.** { *; }
-keep class com.google.crypto.tink.** { *; }
-keep interface com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn javax.annotation.**

# ---------------------------------------------------------------------------
# Kotlin Coroutines and Kotlin runtime metadata.
# ---------------------------------------------------------------------------
-keep class kotlin.Metadata { *; }
-keepclassmembers class kotlin.Metadata { public <methods>; }
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-keepclassmembers class kotlin.coroutines.SafeContinuation {
    volatile <fields>;
}
-dontwarn kotlinx.coroutines.**

# ---------------------------------------------------------------------------
# Jetpack Compose runtime — library consumer rules handle most of this; keep
# @Composable methods and annotation metadata for the Compose compiler output.
# ---------------------------------------------------------------------------
-keepclassmembers class ** {
    @androidx.compose.runtime.Composable <methods>;
}
-dontwarn androidx.compose.**

# ---------------------------------------------------------------------------
# Gson — not bundled in v1.1.11 (JSON is handled with org.json); keep these
# defensive rules only if Gson is added later (ignored when absent).
# ---------------------------------------------------------------------------
-dontwarn com.google.gson.**


# ---------------------------------------------------------------------------
# v1.2.8-test (code 53): Android WebRTC (io.getstream:stream-webrtc-android).
# The AAR ships consumer rules that keep org.webrtc.**; keep them explicitly
# here too so R8 never strips JNI-called classes/callbacks.
# ---------------------------------------------------------------------------
-keep class org.webrtc.** { *; }
-keep interface org.webrtc.** { *; }
-dontwarn org.webrtc.**
-keep class com.skyagent.app.live.LiveInteractionsWebRtcClient { *; }
-keep class com.skyagent.app.live.LiveInteractionsWebRtcClient$* { *; }
-keep class com.skyagent.app.live.ScreenJpegVideoCapturer { *; }
-keep class com.skyagent.app.live.LiveInteractionsWebSocketClient { *; }
-keep class com.skyagent.app.live.DualTransportLiveClient { *; }
-keep class com.skyagent.app.live.LiveInteractionsProtocol { *; }
-keep class com.skyagent.app.live.LiveInteractionsEventDispatcher { *; }
-keep class com.skyagent.app.live.LiveTransportPolicy { *; }
-keep class com.skyagent.app.live.AdaptiveNetworkPolicy { *; }
-keep class com.skyagent.app.live.AdaptiveNetworkPolicy$* { *; }
-keep class com.skyagent.app.live.PrioritySendQueue { *; }
-keep class com.skyagent.app.live.PrioritySendQueue$* { *; }
