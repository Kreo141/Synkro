# Consumer ProGuard rules for :feature-screen (Tasks S-08 & S-09)
# Keep standalone UserService-free app_process bridge entry point invoked via IShizukuService.newProcess.
-keep class com.synkro.server.feature.screen.shizuku.SynkroScrcpyBridgeMain {
    public static void main(java.lang.String[]);
}
-keep class com.synkro.server.feature.screen.shizuku.ScrcpyBridgeController { *; }

# Keep legacy Shizuku UserService entry point and AIDL binder interface for reflection fallback.
-keep class com.synkro.server.feature.screen.shizuku.SynkroScrcpyUserService {
    public <init>(...);
    *;
}
-keep interface com.synkro.server.feature.screen.shizuku.ISynkroScrcpyUserService { *; }
-keep class com.synkro.server.feature.screen.shizuku.ISynkroScrcpyUserService$Stub { *; }
