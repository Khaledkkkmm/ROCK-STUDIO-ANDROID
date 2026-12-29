# ROCK STUDIO ANDROID - R8 / ProGuard Hardening Rules
# Developer: KHALED ABD EL MONIEM | V1.0.0 /2027

# Aggressive optimization & obfuscation while keeping Android components safe
-repackageclasses 'r'
-allowaccessmodification
-renamesourcefileattribute SourceFile
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# Remove debug logging in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
}

# Keep AndroidManifest components
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.content.ContentProvider

# Keep ViewBinding generated classes
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static ** inflate(...);
    public static ** bind(...);
}

# Keep Google Play Integrity API & GMS Task classes
-keep class com.google.android.play.core.integrity.** { *; }
-keep class com.google.android.gms.tasks.** { *; }
-dontwarn com.google.android.play.core.**

# Keep Kotlin coroutines internals safe
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }

# Keep @RequiresApi Android 10+ internal audio helper safely isolated
-keep class com.khaled.rockstudio.record.InternalAudioCapture { *; }

# Keep data models parsed via JSON
-keepclassmembers class com.khaled.rockstudio.updater.UpdateInfo { *; }
-keepclassmembers class com.khaled.rockstudio.data.VideoItem { *; }
