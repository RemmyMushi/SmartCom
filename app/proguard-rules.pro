# --- Hardened R8 Anti-Reverse-Engineering Configuration ---
# Flatten all non-manifest classes into a single obfuscated package 'o'
-repackageclasses 'o'
-allowaccessmodification
-overloadaggressively
-mergeinterfacesaggressively
-optimizationpasses 5

# Strip Kotlin/Java source file names from bytecode and stack traces
-renamesourcefileattribute "a"

# Strip all debug logging and console prints from release APK bytecode
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
}
-assumenosideeffects class kotlin.io.ConsoleKt {
    public static void print(...);
    public static void println(...);
}

# Keep only minimal generic attributes required by Gson (no LineNumberTable or SourceFile)
-keepattributes Signature, *Annotation*, EnclosingMethod, InnerClasses
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken

# Preserve ONLY serialized JSON data structs and WorkManager reflection constructors
# SecurityVault, SmsCrypto, ForceUpdater, SmartRouter, SimManager stay fully obfuscated
-keep class com.smartcomm.app.ChatMessage { *; }
-keep class com.smartcomm.app.SmsGroup { *; }
-keep class com.smartcomm.app.SmsRetryWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.smartcomm.app.GroupSchedulerWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}