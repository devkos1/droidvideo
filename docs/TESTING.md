# Verification report — 0.4.1

Windows x64, December 7, 2026. Video and audio fixtures are synthetic. [Magyar változat](TESTING.hu.md).

## Summary of 0.4.1 changes

- **Virtual camera switch & auto-enable:** fixed a UI race where the virtual camera switch snapped back off before the request ran, enabled the installed DirectShow virtual camera automatically when video starts, and kept user on/off choices across restarts.
- **Video-only speedups:** added a one-click phone microphone toggle that stops audio capture/encoding and gives the H.264 encoder +12% bitrate headroom; raised the Android video queue and TCP send buffer so audio packets never stall video keyframes; replaced per-frame `Buffer.concat` copies in the virtual camera pipe with corked writes; raised desktop preview cap to 60 fps.
- **Mobile hotspot & USB tethering discovery:** Android now scans hotspot/tethering interfaces (`ap*`, `softap*`, `swlan*`, `rndis*`, `usb*`, `wlan*`) alongside Wi-Fi and answers unicast discovery probes so Windows Firewall allows automatic detection on public hotspot networks.
- **Clean Android background exit:** leaving the app while idle now cleanly shuts down the foreground service, and the notification includes a direct Stop & Quit action.

## Automated checks run

- **Desktop unit tests (`npm --prefix desktop test`):** 30 / 30 passed — including virtual camera auto-enable, toggle, idle arming and restart persistence tests.
- **Native video & DirectShow (`tools/verify-native.py`):** passed DirectShow class factory and 1080p60/4K30 capability checks and 16 pixel-exact NV12/I420 rotation/tiling/acknowledgement cases.
- **Native H.264 D3D11 + software decode (`tools/verify-h264.py`):** passed 1080p60 D3D11 (0.801s), 1080p60 software (0.598s), 4K30 D3D11 (0.875s) and 4K30 software (0.879s), all delivering live frames before the 5th input packet.
- **Native AAC audio (`tools/verify-audio.py`):** passed mono/stereo 48 kHz ADTS decoding, 1 kHz tone verification, channel switches and malformed packet rejection.
- **Isolated OBS Studio libobs (`tools/verify-obs.py`):** passed dual active OBS sources receiving decoded 1080p and 4K frames, phone PCM reaching the OBS audio capture callback, and idle shutdown in 0.049s.
- **Android build & lint (`:app:assembleDebug :app:lintDebug`):** passed with `minSdk 24`, `versionCode 9`, `versionName 0.4.1`.
- **Package, icon & privacy checks:** verified bundled `.asar`, APK, ADB, native DLL/EXE files, licenses, tracked-only source archive (`git ls-files`), and all 7 PE icon sizes.

## Still requiring physical device testing

- Real-phone sustained 4K30/1080p60 thermals, A/V sync, and vendor-specific ROM quirks (MIUI/HyperOS/OneUI) on older Android 7–11 devices.
- Real elevated UAC setup on clean Windows machines and non-default OBS install folders.
- Standalone native Windows virtual microphone driver for non-OBS apps (in progress; OBS phone audio works without it).
