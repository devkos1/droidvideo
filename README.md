<p align="center">
  <img src="assets/branding/icon.svg" width="92" height="92" alt="DroidVideo icon">
</p>

<h1 align="center">DroidVideo</h1>

<p align="center">
  <b>Turn any Android phone (7.0+) or iPhone/iPad into a Windows or Linux webcam and microphone.</b><br>
  USB, Wi-Fi, or Mobile Hotspot · up to 4K30 / 1080p60 · native OBS Studio 33+ plugin, Windows DirectShow &amp; Linux v4l2loopback virtual camera.<br>
  A free, open-source alternative to DroidCam, Iriun, iVCam, Camo, MyCam and Plugcam. No watermark, no ads, no account.
</p>

<p align="center">
  <a href="https://github.com/devkos1/droidvideo/releases/latest"><img src="https://img.shields.io/github/v/release/devkos1/droidvideo?label=download&color=16a34a" alt="Download latest release"></a>
  <img src="https://img.shields.io/badge/Windows-10%20%7C%2011%20(64--bit)-2563eb" alt="Windows 10 and 11 64-bit">
  <img src="https://img.shields.io/badge/Linux-AppImage%20%7C%20deb%20(v4l2loopback)-ea580c" alt="Linux AppImage and deb">
  <img src="https://img.shields.io/badge/Android-7.0%2B-16a34a" alt="Android 7.0 and newer">
  <img src="https://img.shields.io/badge/iPhone%20%2F%20iPad-Safari%20(no%20app)-334155" alt="iPhone and iPad via Safari">
  <a href="LICENSE"><img src="https://img.shields.io/github/license/devkos1/droidvideo?color=555" alt="License"></a>
</p>

<p align="center">
  <b>English</b> · <a href="docs/SETUP.hu.md">Magyar útmutató</a> · <a href="docs/SECURITY.md">Security &amp; AV</a> · <a href="https://devkos1.github.io/droidvideo/">Project website</a>
</p>

<p align="center">
  <img src="docs/screenshots/studio.png" width="880" alt="DroidVideo desktop window showing live 1080p60 stream, audio meter, battery telemetry, OBS and virtual camera outputs, and camera controls">
</p>

## Why DroidVideo

