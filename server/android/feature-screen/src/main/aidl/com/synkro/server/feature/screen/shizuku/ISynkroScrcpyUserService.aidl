package com.synkro.server.feature.screen.shizuku;

/**
 * Shizuku UserService binder contract running under uid 2000 (shell) to launch and bridge
 * pinned scrcpy-server v3.3.4 cleanly across Android 10-16 SELinux boundaries (Tasks S-08 & S-09).
 */
interface ISynkroScrcpyUserService {
    void startSession(
        in byte[] serverJarBytes,
        String expectedSha256,
        in String[] scrcpyArgs,
        String scidHex,
        int videoBridgePort,
        in byte[] videoNonce,
        int controlBridgePort,
        in byte[] controlNonce
    );

    void setDisplayPower(boolean on);

    void stopSession();

    boolean isRunning();

    void destroy();
}
