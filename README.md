<p align="center">
  <img src="assets/branding/icon.svg" width="92" height="92" alt="DroidVideo icon">
</p>

<h1 align="center">DroidVideo</h1>

<p align="center">
  <b>Use any Android phone (Android 7.0+) as a Windows webcam and microphone.</b><br>
  USB or Wi-Fi, up to 4K30 or 1080p60, native OBS Studio plugin and Windows virtual camera.<br>
  A free, open-source alternative to DroidCam, Iriun, iVCam and Camo. No watermark, no ads, no account.
</p>

<p align="center">
  <a href="https://github.com/devkos1/droidvideo/releases/latest"><img src="https://img.shields.io/github/v/release/devkos1/droidvideo?label=download&color=16a34a" alt="Download latest release"></a>
  <img src="https://img.shields.io/badge/Windows-10%20%7C%2011%20(64--bit)-2563eb" alt="Windows 10 and 11 64-bit">
  <img src="https://img.shields.io/badge/Android-7.0%2B-16a34a" alt="Android 7.0 and newer">
  <a href="LICENSE"><img src="https://img.shields.io/github/license/devkos1/droidvideo?color=555" alt="License"></a>
</p>

<p align="center">
  <b>English</b> · <a href="docs/SETUP.hu.md">Magyar útmutató</a> · <a href="https://devkos1.github.io/droidvideo/">Project website</a>
</p>

<p align="center">
  <img src="docs/screenshots/studio.png" width="880" alt="DroidVideo desktop window showing live 1080p60 stream, audio meter, battery telemetry, OBS and virtual camera outputs, and camera controls">
</p>

## Why DroidVideo

- **Works on old phones too.** Supports **Android 7.0 (API 24)** and newer, so an old spare phone sitting in a drawer can become your permanent desk webcam. Includes an Eco mode and a switch to turn off the phone's own preview so older phones stay cool.
- **Video and microphone audio.** Streams hardware-encoded **H.264 (High Profile)** up to **4K30 or 1080p60** together with **48 kHz AAC-LC phone microphone audio** (128 kbps mono or 192 kbps stereo), with Voice noise reduction or raw Studio mode and a live VU level meter.
- **Direct OBS Studio plugin plus Windows virtual camera.** OBS Studio gets a native **DroidVideo Camera + Audio** source fed from shared memory (no FFmpeg decoder inside OBS, no extra copy in 4K). For Zoom, Discord, Teams, Google Meet, Chrome, Edge and Firefox, turn on the bundled **DroidVideo Camera** DirectShow virtual camera.
- **Guided setup that opens the right settings for you.** Open the Windows app and scan the QR code to get the phone app (or plug in a USB cable to install it in one click). On the phone, an interactive checklist checks permissions, Developer options, USB debugging, Wi-Fi and background battery settings automatically and jumps straight to each Android setting screen.
- **Easy USB or Wi-Fi.** Plug in a USB data cable and click **Connect & Start**. On Wi-Fi, the Windows app discovers your phone on the local network automatically — just enter the 6-digit code shown on your phone (encrypted with TLS 1.2 and channel-bound certificate authentication).
- **Full camera controls.** Switch front/rear and ultrawide/telephoto lenses, zoom, exposure compensation, tap/click-to-focus with focus lock, continuous autofocus, white balance, optical/electronic stabilization, rotation override, horizontal mirror, torch light, framing grid, screen dim, and live phone battery/temperature readout.
- **Free and local.** No watermarks, no resolution paywall, no ads, no cloud, no account. Everything stays on your USB cable or local Wi-Fi.

<p align="center">
  <img src="docs/screenshots/connect.png" width="880" alt="DroidVideo start screen with auto-detected phone, QR code download, and one-click OBS and virtual camera installation">
</p>

## How it compares

Free-tier limits change over time, so each name links to its own site.

