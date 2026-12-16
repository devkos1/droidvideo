# Ellenőrzési állapot – 0.6.0

A részletes angol tesztjelentés a [TESTING.md](TESTING.md) fájlban olvasható.

## Lefuttatott ellenőrzések

- **38 asztali egységteszt** (`npm --prefix desktop test`): minden teszt sikeres (tiszta `-File` telepítés `-EncodedCommand` nélkül, kamera DLL frissítés, Camo `/api/video-adjust` és DVPC bináris csomag, Linux `v4l2loopback` + valós `ffmpeg` filtergraph futtatás, Pro mód, iPhone HTTPS/WSS, OBS 33+, QR/PIN).
- **Natív DirectShow, Camo NV12 képfeldolgozó és PE ellenőrzés** (`verify-native.py`): 4K30 és 1080p60 minden formátumban (`NV12`, `YUY2`, `I420`, `RGB32`), `SetFormat`/`QueryAccept`, 16 forgatási teszt, élő Camo képfeldolgozás (B&W, fényerő, függőleges tükrözés, 2× digitális zoom+pan, meleg színhőmérséklet) és `/GUARD:CF` + `VERSIONINFO` mind az 5 x64/x86 binárison.
- **Natív H.264 D3D11/szoftver, 48 kHz AAC és elkülönített OBS libobs** (`verify-h264.py`, `verify-audio.py`, `verify-obs.py`): mind sikeres.
- **Android fordítás és lint (`minSdk 24`, Android 7.0+):** `assembleDebug` és `lintDebug` hiba nélkül lefutott (`versionCode 12`, `versionName 0.6.0`).
