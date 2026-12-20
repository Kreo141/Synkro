# IG-2 physical verification · Milestone 2

**Status — proceeding to Milestone 3 (owner-approved).** The owner confirmed smooth Shizuku streaming at `bc4ab29` and MediaProjection consent + live video at `6edc360` on an Infinix X6853 (Android 16) with Linux, and approved proceeding into Milestone 3. Remaining full-matrix checks below (multi-OEM Pixel/Samsung/Xiaomi matrix, 60-minute soak, and 240 FPS glass-to-glass camera timing) remain unexecuted and deferred to Milestone 6 (`I-07`/`I-08`).

## 1. Prepare a matched pair

1. Pick one main commit with green [Android](https://github.com/Kreo141/Synkro/actions/workflows/android-server.yml), [desktop](https://github.com/Kreo141/Synkro/actions/workflows/desktop-client.yml) and [loopback](https://github.com/Kreo141/Synkro/actions/workflows/integration-m1.yml) runs. Download and extract `synkro-android-debug-apk` and `synkro-desktop-linux` for that commit. On Windows extract `synkro-desktop-windows` including DLLs.
2. With a trusted USB debugging connection, run `adb devices` and `adb install -r app-debug.apk`. You can also sideload the APK. If Android reports an incompatible signing key, preserve the installation and use a build signed with the previous key. Uninstalling would erase pairing and keys. On Linux, check `ldd ./synkro-desktop | grep 'not found'`, install missing runtime libraries, then `chmod +x ./synkro-desktop && ./synkro-desktop`.
3. Enable Android notifications for Synkro, including **Screen sharing requests** when available. Leave **Synkro Remote Input** off initially. Enable **Screen Streaming**, **Remote Input** and **Clipboard Sync** on the phone. Start the server. If already paired, use **Connect WSS**. Otherwise follow [IG-1 pairing](IG1_VERIFICATION_RUNBOOK.md#b-out-of-band-qr-pairing--spki-pinning). Use the Tailscale address for both TCP 8443 and 8444.
4. On Linux, run `tailscale ping <phone-tailnet-IP>`. Save the output showing a direct endpoint. A DERP-only run is useful for recovery testing but does not demonstrate P2P latency. Record device and monitor refresh rates, scale, GPU, decoder, OS builds, network type, SHA and UTC start time.
5. From the repository root, run `adb push tests/integration/ig2-target.html /sdcard/Download/`. Open the file from Downloads in an Android browser with JavaScript enabled, default zoom and no magnification. It works offline. If the file viewer blocks scripts, use a local browser over USB with `adb reverse tcp:8765 tcp:8765`, run `python3 -m http.server 8765 --bind 127.0.0.1 --directory tests/integration` and open `http://127.0.0.1:8765/ig2-target.html` on the phone. Remove the mapping afterwards with `adb reverse --remove tcp:8765`.
6. Use synthetic text and a non-sensitive test screen. Keep tokens, pairing codes, private clipboard data and protected content out of reports. Record timings with an external camera where possible.

## 2. Launch and consent

- [ ] Start and authorize Shizuku. On desktop choose **Native Screen Mirror → Stream settings → Auto**, 720p, 30 FPS, 4 Mbps, H.264, physical screen on. Click **Launch Native Mirror**. Verify the Shizuku mode label, advancing timer, usable input and first frame within 2 seconds on P2P. Leave the page static for 30 seconds, then resume motion. A static screen with healthy pongs must not reconnect.
- [ ] Stop, explicitly choose **MediaProjection** while Shizuku is still available, and launch. Desktop should wait with a cancel control. Until local approval there should be no mirrored content or remote input. Tap the Synkro request on the phone, select the entire screen if prompted, then approve Android's system dialog. Time the first frame from approval separately from time spent in the dialog. Confirm Android's active capture indicator and Synkro stop notification. Expect view-only mode with Accessibility off.
- [ ] Repeat with Shizuku stopped or its authorization removed and **Auto** selected. Verify fallback and updated capabilities. Explicit Shizuku should fail with guidance. Block the request notification channel and verify an actionable failure, then re-enable it.
- [ ] In separate launches, decline the notification, cancel the system dialog, use **Cancel sharing request** on desktop, and ignore a request for over 60 seconds. Each must clear the pending session and return to idle with feedback. A stale dialog approval must not start sharing. Launch again and approve to check recovery.
- [ ] Stop active sharing from the Android system chip, then in another run from the Synkro sharing notification. Video and control must stop promptly. Confirm the service and capture indicator disappear, no automatic reapproval occurs, and a new launch requires a fresh tap. Repeat for desktop Stop, owner disabling Screen Streaming, server kill switch and paired-client revocation (last, since it requires pairing again). Inspect `adb shell dumpsys media_projection` and `adb shell dumpsys activity services com.synkro.server` after teardown.

## 3. Input and rotation

1. For fallback input, use Android Settings → Accessibility → installed/downloaded services → **Synkro Remote Input**. If Android blocks this sideloaded app, review its origin before using App info → ⋮ → **Allow restricted settings** where available. Enable the service yourself, then start a new session. Keep the Android Remote Input switch on.
2. Run the following checks on both backends. Repeat at 100%, 150% and 200% desktop scale, including a resized, letterboxed window. Collect results on Infinix and the required Pixel, Samsung and Xiaomi devices. Record unavailable combinations as outstanding.
   - [ ] Click the centers of all nine crosshairs at native resolution. Record signed Δx and Δy in portrait and landscape. Each axis must be within ±2 phone pixels. Confirm letterbox clicks never land on the phone. For borderline browser rounding or scaled video, verify against Android Developer options → Pointer location and actual target coordinates. Disable Pointer location afterwards.
   - [ ] Rotate through supported 0°, 90°, 180° and 270° orientations with auto-rotate on. Within 500 ms video should fit without stretching or double rotation. Rotate mid-drag and check that stale coordinates never trigger an unintended tap. Repeat the corner checks after each rotation and quality change.
   - [ ] In a disposable note or long list test tap, long press, drag, swipe, wheel, Back, Home, Recents, notification shade, quick settings and volume. Check simultaneous touches where supported. Fallback replays one gesture on release. Power and rotation shortcuts should be unavailable in fallback.
   - [ ] Type `Synkro café 你好` into a plain editable field. Test replacing selected text. Check Enter, Tab, Backspace, Escape, arrows and Ctrl+C/V in Shizuku. Use **Send text** in fallback. Confirm raw keys are unavailable, a non-editable view fails gracefully and password fields reject fallback text.
   - [ ] Disable the owner input switch and verify controls stop while video continues. Re-enable, disable Accessibility during fallback and check for view-only behavior. Re-enable the service and start a new session to restore input.

## 4. Quality, clipboard and power

- [ ] With motion visible on each backend, use **Apply settings** to cycle 480p → 720p → 1080p → Native, 15 → 30 → 60 FPS and 0.5 → 4 → 16 Mbps. Change one value at a time. These are longest-edge limits (854/1280/1920/4096), frame caps and target bitrates. Log actual encoded dimensions, HUD FPS, bitrate, drops and time to stable video. Expect live PATCH within 1.5 seconds, same session, no additional consent. Verify **Force Keyframe** once. Unsupported configurations should give useful feedback.
- [ ] Choose H.265 when available and **Restart with new codec**. Verify a new session and new local approval for fallback. Switch back to H.264. Record hardware restrictions separately.
- [ ] Shizuku only, try **Push Desktop Clipboard**, **Push & Paste** and copying a new string on Android, then **Copy** on desktop. Verify exact text, no echo loop and no transfers after disabling Clipboard Sync. Check that fallback disables clipboard controls.
- [ ] Shizuku only, try screen-off at launch, the live toggle and Alt+O. Verify the panel actually blanks, input and motion continue, and quality changes preserve state. Confirm restoration on manual toggle, Stop, native window close, abrupt network loss, owner stop and capture failure. If the display stays dark, record the failure and use the phone's power button. Fallback must never attempt display power control.

## 5. Recovery, security and endurance

- [ ] Disable the active network for 5 seconds and restore it. Repeat for 15 seconds and a Wi-Fi ↔ cellular handoff. Record last good frame, stall indication, WSS recovery and first new frame. Target Shizuku video within 5 seconds of network restoration for the 5-second case and WSS within 10 seconds. Verify bounded recovery, no duplicate windows and working controls. Cancel one reconnect attempt. A lost fallback session must show guidance to launch and approve again. An explicit stop or revocation must not reconnect.
- [ ] Use an app with a known `FLAG_SECURE` test window containing only dummy data. Confirm Android blocks a normal screenshot of that window first. Enter and leave it repeatedly on both backends, including during rotation. The protected area must stay black or redacted with no exposed frames, crashes or bypass. Verify normal video resumes. A HUD flag is only possible when the platform reports protection.
- [ ] For each backend run 1080p30 H.264 on direct Tailscale for 60 minutes with continuous timer motion. Keep the device awake and note any thermal throttling. Sample memory at the start and every minute, including the mirror child. Log FPS, RTT, drops and responsiveness every 5 minutes. Repeat a harmless action periodically. Require no unplanned restarts, hangs, ANRs, missing controls or sustained RSS growth after warm-up. The [strategy](TESTING_STRATEGY.md) sets RSS budgets of 140 MB Android and 250 MB desktop. Report each process, combined desktop RSS and any shared-memory effects. Save post-stop readings to check release.

```sh
# Linux with adb. Start after the mirror opens. Keep this terminal running.
for i in $(seq 0 60); do
  date -u +%FT%TZ
  adb shell dumpsys meminfo com.synkro.server | grep -E 'TOTAL RSS|TOTAL PSS|^ *TOTAL '
  ps -C synkro-desktop -o pid,ppid,rss,etime,comm
  if [ "$i" -lt 60 ]; then sleep 60; fi
done | tee ig2-memory.log
```

## 6. Glass-to-glass latency

- [ ] Confirm direct path again. Set H.264, 1080p30, screen on. Tap **Start timer** on the test page. Film the phone and monitor side by side with both counters at the same camera scan height using a 240 FPS camera or faster. Keep the original recording and capture rate. Do this separately for both modes and any additional settings claimed.
- [ ] For at least 30 distinct counter values seen on both displays across the run, record the first camera frame showing each value on the phone and the first showing it on the monitor. Compute `(monitor frame − phone frame) × 1000 / capture FPS` ms. At 240 FPS one frame is 4.17 ms. Report missed values, raw samples, median, p95, maximum and measurement uncertainty. Flag every sample above 80 ms for review. Do not substitute network RTT or decoder time for this measurement.

## 7. Sign-off record

| Commit / device / OS / desktop / scale | Mode / quality / path | Check | Actual result and evidence | Pass, fail or pending |
| --- | --- | --- | --- | --- |
| Checkpoint build | Both | Sections 2–6 | Awaiting physical runs | Pending |

Attach sanitized observations, memory samples, latency frame pairs and issue references. Retest failures on the fixed build. Record unsupported combinations and unresolved device coverage explicitly. Restore normal permissions, disable optional Accessibility when finished and confirm no projection remains. Owner confirmation, passing applicable CI and the completed physical record are required to close I-02.
