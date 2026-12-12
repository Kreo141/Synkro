# Consumer ProGuard rules for :feature-screen (Tasks S-08 & S-09)
# Keep Shizuku UserService entry point and AIDL binder interface for reflection instantiation.
-keep class com.synkro.server.feature.screen.shizuku.SynkroScrcpyUserService {
    public <init>(...);
    *;
}
-keep interface com.synkro.server.feature.screen.shizuku.ISynkroScrcpyUserService { *; }
-keep class com.synkro.server.feature.screen.shizuku.ISynkroScrcpyUserService$Stub { *; }
