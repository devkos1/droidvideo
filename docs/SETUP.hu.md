# DroidVideo – használati útmutató

Használj bármilyen Android 7.0+ telefont Windows webkameraként és mikrofonként — USB-n vagy Wi-Fi-n, akár 4K30 vagy 1080p60 minőségben. Ingyenes, nyílt forráskódú DroidCam-, Iriun-, iVCam- és Camo-alternatíva, vízjel és reklámok nélkül.

## Letöltés és indítás

A [legújabb kiadásnál](https://github.com/devkos1/droidvideo/releases/latest) két fájl van:

1. **Windows:** Csomagold ki a **DroidVideo-0.6.0-Windows-x64.zip** fájlt (ajánlott, azonnali indulás, AV-barát) és indítsd a `DroidVideo.exe`-t (vagy az egyfájlos **DroidVideo-0.6.0-Windows.exe**-t). **Linux:** futtasd az AppImage-et vagy telepítsd a `.deb` csomagot (`ffmpeg`, `adb`, `v4l2loopback-dkms` ajánlott).
2. **Androidnál:** tedd fel a **DroidVideo-0.6.0-Android.apk** appot a telefonodra (QR-kóddal vagy USB-n 1 kattintással). **iPhone / iPad esetén:** válts az 1. lépésnél az *iPhone / iPad (app nélkül)* fülre, olvasd be a QR-kódot Safariban (iOS 16.4+), és már indul is a kamera telepítés nélkül!
   - olvasd be a Windows programban megjelenő **QR-kódot** a telefon kamerájával, **vagy**
   - dugd be a telefont USB-adatkábellel, és kattints fent a **Telefonos app telepítése (1 kattintás)** gombra.
3. Nyisd meg a DroidVideót a telefonon: az **interaktív beállító** automatikusan ellenőrzi a kamera/mikrofon engedélyeket, az USB-hibakeresést (vagy a Wi-Fi-t), és gombnyomásra pontosan a megfelelő Android-beállításba ugrik.
4. A Windows programban a telefon magától megjelenik felül:
   - **USB-vel:** kattints a **Csatlakozás és indítás** gombra.
   - **Wi-Fi-vel:** kapcsold be a telefonon a Wi-Fi kamerát, majd a Windows appban írd be a telefonon látható **6 jegyű kódot** és kattints a Csatlakozásra.

## Használat OBS Studióban (kép + telefonos hang)

1. Zárd be teljesen az OBS Studiót.
2. A DroidVideóban kattints az **OBS Studio** melletti **Telepítés** gombra, és fogadd el a Windows engedélykérését.
3. Nyisd meg újra az OBS-t: **Források → + → DroidVideo Camera + Audio**.

A telefon mikrofonja (48 kHz AAC-LC, zajszűrős Beszéd vagy nyers Stúdió mód) alapértelmezetten bekapcsol, amint a telefonon megadtad a mikrofonengedélyt. Az OBS-forrás tulajdonságainál telefonos vagy PC-s mikrofont is választhatsz. **4K-hoz ezt az OBS-forrást használd**, és hagyd kikapcsolva a Windows virtuális kamerát.

## Használat Discordban, Zoomban, Teamsben vagy böngészőben

1. Indítsd el a videót a DroidVideóban.
2. Kapcsold be a **Windows virtuális kamera** kapcsolót (első alkalommal fel is telepíti a kamerát).
3. Indítsd újra a videóhívó appot vagy böngészőt, és válaszd a **DroidVideo Camera** eszközt.

> A **DroidVideo Camera** 64 bites DirectShow-alkalmazásokban működik (Discord, Zoom, OBS, Chrome, Edge, Firefox). A külön Windows virtuális mikrofon meghajtó fejlesztés alatt áll; az OBS-en belüli telefonos hanghoz nincs rá szükség.

## Tippek régi telefonokhoz és hosszú adásokhoz

- **Régi vagy melegedő telefon?** Válaszd a **Takarékos** bitrátát, és kapcsold ki a **Telefonos előnézet (ki = hűvösebb)** kapcsolót. A telefonon a **Sötét** gomb elsötétíti a képernyőt, miközben az adás a háttérben tovább fut.
- **Kisebb PC-terhelés:** kattints a **Háttérbe** (tálca) vagy az **Előnézet szünet** gombra — az asztali dekódolás leáll, az OBS és a virtuális kamera viszont teljes minőségben megy tovább.
- **Kamerafunkciók:** **Kép és képkivágás** (fényerő, kontraszt, gamma, telítettség, színhőmérséklet, árnyalat, élesség, digitális zoom + Pan X/Y, függőleges tükrözés, 1 kattintásos színpresetek, menthető profilok — élőben az OBS-ben és virtuális kamerában is!), lenyitható **Pro mód** (manuális fókusz élő zöld focus peaking pontokkal csak az előnézeten, manuális ISO és zársebesség, AE/AWB-zár), objektívváltás, zoom, OIS/EIS, vaku, élő hangszintmérő, akku-% és hőmérséklet kijelzés.

## Megjegyzések

Android 7.0+ és 64 bites Windows 10/11 szükséges. A Windows EXE jelenleg nincs digitálisan aláírva, ezért a Windows SmartScreen figyelmeztetést mutathat — ellenőrizheted a kiadás SHA-256 összegét, vagy saját magad is lefordíthatod a forrásból ([BUILD.md](BUILD.md)). [Ellenőrzési állapot](TESTING.hu.md).
