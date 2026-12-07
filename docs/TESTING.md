# Verification report — 0.5.0

Windows x64, December 7, 2026. Video and audio fixtures are synthetic. [Magyar változat](TESTING.hu.md).

## Summary of 0.5.0 changes

- **Zero-install iPhone / iPad camera mode (iOS 16.4+ Safari):** pure-Node ECDSA P-256 X.509 self-signed certificate generator (`desktop/lib/self-cert.cjs`) and on-demand local HTTPS + WSS bridge (`desktop/lib/ios-camera.cjs`) serving a responsive mobile WebCodecs H.264 (+ optional AAC) camera page (`ios.html`/`ios.js`/`ios.css`) via QR code, feeding desktop preview, DirectShow virtual camera, and OBS Studio seamlessly.
- **OBS Studio 33+ modern plugin layout:** installs `droidvideo-obs.dll` into `%ProgramData%\obs-studio\plugins\droidvideo-obs\` (OBS 33+ standard, removing legacy `Program Files` copies and legacy `bin\64bit` paths so OBS shows zero legacy warnings).
- **Android TLS 1.2 ECDSA hotspot fix, clean background streaming & rotation:** switched Android Wi-Fi TLS identity to ECDSA P-256 (`secp256r1`) with `DIGEST_NONE` and a loopback TLS 1.2 self-test; fixed TextureView double-rotation; cleanly restarts MediaCodec on capture-session preview detach/attach to prevent Qualcomm UBWC green corruption in background; added gravity-sensor auto-rotation (works without Android Auto-Rotate) and 1-tap Rotate buttons on both phone and PC; added automatic `123 456` spacing in the desktop PIN input and compact non-clipping Android toolbar chips.
- **Privacy & tray polish:** automatically stops camera streaming on Windows lock (`Win+L`, toggleable) and adds direct Stop/Start camera controls to the Windows system tray menu.

## Automated checks run

- **Desktop unit tests (`npm --prefix desktop test`):** 33 / 33 passed — including pure-JS X.509 ECDSA cert verification, Annex-B SPS/PPS splitting, authenticated iOS HTTPS/WSS bridge routing to virtual camera, Windows lock auto-stop, OBS 33+ modern/legacy plugin detection, and virtual camera auto-enable/toggle persistence.
- **Native video & DirectShow (`tools/verify-native.py`):** passed DirectShow class factory and 1080p60/4K30 capability checks and 16 pixel-exact NV12/I420 rotation/tiling/acknowledgement cases.
- **Native H.264 D3D11 + software decode (`tools/verify-h264.py`):** passed 1080p60 D3D11 (0.801s), 1080p60 software (0.598s), 4K30 D3D11 (0.875s) and 4K30 software (0.879s), all delivering live frames before the 5th input packet.
- **Native AAC audio (`tools/verify-audio.py`):** passed mono/stereo 48 kHz ADTS decoding, 1 kHz tone verification, channel switches and malformed packet rejection.
- **Isolated OBS Studio libobs (`tools/verify-obs.py`):** passed dual active OBS sources receiving decoded 1080p and 4K frames, phone PCM reaching the OBS audio capture callback, and idle shutdown in 0.049s.
- **Android build & lint (`:app:assembleDebug :app:lintDebug`):** passed with `minSdk 24`, `versionCode 10`, `versionName 0.5.0`.
- **Package, icon & privacy checks:** verified bundled `.asar`, APK, ADB, native DLL/EXE files, licenses, tracked-only source archive (`git ls-files`), and all 7 PE icon sizes.

## Still requiring physical device testing

- Real-phone sustained 4K30/1080p60 thermals, A/V sync, and vendor-specific ROM quirks (MIUI/HyperOS/OneUI) on older Android 7–11 devices.
- Real elevated UAC setup on clean Windows machines and non-default OBS install folders.
- Standalone native Windows virtual microphone driver for non-OBS apps (in progress; OBS phone audio works without it).
