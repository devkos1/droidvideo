# Called by the Windows app after an explicit setup click and Windows elevation.
param([ValidateSet('OBS','Camera','Microphone')][string]$Component='OBS',[switch]$Uninstall,[string]$ObsRoot="$env:ProgramFiles\obs-studio")
$ErrorActionPreference='Stop'
$admin=([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if(!$admin){throw 'Accept the Windows permission prompt to install this component.'}
if(![Environment]::Is64BitProcess){throw 'Use 64-bit PowerShell.'}
if($Component -eq 'Microphone'){
    throw 'The external microphone driver has been removed. The native DroidVideo driver is not available yet.'
}elseif($Component -eq 'OBS'){
    if(Get-Process obs64 -ErrorAction SilentlyContinue){throw 'Close OBS Studio first.'}
    $ObsRoot=[IO.Path]::GetFullPath($ObsRoot)
    $obsExe=Join-Path $ObsRoot 'bin\64bit\obs64.exe'
    if(!(Test-Path -LiteralPath $obsExe)){throw 'OBS Studio was not found. Use -ObsRoot with the installed OBS folder.'}
    $obsMajor=33
    try {
        $ver=(Get-Item -LiteralPath $obsExe).VersionInfo.FileMajorPart
        if($ver -gt 0){$obsMajor=$ver}
    } catch {}
    $pluginDir=Join-Path $env:ProgramData 'obs-studio\plugins\droidvideo-obs'
    $modernDll=Join-Path $pluginDir 'droidvideo-obs.dll'
    $legacyProgramDataDll=Join-Path $pluginDir 'bin\64bit\droidvideo-obs.dll'
    $legacyProgramFilesDll=Join-Path $ObsRoot 'obs-plugins\64bit\droidvideo-obs.dll'
    $legacyProgramFilesData=Join-Path $ObsRoot 'data\obs-plugins\droidvideo-obs'
    $data=Join-Path $pluginDir 'data'
    $targetDll=if($obsMajor -ge 33){$modernDll}else{$legacyProgramDataDll}

    # Always remove legacy Program Files plugin copies so OBS 33+ never flags a legacy plugin location.
    if(Test-Path -LiteralPath $legacyProgramFilesDll){Remove-Item -LiteralPath $legacyProgramFilesDll -Force}
    foreach($file in @('en-US.ini','hu-HU.ini')){
        $oldLocale=Join-Path $legacyProgramFilesData "locale\$file"
        if(Test-Path -LiteralPath $oldLocale){Remove-Item -LiteralPath $oldLocale -Force}
    }

    if($Uninstall){
        foreach($p in @($modernDll,$legacyProgramDataDll)){if(Test-Path -LiteralPath $p){Remove-Item -LiteralPath $p -Force}}
        foreach($file in @('en-US.ini','hu-HU.ini')){
            $target=Join-Path $data "locale\$file"
            if(Test-Path -LiteralPath $target){Remove-Item -LiteralPath $target -Force}
        }
    }else{
        # Remove the mismatched ProgramData layout (e.g. bin\64bit on OBS 33+) before installing.
        $otherDll=if($obsMajor -ge 33){$legacyProgramDataDll}else{$modernDll}
        if(Test-Path -LiteralPath $otherDll){Remove-Item -LiteralPath $otherDll -Force}
        if($obsMajor -ge 33){
            # Remove only empty non-reparse legacy directories; never recurse inside ProgramData.
            foreach($dir in @((Join-Path $pluginDir 'bin\64bit'),(Join-Path $pluginDir 'bin'))){
                if(Test-Path -LiteralPath $dir){
                    try {
                        $info=Get-Item -LiteralPath $dir -Force
                        if(-not ($info.Attributes -band [IO.FileAttributes]::ReparsePoint)){[IO.Directory]::Delete($dir,$false)}
                    } catch {}
                }
            }
        }
        New-Item -ItemType Directory -Force (Split-Path $targetDll -Parent),"$data\locale" | Out-Null
        Copy-Item -LiteralPath "$PSScriptRoot\droidvideo-obs.dll" -Destination $targetDll -Force
        Copy-Item -Path "$PSScriptRoot\data\locale\*.ini" -Destination "$data\locale" -Force
    }
}else{
    $destination=Join-Path $env:ProgramFiles 'DroidVideo\Camera'
    $registered=(Get-ItemProperty -LiteralPath 'Registry::HKEY_CLASSES_ROOT\CLSID\{7B9F2D13-E481-4EA5-A853-4D706FE1A299}\InprocServer32' -ErrorAction SilentlyContinue).'(default)'
    $dll=Join-Path $destination 'droidvideo-camera.dll'
    if($registered){
        $resolved=[IO.Path]::GetFullPath($registered)
        if($resolved.StartsWith($destination+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase) -and [IO.Path]::GetFileName($resolved) -eq 'droidvideo-camera.dll'){$dll=$resolved}
    }
    if($Uninstall){
        if(Test-Path -LiteralPath $dll){& "$env:SystemRoot\System32\regsvr32.exe" /s /u $dll;if($LASTEXITCODE){throw 'Unregistration failed.'};try{Remove-Item -LiteralPath $dll}catch{throw 'Close OBS and other camera apps, then try removing the camera again.'}}
    }else{
        # Versioned paths never overwrite a DLL already loaded by OBS or a call.
        $hash=(Get-FileHash -LiteralPath "$PSScriptRoot\droidvideo-camera.dll" -Algorithm SHA256).Hash.ToLowerInvariant()
        $versionDirectory=Join-Path $destination $hash
        New-Item -ItemType Directory -Force $versionDirectory | Out-Null
        $dll=Join-Path $versionDirectory 'droidvideo-camera.dll'
        if(!(Test-Path -LiteralPath $dll) -or (Get-FileHash -LiteralPath $dll -Algorithm SHA256).Hash.ToLowerInvariant() -ne $hash){
            try{Copy-Item -LiteralPath "$PSScriptRoot\droidvideo-camera.dll" -Destination $dll -Force}catch{throw 'Close OBS and other camera apps, then enable the camera again.'}
        }
        & "$env:SystemRoot\System32\regsvr32.exe" /s $dll
        if($LASTEXITCODE){throw 'Camera registration failed.'}
    }
}
Write-Host 'Done. Restart camera applications.'
