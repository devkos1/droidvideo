param([string]$ObsRoot = 'C:\Program Files\obs-studio')
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$pkg = Get-Content (Join-Path $root 'desktop\package.json') -Raw | ConvertFrom-Json
$verParts = ($pkg.version -split '\.')
$verMaj = if ($verParts.Length -ge 1) { [int]$verParts[0] } else { 0 }
$verMin = if ($verParts.Length -ge 2) { [int]$verParts[1] } else { 6 }
$verPat = if ($verParts.Length -ge 3) { [int]$verParts[2] } else { 0 }
$verStr = "$verMaj.$verMin.$verPat.0"

$vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
$vs = if (Test-Path $vswhere) { & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath } else { '' }
if (!$vs -and (Test-Path "${env:ProgramFiles(x86)}\Microsoft Visual Studio\2019\BuildTools\VC\Auxiliary\Build\vcvars64.bat")) { $vs = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\2019\BuildTools" }
if (!$vs) { throw 'Install Visual Studio Build Tools with Desktop development with C++.' }
$obs = Join-Path $root '.build-deps\obs-studio'
if (!(Test-Path "$obs\libobs\obs-module.h")) { throw 'Fetch OBS Studio tag 32.1.0 into .build-deps/obs-studio first. See docs/BUILD.md.' }
$out = Join-Path $root 'native\build'
$outX86 = Join-Path $out 'x86-obj'
New-Item -ItemType Directory -Force $out, $outX86 | Out-Null
@'
#pragma once
#define OBS_INSTALL_PREFIX ""
#define OBS_DATA_PATH "data"
#define OBS_PLUGIN_DESTINATION "obs-plugins/64bit"
#define OBS_RELEASE_CANDIDATE 0
#define OBS_BETA 0
'@ | Set-Content "$out\obsconfig.h"
$commands = @('@echo off', "call `"$vs\VC\Auxiliary\Build\vcvars64.bat`" >nul", "cd /d `"$out`"", "dumpbin /exports `"$ObsRoot\bin\64bit\obs.dll`" > obs-exports.txt")
$commands | Set-Content "$out\exports.cmd"
& cmd /c "$out\exports.cmd"
if ($LASTEXITCODE) { throw 'Cannot read installed OBS exports.' }
$symbols = Get-Content "$out\obs-exports.txt" | ForEach-Object { if ($_ -match '^\s+\d+\s+[0-9A-F]+\s+[0-9A-F]+\s+(\w+)(?:\s+=.*)?\s*$') { $Matches[1] } }
@('LIBRARY obs.dll','EXPORTS') + $symbols | Set-Content "$out\obs.def"

$vendor = Join-Path $root 'native\vendor'
$rcFile = Join-Path $root 'native\version.rc'
$inc = "/I`"$vendor`" /I`"$vendor\virtualcam`" /I`"$vendor\libdshowcapture`" /I`"$vendor\libdshowcapture\source`""
$common = '/nologo /O2 /MT /guard:cf /DWIN32 /D_WINDOWS /DUNICODE /D_UNICODE /DNOMINMAX /D_CRT_SECURE_NO_WARNINGS /utf-8'
$linkHard = '/DYNAMICBASE /NXCOMPAT /HIGHENTROPYVA /GUARD:CF'
$linkHard32 = '/DYNAMICBASE /NXCOMPAT /GUARD:CF'
$rcVer = @"
#define DV_VER_MAJOR $verMaj
#define DV_VER_MINOR $verMin
#define DV_VER_PATCH $verPat
#define DV_VER_STR "$verStr"
"@
$rcDefs = @(
    @{ Name='droidvideo-obs'; Type='VFT_DLL'; Desc='DroidVideo OBS Studio Camera and Audio Plug-in'; File='droidvideo-obs.dll'; Dir=$out },
    @{ Name='droidvideo-camera'; Type='VFT_DLL'; Desc='DroidVideo Virtual Camera DirectShow Filter (x64)'; File='droidvideo-camera.dll'; Dir=$out },
    @{ Name='droidvideo-vcam-writer'; Type='VFT_APP'; Desc='DroidVideo H.264 Hardware Decoder and Camera Writer'; File='droidvideo-vcam-writer.exe'; Dir=$out },
    @{ Name='droidvideo-audio-bridge'; Type='VFT_APP'; Desc='DroidVideo 48 kHz AAC Audio Bridge'; File='droidvideo-audio-bridge.exe'; Dir=$out },
    @{ Name='droidvideo-camera-x86'; Type='VFT_DLL'; Desc='DroidVideo Virtual Camera DirectShow Filter (x86)'; File='droidvideo-camera-x86.dll'; Dir=$outX86 }
)
foreach ($r in $rcDefs) {
    "$rcVer`r`n#define DV_TYPE $($r.Type)`r`n#define DV_DESC `"$($r.Desc)`"`r`n#define DV_FILE `"$($r.File)`"`r`n#include `"$($rcFile.Replace('\','/'))`"" | Set-Content -Encoding ascii (Join-Path $r.Dir "$($r.Name).rc")
}

