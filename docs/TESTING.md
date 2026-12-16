# Verification report — 0.6.0

Windows x64 + Linux CI, December 16, 2026. Video and audio fixtures are synthetic. [Magyar változat](TESTING.hu.md).

## Summary of 0.6.0 changes

- **4K & multi-format DirectShow virtual camera fix (64-bit & 32-bit):** `droidvideo-camera.dll` (and new 32-bit `droidvideo-camera-x86.dll`) now advertise active/last resolution first followed by `3840x2160@30`, `2560x1440@30`, `1920x1080@60/30`, `1280x720@60/30`, and `640x480@30` across **all four** pixel formats (`NV12`, `YUY2`, `I420`, and `RGB32` with `BI_RGB`); `OutputPin::Connect` now honors requested media types and falls back across `mtList`; `SetFormat` supports `VIDEOINFOHEADER2` and top-down RGB32; `FrameOutput` persists `%APPDATA%\droidvideo-virtualcam.txt`; and existing Windows users get a 1-click **Update camera** button when `cameraUpdateAvailable` is true.
- **Camo-style live Image & Framing controls + saved profiles:** real-time Brightness, Contrast, Gamma, Saturation, Temperature, Tint, Sharpness, Digital Zoom (`1.0×–4.0×`), Pan X/Y, Vertical Flip, 6 color looks (`Natural`, `Crisp`, `Warm`, `Cool`, `Cinema`, `B&W`), and named camera profiles — executed natively in `FrameOutput` NV12 LUT/zoom/sharpen (affecting **OBS Studio and Virtual Camera** identically) and mirrored at 60 fps in the preview via GPU-accelerated SVG filters.
- **Linux support (`v4l2loopback` + `ffmpeg` + `adb` + `AppImage`/`deb`/`tar.gz`):** full Linux virtual camera backend (`desktop/lib/linux-vcam.cjs`) supporting up to 4K30/1080p60 and all color/framing adjustments via FFmpeg filtergraph, `pkexec` `v4l2loopback` setup script (`linux/install-v4l2loopback.sh`), native `adb` discovery, PNG tray/app icon, and GitHub Actions `ubuntu-latest` build workflow.
- **Antivirus false-positive hardening (`docs/SECURITY.md`):** replaced double-Base64 `-EncodedCommand` / `-WindowStyle Hidden` PowerShell elevation with clean static `-File Elevate-Setup.ps1`, added PE `VERSIONINFO` metadata and Control Flow Guard (`/GUARD:CF`, `/DYNAMICBASE`, `/NXCOMPAT`, `/HIGHENTROPYVA`) to all 5 native binaries, and added plain `DroidVideo-0.6.0-Windows-x64.zip` alongside the portable EXE.

## Automated checks run

- **Desktop unit tests (`npm --prefix desktop test`):** 38 / 38 passed — including clean `-File` elevation (asserting zero `-EncodedCommand`), camera DLL update detection, `/api/video-adjust` clamping + DVPC binary packet encoding, Linux `Components` + `v4l2loopback` discovery + live `ffmpeg` filtergraph execution, Pro mode controls, iOS HTTPS/WSS bridge, and OBS 33+ plugin layout.
- **Native DirectShow, pixel conversion, Camo NV12 processor & PE hardening (`tools/verify-native.py`):** passed 4K30/1080p60 `NV12`/`YUY2`/`I420`/`RGB32` capabilities, `SetFormat`/`QueryAccept`, bottom-up & top-down RGB32 conversion, all 16 pixel-exact NV12/I420 rotation cases, live Camo DVPC adjustments (B&W, brightness, vertical flip, 2× zoom+pan, warm temperature), and PE `/GUARD:CF` + `VERSIONINFO` verification on all 5 x64/x86 binaries.
- **Native H.264 D3D11 + software decode (`tools/verify-h264.py`):** passed 1080p60 and 4K30 on both D3D11 hardware and software decode paths.
- **Native AAC audio (`tools/verify-audio.py`) & isolated OBS Studio libobs (`tools/verify-obs.py`):** passed 48 kHz mono/stereo ADTS decode and dual active 1080p/4K OBS sources with phone PCM audio.
- **Android build & lint (`:app:assembleDebug :app:lintDebug`):** passed with `minSdk 24`, `versionCode 12`, `versionName 0.6.0`.
- **Package, icon & privacy checks:** verified bundled `.asar`, APK, ADB, x64 + x86 camera DLLs, `Elevate-Setup.ps1`, licenses, tracked-only source archive, and all 7 PE icon sizes.
