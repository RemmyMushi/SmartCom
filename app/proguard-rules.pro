# --- Hardened R8 Anti-Reverse-Engineering Configuration ---
-repackageclasses 'o'
-allowaccessmodification
-overloadaggressively
-mergeinterfacesaggressively
-optimizationpasses 5
-renamesourcefileattribute "a"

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

-keepattributes Signature, *Annotation*, EnclosingMethod, InnerClasses
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken

-keep class com.smartcomm.app.ChatMessage { *; }
-keep class com.smartcomm.app.SmsGroup { *; }
-keep class com.smartcomm.app.SmsRetryWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.smartcomm.app.GroupSchedulerWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.smartcomm.app.LiveLocationWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}