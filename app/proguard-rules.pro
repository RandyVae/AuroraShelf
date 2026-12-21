-keepattributes *Annotation*
-dontwarn org.jsoup.**

# Keep NewPipe / PipePipe Extractor and internal models
-keep class org.schabi.newpipe.extractor.** { *; }
-keep interface org.schabi.newpipe.extractor.** { *; }
-dontwarn org.schabi.newpipe.extractor.**

-keep class com.grack.nanojson.** { *; }
-dontwarn com.grack.nanojson.**

-keep class com.aurorashelf.app.model.** { *; }
-keep class com.aurorashelf.app.game.GameSaveBridge { *; }
-keep class com.aurorashelf.app.game.GameNativeBridge { *; }
-keep class com.aurorashelf.app.ui.LiveOrientationBridge { *; }
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.protobuf.**

# Keep ViewModel constructors for ViewModelProvider reflection
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}

# Keep JavascriptInterface methods for WebView reflection
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep JNA & UniFFI AuroraCore native bindings for Release R8 builds
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.Structure { *; }
-keep class uniffi.aurora_core.** { *; }
-keep interface uniffi.aurora_core.** { *; }
-dontwarn com.sun.jna.**
-keep class com.aurorashelf.app.core.** { *; }
