# SilverLab has no reflection or JNI entry points. AndroidX / Compose / Kotlin ship their own
# consumer rules, and manifest components are kept automatically by AAPT2-generated rules.
# Only keep source file names and line numbers so release crash reports stay readable.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep the Kotlin coroutines service loader metadata used by Dispatchers
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# Keep JNI Vulkan Compute bridge and progress callback
-keep class com.silverlab.film.engine.VulkanComputeBridge { *; }
-keep interface com.silverlab.film.engine.VulkanComputeBridge$ProgressListener { *; }
-keep class * implements com.silverlab.film.engine.VulkanComputeBridge$ProgressListener {
    public void onProgress(float);
}
