# Dynamic Island 1.0.0 (Mai)
Build: JAVA_HOME=/home/box/sdk/jdk21 ./gradlew assembleRelease  -> app/build/outputs/apk/release/app-release.apk
Copy to /workspace/DynamicIsland-1.0.0.apk. Signing key + passwords: /workspace/dynamic-island-keys (keep it; needed for updates).
Screenshots (JVM layoutlib via Paparazzi, no KVM on box): ./gradlew recordPaparazziDebug -> app/src/test/snapshots/images
Native Kotlin, no libraries, minSdk 23, targetSdk 36. Default pill color hot pink #FF2D8A with gradient.

## 1.1.0 Voice & Video Studio
- StudioActivity: clone voice (Media.extractAudio -> m4a copy or 24k wav), TTS (Voice.speak), voice change (Voice.convert), background (VideoJob, ML Kit selfie segmentation, max side 640, <=25 fps).
- Backends (free HF Spaces, Gradio /gradio_api/call API, Gradio.kt): TTS resembleai-chatterbox (ZeroGPU, anon quota per IP) -> olavaud-chatterbox-unlimited (CPU) -> quinoad-voice-clone-multilingual (XTTS, CPU). VC: angelarose210-chatterbox-vc (CPU).
- Optional HF token in the Studio for more ZeroGPU quota. Amazon Root CA1 bundled for Android 7 (network_security_config).
- Live backend test: LIVE=1 ./gradlew :app:testDebugUnitTest --tests '*BackendLiveTest*' (needs /tmp/srcM.wav). Box tests in /workspace/voice-test.

## 1.2.0 In-app updater
- Updater.kt + UpdateJobService (JobScheduler, daily, persisted; no WorkManager). Checks GitHub Releases latest API, compares tag to versionName, downloads the APK with Range resume and retries, verifies ZIP magic + package name/version/signature, then shows "Update ready — Install" (dialog + notification) and opens the system installer via FilesProvider.
- REQUEST_INSTALL_PACKAGES + unknown-apps settings on Android 8+; content:// URI (no file://) for Android 7.
- Settings: Auto update switch (default on) and Check for updates. Auto check on app start and once a day.
- Test: ./gradlew :app:testDebugUnitTest --tests '*UpdaterTest*'

## 1.3.0 Play clips on the island
- Play button on the compact island (Prefs.F_CLIPS, default on). Opens Mode.CLIPS, a compact list of saved studio clips (filesDir/saved_clips + Music/Dynamic Island + MediaStore).
- Clips.play routes to the loudspeaker at full volume; during MODE_IN_CALL / MODE_IN_COMMUNICATION uses STREAM_VOICE_CALL + USAGE_VOICE_COMMUNICATION and setSpeakerphoneOn (restored after). Music stream is often muted during calls.
- Stop button in the list. MODIFY_AUDIO_SETTINGS for speaker routing.

## 1.3.1 Bugfix
- Clips panel: X close, toggle play button, FLAG_WATCH_OUTSIDE_TOUCH + ACTION_OUTSIDE, Back (focusable only while open), auto-close after clip ends or 10s idle. collapse() always resizes the window. Caps overlay size. Never drop a still-attached window (prevents a second pill).
- Settings row + one-time tip to hide the phone's own heads-up / Brief pop-up style (does not cancel other apps' notifications).
- Studio speak/video: Cancel button; Voice/VideoJob/Updater respect cancel. Clip rows show first words of the script (sidecar .txt).
- Low-memory: App + services collapse the panel and stop clip playback.

## 1.3.2 Public download page
- Updater API now checks https://api.github.com/repos/awakenining4-crypto/dynamic-island-app/releases/latest (public, APK-only repo). versionCode 6.
- Publish each new APK to both repos until users have installed 1.3.2; then the source repo can be made private. Do not privatize dynamic-island before 1.3.2 is installed, or 1.3.1 clients stop seeing updates.

## 1.4.0 Home screen glass (iPhone Duo effect)
- DuoEffect.kt: when the home screen comes to the front (accessibility TYPE_WINDOW_STATE_CHANGED, launcher package from <queries> HOME + known launchers) or after unlock (USER_PRESENT / SCREEN_ON without keyguard, only if home was the last app), show a full-screen blurred copy of the home screen, hold 650 ms, fade out 1.4 s (clock-driven), remove. Hard timeout 4.5 s; also removed when leaving home, screen off, rotation, low memory, service off.
- Picture: AccessibilityService.takeScreenshot (Android 11+, canTakeScreenshot=true), downscaled to 1/4, 3 box-blur passes. Android 10 and older: wallpaper (WallpaperManager, if readable) blurred; if not readable, a soft frosted veil. Android 13+ blocks wallpaper for normal apps.
- Overlay: TYPE_ACCESSIBILITY_OVERLAY, FLAG_NOT_TOUCHABLE (touches always pass through). Drawn oversized 1.16x so tilt never shows edges.
- Tilt: rotation vector (fallback game rotation / gravity / accelerometer), gravity vector in screen coords vs baseline at show time, full shift at ~22 degrees, smoothed; sensor unregistered when hidden.
- Settings card "Home screen glass (iPhone Duo)": Glass effect + Tilt switches (both default on). Needs the accessibility service.
- versionCode 7. Paparazzi renders: ./gradlew recordPaparazziDebug --tests '*DuoTest*'.