$commands = @(
    '@echo off',
    "call `"$vs\VC\Auxiliary\Build\vcvars64.bat`" >nul",
    "cd /d `"$out`"",
    'lib /nologo /def:obs.def /machine:x64 /out:obs.lib',
    'if errorlevel 1 exit /b 1',
    'rc /nologo /fo droidvideo-obs.res droidvideo-obs.rc',
    'if errorlevel 1 exit /b 1',
    'rc /nologo /fo droidvideo-camera.res droidvideo-camera.rc',
    'if errorlevel 1 exit /b 1',
    'rc /nologo /fo droidvideo-vcam-writer.res droidvideo-vcam-writer.rc',
    'if errorlevel 1 exit /b 1',
    'rc /nologo /fo droidvideo-audio-bridge.res droidvideo-audio-bridge.rc',
    'if errorlevel 1 exit /b 1'
)
foreach ($file in @('shared-memory-queue','tiny-nv12-scale','sleepto')) {
    $commands += "cl $common $inc /c `"$vendor\virtualcam\$file.c`" /Fo$file.obj"
    $commands += 'if errorlevel 1 exit /b 1'
}
$commands += "cl $common /EHsc /std:c++17 /LD $inc /I`"$obs\libobs`" /I`"$obs\deps\w32-pthreads`" /I`"$out`" `"$root\native\droidvideo-obs.cpp`" shared-memory-queue.obj tiny-nv12-scale.obj droidvideo-obs.res /link $linkHard obs.lib ws2_32.lib /OUT:droidvideo-obs.dll"
$commands += 'if errorlevel 1 exit /b 1'
$sources = @('virtualcam-filter','virtualcam-module','placeholder') | ForEach-Object { "`"$vendor\virtualcam\$_.cpp`"" }
$sources += @('output-filter','dshow-base','dshow-enum','dshow-formats','dshow-media-type','log') | ForEach-Object { "`"$vendor\libdshowcapture\source\$_.cpp`"" }
$commands += "cl $common /EHsc /std:c++17 /LD /DVIRTUALCAM_AVAILABLE $inc $($sources -join ' ') shared-memory-queue.obj tiny-nv12-scale.obj sleepto.obj droidvideo-camera.res /link $linkHard /DEF:`"$root\native\virtualcam.def`" /OUT:droidvideo-camera.dll strmiids.lib ole32.lib oleaut32.lib uuid.lib winmm.lib shell32.lib advapi32.lib setupapi.lib cfgmgr32.lib"
$commands += 'if errorlevel 1 exit /b 1'
$commands += "cl $common /EHsc /std:c++17 $inc `"$root\native\vcam-writer.cpp`" `"$root\native\h264-input.cpp`" shared-memory-queue.obj tiny-nv12-scale.obj droidvideo-vcam-writer.res /link $linkHard /OUT:droidvideo-vcam-writer.exe d3d11.lib mfplat.lib mfuuid.lib wmcodecdspuuid.lib ole32.lib oleaut32.lib shell32.lib"
$commands += 'if errorlevel 1 exit /b 1'
$commands += "cl $common /EHsc /std:c++17 $inc `"$root\tools\verify-native.cpp`" shared-memory-queue.obj tiny-nv12-scale.obj /link $linkHard /OUT:verify-native.exe strmiids.lib ole32.lib uuid.lib"
$commands += 'if errorlevel 1 exit /b 1'
$commands += "cl $common /EHsc /std:c++17 `"$root\native\audio-bridge.cpp`" droidvideo-audio-bridge.res /link $linkHard /OUT:droidvideo-audio-bridge.exe mfplat.lib mfuuid.lib wmcodecdspuuid.lib ole32.lib oleaut32.lib uuid.lib propsys.lib"
$commands += 'if errorlevel 1 exit /b 1'
$commands | Set-Content "$out\compile.cmd"
& cmd /c "$out\compile.cmd"
if ($LASTEXITCODE) { throw 'Native x64 build failed.' }

# Build 32-bit (x86) DirectShow virtual camera DLL so 32-bit stop-motion/capture apps also get up to 4K.
$vcvars32 = Join-Path $vs 'VC\Auxiliary\Build\vcvarsamd64_x86.bat'
if (Test-Path -LiteralPath $vcvars32) {
    $cmd32 = @(
        '@echo off',
        "call `"$vcvars32`" >nul",
        "cd /d `"$outX86`"",
        'rc /nologo /fo droidvideo-camera-x86.res droidvideo-camera-x86.rc',
        'if errorlevel 1 exit /b 1'
    )
    foreach ($file in @('shared-memory-queue','tiny-nv12-scale','sleepto')) {
        $cmd32 += "cl $common $inc /c `"$vendor\virtualcam\$file.c`" /Fo$file.obj"
        $cmd32 += 'if errorlevel 1 exit /b 1'
    }
    $cmd32 += "cl $common /EHsc /std:c++17 /LD /DVIRTUALCAM_AVAILABLE $inc $($sources -join ' ') shared-memory-queue.obj tiny-nv12-scale.obj sleepto.obj droidvideo-camera-x86.res /link $linkHard32 /DEF:`"$root\native\virtualcam.def`" /OUT:`"$out\droidvideo-camera-x86.dll`" strmiids.lib ole32.lib oleaut32.lib uuid.lib winmm.lib shell32.lib advapi32.lib setupapi.lib cfgmgr32.lib"
    $cmd32 += 'if errorlevel 1 exit /b 1'
    $cmd32 | Set-Content "$out\compile-x86.cmd"
    & cmd /c "$out\compile-x86.cmd"
    if ($LASTEXITCODE) { throw 'Native x86 camera build failed.' }
}
Write-Host "Native components built in $out"
