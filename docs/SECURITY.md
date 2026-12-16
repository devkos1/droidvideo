# Security, Privacy & Antivirus Transparency

DroidVideo is 100% open source and runs strictly locally on your PC and phone — no accounts, no telemetry, no ads, and no cloud relay.

## Why some antivirus tools (such as Bitdefender) can flag unsigned releases

Independent open-source Windows apps that are not signed with a paid EV/OV code-signing certificate frequently trigger generic heuristic detections (`Gen:Variant.*`, `BehavesLike.*`, or `Atc4.Detection`) in antivirus suites like Bitdefender and Windows SmartScreen.

In `v0.6.0`, we eliminated every common false-positive trigger we control:

1. **Plain `.zip` Windows archive (`DroidVideo-0.6.0-Windows-x64.zip`):** Recommended download. Unlike a single-file portable self-extracting `.exe` (which unpacks ~120 Electron files into `%TEMP%` on every launch — a classic dropper heuristic for Bitdefender), the `.zip` runs directly from the folder you extract it to, launches faster, and never unpacks executables to `%TEMP%`.
2. **Zero encoded or hidden PowerShell commands:** Windows virtual camera and OBS setup invokes plain, human-readable static `.ps1` scripts (`Elevate-Setup.ps1` and `Install-Components.ps1`) via standard `-File` arguments — no Base64 `-EncodedCommand`, no `-WindowStyle Hidden`, and no system execution-policy modifications.
3. **PE `VERSIONINFO` metadata & Control Flow Guard (`/GUARD:CF`):** Every native DLL and EXE (`droidvideo-camera.dll`, `droidvideo-camera-x86.dll`, `droidvideo-obs.dll`, `droidvideo-vcam-writer.exe`, `droidvideo-audio-bridge.exe`) embeds full version metadata and compiles with `/guard:cf`, `/DYNAMICBASE`, `/NXCOMPAT`, and `/HIGHENTROPYVA`.
4. **Reproducible source & checksums:** Every Windows release includes `SHA256SUMS` and the matching tracked source archive (`Licenses & source` in the app footer). You can also build everything yourself from source (see [BUILD.md](BUILD.md)).

## How to verify your download

```powershell
Get-FileHash .\DroidVideo-0.6.0-Windows-x64.zip -Algorithm SHA256
```

Compare the hash against `SHA256SUMS-0.6.0.txt` on the GitHub Release page. If your antivirus still raises a heuristic alert on a newly released build, you can submit the file as a **False Positive** via [Bitdefender's Sample Submission portal](https://www.bitdefender.com/consumer/support/answer/29337/) or scan it on [VirusTotal](https://www.virustotal.com/).
