# Ellenőrzési állapot – 0.5.1

A részletes angol tesztjelentés a [TESTING.md](TESTING.md) fájlban olvasható.

## Lefuttatott ellenőrzések

- **34 asztali egységteszt** (`npm --prefix desktop test`): minden teszt sikeres (Pro mód manuális fókusz/ISO/zársebesség/rögzítés, ADB, szerver, QR-kód + Reed-Solomon, 6 jegyű Wi-Fi PIN, iPhone HTTPS/WSS + ECDSA X.509 tanúsítvány, Windows zároláskori leállítás, OBS 33+ plugin-útvonal, virtuális kamera, MPEG-TS, hang- és kamerakezelés).
- **Natív videó + H.264 D3D11/szoftver dekódolás** (`verify-native.py`, `verify-h264.py`): 1080p60 és 4K30 hardveres és szoftveres dekódolás, DirectShow kamera és minden forgatási teszt sikeres.
- **Natív hang és elkülönített OBS libobs teszt** (`verify-audio.py`, `verify-obs.py`): monó/sztereó 48 kHz AAC dekódolás, két egyidejű aktív OBS-forrás 1080p és 4K képpel + telefonos PCM hanggal, tiszta leállítással.
- **Android fordítás és lint (`minSdk 24`, Android 7.0+):** `assembleDebug` és `lintDebug` hiba nélkül lefutott (`versionCode 11`, `versionName 0.5.1`).

Valódi régi Android 7–11 készülékeken végzett tartós 4K/1080p teszt és tiszta Windows gépen futtatott rendszergazdai telepítés továbbra is felhasználói próbát igényel.
