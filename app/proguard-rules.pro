# RainyScreenShot ProGuard / R8 rules

# Shizuku API & AIDL (rikka.shizuku.* + moe.shizuku.server.*)
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep interface moe.shizuku.** { *; }
-keep class * extends android.os.Binder { *; }
-keep class * implements android.os.IInterface { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# Porter Shizuku bridge (com.github.d4rken-org.porter-api:shizuku-bridge)
-keep class eu.darken.porter.** { *; }
-keep interface eu.darken.porter.** { *; }
-dontwarn eu.darken.porter.**

# Hilt / Dagger (supplemental rules alongside consumer-rules.pro)
-keepattributes *Annotation*, EnclosingMethod, Signature, InnerClasses
-keep @dagger.hilt.android.HiltAndroidApp class * { *; }
-keep @dagger.hilt.android.AndroidEntryPoint class * { *; }
-keep @dagger.hilt.android.lifecycle.HiltViewModel class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
-keep class dagger.hilt.** { *; }
-keep class * extends dagger.hilt.internal.GeneratedComponent { *; }
-dontwarn dagger.hilt.**
-dontwarn javax.inject.**

# kotlinx.serialization
-dontnote kotlinx.serialization.**
-keep,includedescriptorclasses class com.rainy.screenshot.**$$serializer { *; }
-keepclassmembers class com.rainy.screenshot.** {
    *** Companion;
}
-keepclasseswithmembers class com.rainy.screenshot.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Shell-uid internal audio capture (loaded dynamically via app_process)
-keep class com.rainy.screenshot.capture.audio.AudioCaptureMain {
    public static void main(java.lang.String[]);
    *;
}
-keep class com.rainy.screenshot.capture.audio.FakeContext { *; }
-keep class com.rainy.screenshot.capture.audio.AudioVideoMuxer { *; }
-keep class android.media.MediaMuxer { *; }
-keep class android.media.MediaExtractor { *; }
-keep class android.media.MediaCodec { *; }
-keep class android.media.AudioRecord { *; }
-keep class android.media.AudioFormat { *; }
-keep class android.media.AudioAttributes { *; }
-keep class android.media.AudioManager { *; }
-keep class android.media.audiopolicy.** { *; }
-dontwarn android.media.audiopolicy.**
-dontwarn android.app.ActivityThread