| | **DroidVideo** | [DroidCam](https://droidcam.app/) | [Iriun](https://iriun.com/) | [iVCam](https://www.e2esoft.com/ivcam/) | [Camo](https://camo.com/) | [Plugcam](https://github.com/Qwinty/plugcam) | [Phone Link](https://support.microsoft.com/en-us/windows/apps/phonelink/use-your-mobile-device-s-camera) |
|---|---|---|---|---|---|---|---|
| **Price / open source** | **Free, open source** | Freemium | Freemium | Paid / trial | Freemium | Free, open source | Free (closed) |
| **Free quality** | **Up to 4K30 / 1080p60, no watermark** | 480p (HD watermarked) | Up to 4K (watermarked) | Watermarked / 480p | 720p (watermarked) | Up to 4K30 / 60 | 720p |
| **Old Android support** | **Android 7.0+** | Android 5+ | Android 5+ | Android 5+ | Android 7+ | Android 12+ | Android 9+ |
| **Phone microphone** | **Yes (48 kHz AAC in OBS)** | Yes | Yes | Yes | Paid | No | No |
| **Direct OBS plugin** | **Yes (video + audio)** | Separate plugin | No | No | No | No | No |
| **Camera controls** | **Lens, zoom, tap focus, exposure, WB, OIS/EIS, mirror, bitrate** | Basic free, rest paid | Basic | Most paid | Most paid | Lens, zoom, color | Switch lens, pause |
| **Phone app needed** | Yes (1-click USB / QR) | Yes | Yes | Yes | Yes | **None** | Link to Windows |
| **Ads / account** | **None** | Ads | Ads | Ads | Account | None | Microsoft account |

## Get started

Download the two files from the [**latest release**](https://github.com/devkos1/droidvideo/releases/latest):

1. Open **DroidVideo-0.4.0-Windows.exe** on your PC. ADB, the OBS plugin and the Windows virtual camera are already inside — no extra ZIP or command line needed.
2. Put **DroidVideo-0.4.0-Android.apk** on your phone by scanning the QR code shown in the Windows app, or by plugging in a USB cable and clicking **Install phone app**.
3. Open **DroidVideo** on your phone and follow the interactive setup checklist (camera/mic permissions, USB debugging or Wi-Fi 6-digit code).
4. Back on Windows, your phone appears automatically at the top. Click **Connect & Start**.

### Using it in OBS Studio

1. Close OBS Studio.
2. In DroidVideo, click **Install** next to **OBS Studio** and accept the Windows permission prompt.
3. Reopen OBS Studio and add **Sources → + → DroidVideo Camera + Audio**.

Phone microphone audio arrives in the same OBS source automatically once microphone permission is granted on the phone. In the OBS source properties you can switch between phone sound, a PC microphone, or muted. For 4K streaming, use this OBS source and leave the Windows virtual camera off to avoid extra frame copies.

### Using it in Discord, Zoom, Teams or a browser

1. Start video in DroidVideo.
2. Toggle **Windows virtual camera** on (the first time installs the camera filter; accept the Windows prompt).
3. Open or restart your call app and choose **DroidVideo Camera**.

> Note: **DroidVideo Camera** works in 64-bit DirectShow apps and browsers (OBS, Discord, Zoom, Chrome, Edge, Firefox, etc.). A standalone native Windows virtual microphone driver for non-OBS apps is still in development; phone audio inside OBS works without any extra audio driver.

## Tips for old phones and long streams

- **Old or warm phone?** Choose **Eco** under *Quality / Bitrate* and turn off **Phone preview (off = cooler)**. You can also tap **Dim** on the phone to turn the screen black while streaming continues in the foreground service.
- **Lower PC load during streams:** click **Tray mode** (or **Pause preview**) in the Windows app. DroidVideo stops decoding its own desktop preview while OBS and virtual camera output keep running at full resolution.
- **Unplugging / Wi-Fi drops:** Wi-Fi pairing uses your local router only. If Wi-Fi stutters, stop video and run **Wi-Fi link check** — DroidVideo measures your real throughput and recommends a matching resolution.

## FAQ

### Is DroidVideo a free, open-source alternative to DroidCam, Iriun, iVCam or Camo?

Yes. DroidVideo gives you up to 4K30 or 1080p60 video, full manual camera controls, and 48 kHz phone microphone audio over USB or Wi-Fi with no watermark, no ads, no time limit and no subscription.

### Does it work on old Android phones?

Yes. Unlike scrcpy-based webcam tools that require Android 12+, DroidVideo talks directly to Android's Camera2 API and runs on **Android 7.0 (Nougat)** and newer. It includes 540p/480p fallbacks, software encoder fallback for older chipsets, and an Eco mode to keep battery and heat low.

### Does it send microphone audio from the phone?

Yes. When you grant microphone permission on the phone, 48 kHz AAC-LC audio (Voice noise-reduction mode or raw Studio mode) is enabled by default and delivered directly to the **DroidVideo Camera + Audio** OBS source, with a live level meter on both phone and PC.

### Why does Windows show an "Unknown publisher" or SmartScreen warning?

The Windows executable is currently unsigned (code-signing certificates cost several hundred dollars a year for an indie open-source project), and the Android APK uses a development signing key. Never disable your antivirus to run an app you do not trust — you can verify the SHA-256 hashes in every release or build both binaries yourself from source using [docs/BUILD.md](docs/BUILD.md).

## How it works

```text
Android (Camera2 + MediaCodec H.264 High + 48 kHz AAC-LC)
  └─ USB (adb forward) or Wi-Fi (TLS 1.2 + cert pin / 6-digit HMAC PIN)
       └─ Windows app (Electron UI + WebCodecs preview)
            ├─ droidvideo-vcam-writer.exe (Media Foundation D3D11 / SW H.264 → NV12 shared memory)
            ├─ droidvideo-audio-bridge.exe (Media Foundation AAC → 48 kHz PCM shared memory)
            ├─ droidvideo-obs.dll (OBS Studio source: video + phone/PC audio)
            └─ droidvideo-camera.dll (64-bit DirectShow virtual camera)
```

Decoding runs in separate helper processes outside OBS so a disconnected phone or bad frame cannot freeze or crash OBS.

## Build from source & verification

See [docs/BUILD.md](docs/BUILD.md) for the complete Windows + Android build steps, and [docs/TESTING.md](docs/TESTING.md) for automated verification results and known limits.

## License

Original DroidVideo code is licensed under [MIT](LICENSE). Native Windows components include GPL-2.0-or-later and LGPL-2.1-or-later code (OBS shared-memory queue and libdshowcapture). Full notices and the matching source archive are bundled inside every Windows release (**Licenses & source** in the app footer); see [docs/THIRD-PARTY.md](docs/THIRD-PARTY.md) and [native/THIRD-PARTY.md](native/THIRD-PARTY.md).
