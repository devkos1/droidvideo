# Verification report — 0.5.1

Windows x64, December 7, 2026. Video and audio fixtures are synthetic. [Magyar változat](TESTING.hu.md).

## Summary of 0.5.1 changes

- **Collapsible Pro camera drawer (Android + Desktop + Web `ImageCapture`):** manual focus distance slider (`∞ → Macro`, handling both calibrated diopters and uncalibrated `%` scales), manual ISO and shutter speed (including relaxed `LIMITED`/`CONTROL_AE_MODE_OFF` support for wider budget/mid-range Android compatibility plus 4:3 preview fallback), AE Lock, AWB Lock, 1-click Lock All / Reset Auto, and live `CaptureResult` readback (`MF/AF · ISO · Shutter`).
- **Live green Focus Peaking (preview-only):** real-time Laplacian edge detection overlays neon-green focus points on the desktop canvas (`60 fps`, `player.js`) and Android preview (`MainActivity.java`) during manual focus, toggleable and strictly excluded from OBS and the DirectShow virtual camera.
- **Sticky desktop preview & English default:** camera preview stays pinned beside the inspector while scrolling Pro controls (`position: sticky` + viewport-aware `max-block-size`), and Desktop, Android, and iPhone Safari interfaces now default to English on first launch (Hungarian remains one click away).

## Automated checks run

- **Desktop unit tests (`npm --prefix desktop test`):** 34 / 34 passed — including Pro mode manual focus/ISO/shutter/lockAll forwarding, pure-JS X.509 ECDSA cert verification, Annex-B SPS/PPS splitting, authenticated iOS HTTPS/WSS bridge routing to virtual camera, Windows lock auto-stop, OBS 33+ modern/legacy plugin detection, and virtual camera auto-enable/toggle persistence.
- **Native video & DirectShow (`tools/verify-native.py`):** passed DirectShow class factory and 1080p60/4K30 capability checks and 16 pixel-exact NV12/I420 rotation/tiling/acknowledgement cases.
- **Native H.264 D3D11 + software decode (`tools/verify-h264.py`):** passed 1080p60 D3D11 (0.801s), 1080p60 software (0.598s), 4K30 D3D11 (0.875s) and 4K30 software (0.879s), all delivering live frames before the 5th input packet.
- **Native AAC audio (`tools/verify-audio.py`):** passed mono/stereo 48 kHz ADTS decoding, 1 kHz tone verification, channel switches and malformed packet rejection.
- **Isolated OBS Studio libobs (`tools/verify-obs.py`):** passed dual active OBS sources receiving decoded 1080p and 4K frames, phone PCM reaching the OBS audio capture callback, and idle shutdown in 0.049s.
- **Android build & lint (`:app:assembleDebug :app:lintDebug`):** passed with `minSdk 24`, `versionCode 11`, `versionName 0.5.1`.
- **Package, icon & privacy checks:** verified bundled `.asar`, APK, ADB, native DLL/EXE files, licenses, tracked-only source archive (`git ls-files`), and all 7 PE icon sizes.

## Still requiring physical device testing

- Real-phone sustained 4K30/1080p60 thermals, A/V sync, and vendor-specific ROM quirks (MIUI/HyperOS/OneUI) on older Android 7–11 devices.
- Real elevated UAC setup on clean Windows machines and non-default OBS install folders.
- Standalone native Windows virtual microphone driver for non-OBS apps (in progress; OBS phone audio works without it).
