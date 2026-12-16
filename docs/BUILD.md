# Building DroidVideo

Windows x64 is required. Install JDK 17 or 21, Android SDK platform 36, Node.js 22+ with npm, Python 3, Git, Visual Studio 2019/2022 C++ Build Tools with a Windows SDK, and OBS Studio 32.x x64. Set `JAVA_HOME` and `ANDROID_HOME`. FFmpeg/ffprobe are needed only for the media verification tool.

## Native headers

Vendored camera sources are already included. Fetch the pinned OBS headers:

```powershell
git clone --depth 1 --branch 32.1.0 --filter=blob:none --sparse https://github.com/obsproject/obs-studio.git .build-deps/obs-studio
git -C .build-deps/obs-studio sparse-checkout set libobs deps/w32-pthreads
```

Expected commit: `5533a277e4400203b50114c993f89878d50a27b9`. `build-native.ps1` creates an import library from the installed OBS DLL. Pass `-ObsRoot` for a non-default OBS folder; set `OBS_ROOT` for `verify-obs.py`.

## Build the two downloads

```powershell
.\tools\build.ps1
```

The script builds and lints Android (`minSdk 24` / Android 7.0+), runs desktop tests, builds and checks native x64/x86 components (with PE `VERSIONINFO` and `/GUARD:CF`), creates a clean tracked-files source archive, prepares bundled ADB/components/notices, then packages and verifies Windows (`dist/DroidVideo-0.6.0-Android.apk`, `dist/windows/DroidVideo-0.6.0-Windows-x64.zip`, and `dist/windows/DroidVideo-0.6.0-Windows.exe`). For Linux, run `npm --prefix desktop run dist:linux`.

The bundle pipeline uses a pinned official ADB archive with SHA-256 verification. Only ADB, its two USB libraries and notices are included. The EXE also contains the OBS plug-in, DirectShow camera, video/audio helpers, installer script and corresponding source archive. Internet is needed at build time.

For a fresh Android output directory (useful on OneDrive-synced folders), pass `-PoutputRoot=C:/Temp/droidvideo-android` to Gradle, then copy its APK to `android/app/build/outputs/apk/debug/app-debug.apk` before packaging Windows.

## Signing

The default release is unsigned. Never add signing credentials to the repository.

When a valid code-signing certificate is available, use electron-builder's `CSC_LINK` and `CSC_KEY_PASSWORD` environment variables and set `DROIDVIDEO_SIGN=1`. Sign native binaries and the installer script with the same trusted identity before preparing the bundle.

The Android APK uses the existing development key for update compatibility. Use a persistent private release key for production distribution and retain it securely for future updates.

## Development and verification

```powershell
npm.cmd --prefix desktop start
npm.cmd --prefix desktop test
python -X utf8 tools/verify-native.py
python -X utf8 tools/verify-audio.py
python -X utf8 tools/verify-obs.py
node tools/verify-media.cjs
python -X utf8 tools/verify-h264.py <fixture-directory>
python -X utf8 tools/verify-obs.py <fixture-directory>
```

Native checks do not install/register a camera or change OBS settings. Do not run shared-memory tests while a production DroidVideo output is running.