- **Android 7.0+ and zero-install iPhone / iPad.** Use an old Android phone from a drawer (API 24+, with Eco mode and software encoder fallback) or scan a QR code on an **iPhone / iPad** (iOS 16.4+ Safari) without installing anything from the App Store.
- **Video + 48 kHz phone microphone.** Hardware-encoded **H.264 (High Profile)** up to **4K30 or 1080p60** plus **48 kHz AAC-LC phone microphone audio** (128 kbps mono / 192 kbps stereo, Voice noise reduction or raw Studio mode, live VU meter). Need maximum video speed? One toggle turns the mic off and gives the H.264 encoder extra bitrate headroom.
- **Native OBS Studio 33+ plugin and 4K virtual camera (Windows & Linux).** On Windows, OBS gets a dedicated **DroidVideo Camera + Audio** source (installed to `%ProgramData%\obs-studio\plugins\droidvideo-obs\` with zero legacy warnings), and **DroidVideo Camera** registers both 64-bit and 32-bit DirectShow filters advertising up to **4K30 / 1080p60** across `NV12`, `YUY2`, `I420`, and `RGB32` (for stop-motion apps, Discord, Zoom, Teams, Meet, and browsers). On Linux, DroidVideo streams directly to `v4l2loopback` via `ffmpeg` for OBS, Zoom, Discord, Chrome, Firefox, and stop-motion software.
- **Works over USB, Wi-Fi, and phone Mobile Hotspot.** Bundled `adb.exe` on Windows (and system `adb` on Linux) handles USB with no Android SDK needed. On Wi-Fi or your phone's mobile hotspot, DroidVideo finds your phone automatically and pairs with a 6-digit code over TLS 1.2 ECDSA with channel-bound HMAC authentication.
- **Image & Framing controls + Pro mode with green focus peaking.** Real-time **Image & Framing** drawer (brightness, contrast, gamma, saturation, temperature, tint, sharpness, digital zoom & pan X/Y, vertical flip, 1-click color looks, and saved camera profiles) processed directly in the native NV12 / FFmpeg pipeline so every adjustment applies live to preview, OBS, and virtual camera — plus collapsible **Pro mode** with manual focus (`∞ → Macro`), live preview-only neon-green **focus peaking**, manual ISO/shutter, AE/AWB lock, OIS/EIS stabilization, torch, OLED dim mode, and gravity-sensor rotation.
- **Privacy & antivirus transparency.** Camera automatically stops when Windows locks (`Win+L`), quick Stop/Start lives right in the system tray, and Windows ships as a clean plain **`.zip`** (no `%TEMP%` self-extractor, zero encoded PowerShell, PE `VERSIONINFO` + `/GUARD:CF` on all native binaries; see [docs/SECURITY.md](docs/SECURITY.md)).

<p align="center">
  <img src="docs/screenshots/connect.png" width="880" alt="DroidVideo start screen with auto-detected phone, QR code download, iPhone tab, and one-click OBS and virtual camera installation">
</p>

## How it compares

Free-tier limits change over time, so each name links to its own site.

| | **DroidVideo** | [MyCam](https://github.com/whoissaaif/mycam) | [Plugcam](https://github.com/Qwinty/plugcam) | [DroidCam](https://droidcam.app/) | [Iriun](https://iriun.com/) | [iVCam](https://www.e2esoft.com/ivcam/) | [Camo](https://camo.com/) |
|---|---|---|---|---|---|---|---|
| **Status / license** | **Active · Open source** | Archived (v1.8) · MIT | Active · Open source | Freemium | Freemium | Paid / trial | Freemium |
| **Free quality** | **4K30 / 1080p60, no watermark** | Up to 4K | Up to 4K30 / 60 | 480p (HD watermarked) | Watermarked | Watermarked / 480p | 720p (watermarked) |
| **Android + iOS** | **Android 7.0+ &amp; iOS (no app)** | Android &amp; iOS (no app) | Android 12+ only | Android &amp; iOS | Android &amp; iOS | Android &amp; iOS | Android &amp; iOS |
| **Phone microphone** | **Yes (48 kHz AAC in OBS)** | No | No | Yes | Yes | Yes | Paid |
| **Native OBS plugin** | **Yes (OBS 33+ video + audio)** | No | No | Separate plugin | No | No | No |
| **Camera controls** | **Color & framing (brightness/contrast/gamma/temp/tint/sharpen/zoom/pan/profiles) + Pro MF/ISO/shutter + focus peaking** | Lens, zoom, torch | Lens, zoom, color | Basic free, rest paid | Basic | Most paid | Most paid |
| **Desktop platforms** | **Windows (clean ZIP / portable EXE) &amp; Linux (AppImage / deb)** | Windows / macOS | Windows only | Windows / Linux | Win / Mac / Linux | Windows only | Windows / macOS |
| **Win+L lock auto-stop** | **Yes** | Yes | No | No | No | No | No |

## Get started

Download from the [**latest release**](https://github.com/devkos1/droidvideo/releases/latest):

### Android (USB, Wi-Fi, or Mobile Hotspot)
1. **Windows:** Extract **DroidVideo-0.6.0-Windows-x64.zip** (recommended — instant launch, no `%TEMP%` self-extractor) and open `DroidVideo.exe` (or run single-file **DroidVideo-0.6.0-Windows.exe**). `adb.exe`, the OBS 33+ plugin, 64-bit & 32-bit virtual camera DLLs, and the Android APK are all bundled inside.
   **Linux:** Run **DroidVideo-0.6.0-Linux-x86_64.AppImage** (or install the `.deb`), and install `ffmpeg`, `adb`, and `v4l2loopback-dkms` for your distro (`sudo apt install ffmpeg adb v4l2loopback-dkms` / `sudo pacman -S ffmpeg android-tools v4l2loopback-dkms` / `sudo dnf install ffmpeg android-tools v4l2loopback`).
2. Put **DroidVideo-0.6.0-Android.apk** on your phone by scanning the QR code shown in the desktop app, or by plugging in a USB cable and clicking **Install phone app**.
3. Open **DroidVideo** on your phone and follow the interactive setup checklist (permissions, USB debugging, or 6-digit Wi-Fi/hotspot code).
4. Back on your PC, your phone appears automatically at the top. Click **Connect & Start**.

### iPhone / iPad (no app to install)
1. Open DroidVideo on Windows or Linux and click the **iPhone / iPad (no app)** tab in Step 1.
2. Scan the QR code with the iPhone Camera app (iOS 16.4+ Safari, same Wi-Fi or hotspot).
3. The first time only, tap **Show Details → visit this website** (local self-signed TLS certificate generated on your PC).
4. Allow camera access and tap **Start camera** — DroidVideo automatically switches to the Live Studio view and feeds your virtual camera and OBS.

### Using it in OBS Studio
1. Close OBS Studio.
2. In DroidVideo, click **Install** (or **Update plug-in**) next to **OBS Studio** and accept the Windows permission prompt. DroidVideo installs into `C:\ProgramData\obs-studio\plugins\droidvideo-obs\` (OBS 33+ standard layout) and removes any legacy `Program Files` copy.
3. Reopen OBS Studio and add **Sources → + → DroidVideo Camera + Audio**.

### Using it in Discord, Zoom, Teams or a browser
1. Click **Install** next to **Windows virtual camera** once.
2. Once installed, **DroidVideo Camera** starts automatically whenever your video starts (you can still toggle it off anytime, or turn off **Phone microphone** for lower latency and extra video bitrate).
3. Choose **DroidVideo Camera** in Discord, Zoom, Teams, Google Meet, Chrome, Edge or Firefox.

> Note: A standalone native Windows virtual microphone driver for non-OBS apps is still in development; phone microphone audio works directly inside OBS without any extra audio driver.

## Tips for old phones and long streams

- **Old or warm phone?** Pick **Eco** under *Quality / Bitrate* and turn off **Phone preview (off = cooler)**, or tap **Dim** on the phone to black out OLED screens while foreground streaming continues cleanly.
- **Lower PC load during streams:** click **Tray mode** (or **Pause preview**). Right-click the Windows tray icon anytime to stop/start the camera without reopening the window.
- **Privacy on lock:** leaving **Auto-stop on Windows lock (Win+L)** enabled automatically stops your phone camera the moment you lock Windows.

## How it works

```text
Android (Camera2 + MediaCodec H.264 High + 48 kHz AAC-LC)
  └─ USB (bundled adb) or Wi-Fi / Hotspot (TLS 1.2 ECDSA + 6-digit HMAC PIN)
iPhone / iPad (Safari 16.4+ WebCodecs H.264 + optional AAC)
  └─ Local PC HTTPS/WSS server (pure-JS ECDSA P-256 cert + per-session token)
       └─ Windows app (Electron UI + WebCodecs 60 fps preview + Win+L lock guard)
            ├─ droidvideo-vcam-writer.exe (Media Foundation D3D11 / SW H.264 → NV12 shared memory)
            ├─ droidvideo-audio-bridge.exe (Media Foundation AAC → 48 kHz PCM shared memory)
            ├─ droidvideo-obs.dll (OBS Studio 33+ native source: video + phone/PC audio)
            └─ droidvideo-camera.dll (64-bit DirectShow virtual camera)
```

Decoding runs in isolated helper processes outside OBS so a dropped phone or bad frame cannot freeze or crash OBS.

## Build from source & verification

See [docs/BUILD.md](docs/BUILD.md) for the complete Windows + Android build steps, and [docs/TESTING.md](docs/TESTING.md) for automated verification results and known limits.

## License

Original DroidVideo code is licensed under [MIT](LICENSE). Native Windows components include GPL-2.0-or-later and LGPL-2.1-or-later code (OBS shared-memory queue and libdshowcapture). Full notices and the matching source archive are bundled inside every Windows release (**Licenses & source** in the app footer); see [docs/THIRD-PARTY.md](docs/THIRD-PARTY.md) and [native/THIRD-PARTY.md](native/THIRD-PARTY.md).
