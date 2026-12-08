# SmartDoorCam Android — Hardened R8 / ProGuard Rules

# Keep @JavascriptInterface bridge methods used by the confined local WebView player
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep ONNX Runtime JNI bindings (YuNet + SFace on-device inference)
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Keep Stream WebRTC JNI bindings (Headless Native WebRTC bursts)
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
-keep class io.getstream.webrtc.** { *; }
-dontwarn io.getstream.webrtc.**

# Keep BroadcastReceivers, Services, Widgets, and WorkManager workers referenced by manifest/reflection
-keep class com.example.smartdoorcam.MainActivity { *; }
-keep class com.example.smartdoorcam.DoorbellCallActivity { *; }
-keep class com.example.smartdoorcam.DoorbellCallActionReceiver { *; }
-keep class com.example.smartdoorcam.DoorOpenWidget { *; }
-keep class com.example.smartdoorcam.DoorActionReceiver { *; }
-keep class com.example.smartdoorcam.DoorOpenTileService { *; }
-keep class com.example.smartdoorcam.BootReceiver { *; }
-keep class com.example.smartdoorcam.BackgroundPollReceiver { *; }
-keep class com.example.smartdoorcam.AlertMonitorService { *; }
-keep class com.example.smartdoorcam.MonitorWatchdogWorker { *; }
-keep class com.example.smartdoorcam.UpdateCheckWorker { *; }

# Strip debug/verbose logs in minified release builds (defense-in-depth against logcat leaks)
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# Preserve clean crash diagnostics without leaking local developer file paths
-renamesourcefileattribute SourceFile
-keepattributes SourceFile,LineNumberTable
