# Launches Install-Components.ps1 with standard Windows UAC elevation (-File, no encoded commands).
param(
    [ValidateSet('OBS','Camera','Microphone')][string]$Component = 'OBS',
    [string]$ObsRoot = "$env:ProgramFiles\obs-studio",
    [string]$ErrorFile = ''
)
$ErrorActionPreference = 'Stop'
$script = Join-Path $PSScriptRoot 'Install-Components.ps1'
if (!(Test-Path -LiteralPath $script)) { throw 'Install-Components.ps1 was not found.' }

# Windows PowerShell 5.1 Start-Process does not quote spaces inside ArgumentList arrays;
# quote each path explicitly so "C:\Program Files\obs-studio" and spaced user paths stay intact.
function Quote-Arg([string]$value) {
    $trimmed = $value.TrimEnd('\') -replace '"', '\"'
    return '"' + $trimmed + '"'
}

$parts = @(
    '-NoProfile',
    '-NonInteractive',
    '-ExecutionPolicy', 'RemoteSigned',
    '-File', (Quote-Arg $script),
    '-Component', (Quote-Arg $Component),
    '-ObsRoot', (Quote-Arg $ObsRoot)
)
if ($ErrorFile) { $parts += @('-ErrorFile', (Quote-Arg $ErrorFile)) }

try {
    $proc = Start-Process -FilePath "$PSHOME\powershell.exe" -ArgumentList ($parts -join ' ') -Verb RunAs -Wait -PassThru
    exit $proc.ExitCode
} catch {
    [Console]::Error.WriteLine('Windows setup permission was cancelled or could not be requested.')
    exit 1
}
