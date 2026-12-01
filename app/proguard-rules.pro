# Keep WorkManager Workers / Android components registered in Manifest
-keep class com.suarez.coder.evolution.WeeklyWorker { *; }
-keep class com.suarez.coder.evolution.RepoSentinelWorker { *; }
-keep class com.suarez.coder.agent.QueueWorker { *; }
-keep class com.suarez.coder.ci.CiWatchService { *; }
-keep class com.suarez.coder.notifications.CoderMissionService { *; }
-keep class com.suarez.coder.notifications.CoderMissionReceiver { *; }

# Keep AndroidX Security Crypto / Tink keyset classes
-keepclassmembers class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Suppress optional JVM/desktop platform warnings pulled by OkHttp / Coroutines / Jsoup
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn java.lang.invoke.StringConcatFactory
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.annotations.Immutable

# Google LiteRT 2.3.0 (Bundled Runtime + GPU + MediaTek NPU JNI bridges)
-keep class com.google.ai.edge.litert.** { *; }
-keep class org.tensorflow.lite.annotations.UsedByReflection { *; }
-keep @org.tensorflow.lite.annotations.UsedByReflection class *
-keepclassmembers class * {
    @org.tensorflow.lite.annotations.UsedByReflection *;
}
-dontwarn com.qualcomm.qti.**
