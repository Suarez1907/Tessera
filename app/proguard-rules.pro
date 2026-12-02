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

# Google LiteRT-LM 0.18.0 (Bundled JNI + MediaTek NPU / GPU / CPU runtime)
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.qualcomm.qti.**
-dontwarn java.lang.invoke.StringConcatFactory
