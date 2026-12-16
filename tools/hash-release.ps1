$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot -Parent
$files=@('DroidVideo-0.6.0-Android.apk','windows/DroidVideo-0.6.0-Windows-x64.zip','windows/DroidVideo-0.6.0-Windows.exe')
$lines=foreach($file in $files){if(Test-Path -LiteralPath (Join-Path "$root\dist" $file)){$hash=(Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path "$root\dist" $file)).Hash.ToLowerInvariant(); "$hash  $file"}}
$lines | Set-Content -Encoding ascii "$root\dist\SHA256SUMS-0.6.0.txt"
$lines
