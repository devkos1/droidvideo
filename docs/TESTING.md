# Verification report — 0.4.0

Windows x64, December 7, 2026. Video and audio fixtures are synthetic. [Magyar változat](TESTING.hu.md).

## Summary of 0.4.0 changes

- **Old Android compatibility:** lowered `minSdk` from 28 (Android 9) to **24 (Android 7.0)** with Camera2 session and notification fallbacks, software H.264 fallback for <= 720p30, 540p/480p fallback resolutions, and milli-FPS range normalization.
- **Interactive onboarding & zero-clutter UI:** replaced the desktop sidebar/popup layout with an auto-scanning start screen, built-in ISO 18004 QR code download, one-click USB APK install & connect, LAN Wi-Fi discovery with channel-bound 6-digit HMAC-SHA256 PIN pairing over TLS 1.2, and an interactive Android setup checklist that checks permissions, Developer options, USB debugging, Wi-Fi and battery settings and opens each system screen directly.
- **Video & audio upgrades:** H.264 High Profile with safe fallback, live Eco / Balanced / Studio bitrate presets, OIS/EIS stabilization, white balance, rotation override, horizontal mirror (in desktop preview, OBS and DirectShow virtual camera), phone preview toggle, battery/temperature telemetry, default-on 48 kHz AAC-LC phone mic (128 kbps mono / 192 kbps stereo), Voice noise reduction / raw Studio modes, and live VU meter.

## Automated checks run

- **Desktop unit tests (`npm --prefix desktop test`):** 29 / 29 passed — covering ADB error handling, audio helper bounds and non-retry on failure, elevated installer quoting/validation, MPEG-TS framing, PacketParser chunk assembly, WebSocket/OBS server lifecycle, QR matrix + Reed-Solomon syndrome verification, PIN pairing input validation, Wi-Fi throughput recommendations, and native mirror header bit.
- **Native video & DirectShow (`tools/verify-native.py`):** passed DirectShow class factory and 1080p60/4K30 capability checks and 16 pixel-exact NV12/I420 rotation/tiling/acknowledgement cases.
- **Native H.264 D3D11 + software decode (`tools/verify-h264.py`):** passed 1080p60 D3D11 (0.801s), 1080p60 software (0.598s), 4K30 D3D11 (0.875s) and 4K30 software (0.879s), all delivering live frames before the 5th input packet.
- **Native AAC audio (`tools/verify-audio.py`):** passed mono/stereo 48 kHz ADTS decoding, 1 kHz tone verification, channel switches and malformed packet rejection.
- **Isolated OBS Studio libobs (`tools/verify-obs.py`):** passed dual active OBS sources receiving decoded 1080p and 4K frames, phone PCM reaching the OBS audio capture callback, and idle shutdown in 0.049s.
- **Android build & lint (`:app:assembleDebug :app:lintDebug`):** passed with `minSdk 24`, `versionCode 8`, `versionName 0.4.0`.
- **Package, icon & privacy checks:** verified bundled `.asar`, APK, ADB, native DLL/EXE files, licenses, tracked-only source archive (`git ls-files`), and all 7 PE icon sizes.

## Still requiring physical device testing

- Real-phone sustained 4K30/1080p60 thermals, A/V sync, and vendor-specific ROM quirks (MIUI/HyperOS/OneUI) on older Android 7–11 devices.
- Real elevated UAC setup on clean Windows machines and non-default OBS install folders.
- Standalone native Windows virtual microphone driver for non-OBS apps (in progress; OBS phone audio works without it).
