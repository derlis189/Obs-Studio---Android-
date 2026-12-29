# OBS Android Port — R8 / ProGuard keep rules for Release builds

# Keep all JNI entry points and classes referenced from C++ via FindClass / GetStaticMethodID
-keep class org.obsandroid.port.NativeBridge { *; }
-keep class org.obsandroid.port.ObsHost { *; }
-keep class org.obsandroid.port.CaptureService { *; }
-keep class org.obsandroid.port.BrowserSourceManager { *; }
-keep class org.obsandroid.port.BrowserSourceManager$* { *; }
-keep class org.obsandroid.port.VtuberSourceManager { *; }
-keep class org.obsandroid.port.LiveGraphicsManager { *; }
-keep class org.obsandroid.port.NativeChatManager { *; }
-keep class org.obsandroid.port.PtzControlManager { *; }
-keep class org.obsandroid.port.FaceTrackerManager { *; }
-keep class org.obsandroid.port.BgSegmenterManager { *; }
-keep class org.obsandroid.port.MediaPipeVtuberTracker { *; }
-keep class org.obsandroid.port.CustomBrowserDockManager { *; }
-keep class org.obsandroid.port.NdiDiscoveryManager { *; }
-keep class org.obsandroid.port.GraphicsProbeFrames { *; }
-keep class org.obsandroid.port.UsbPtpController { *; }
-keep class org.obsandroid.port.ExternalDisplayManager { *; }
-keep class org.obsandroid.port.DirectSafRecording { *; }
-keep class org.obsandroid.port.CodecSelector { *; }
-keep class org.obsandroid.port.GpuImageLease { *; }
-keep class org.obsandroid.port.WebRemoteServer { *; }
-keep class org.obsandroid.port.VtsApiServer { *; }
-keep class org.obsandroid.port.QtObsActivity { *; }
-keep class org.obsandroid.port.FlutterStudioActivity { *; }
-keep class org.obsandroid.port.ObsApplication { *; }
-keep class org.obsandroid.port.SecretStore { *; }
-keep class org.obsandroid.port.FirefoxPage { *; }
-keep class org.obsandroid.port.BrowserObsApi { *; }
-keep class org.obsandroid.port.LauncherActivity { *; }
-keep class org.obsandroid.port.ModeSwitchActivity { *; }
-keep class org.obsandroid.port.PictureInPictureActivity { *; }
-keep class org.obsandroid.port.GraphicsProbeService { *; }
-keep class org.obsandroid.port.DeviceHardwareProfiler { *; }
-keep class org.obsandroid.port.ObsQuickTiles { *; }
-keep class org.obsandroid.port.StreamQuickTileService { *; }
-keep class org.obsandroid.port.RecordQuickTileService { *; }
-keep class org.obsandroid.port.ReplayQuickTileService { *; }
-keep class org.obsandroid.port.OnDemandModuleManager { *; }
-dontwarn com.google.android.play.core.**

# Keep native methods everywhere
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Qt 6 Android bindings
-keep class org.qtproject.** { *; }
-dontwarn org.qtproject.**

# Mozilla GeckoView
-keep class org.mozilla.gecko.** { *; }
-keep class org.mozilla.geckoview.** { *; }
-dontwarn org.mozilla.gecko.**
-dontwarn org.mozilla.geckoview.**

# Google MediaPipe Tasks Vision
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**

# Flutter Embedding
-keep class io.flutter.** { *; }
-dontwarn io.flutter.**

# Android KeyStore reflection used by SecretStore
-keep class android.security.keystore.KeyGenParameterSpec$Builder { *; }
