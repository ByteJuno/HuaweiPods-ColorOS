# Run once per state while playing the same track. No settings are changed.
# ./tools/check-media-route.ps1 -Serial <adb-serial> -Stage baseline
# Repeat with pc-locked, unlocked, removed, and worn as appropriate.
param(
    [string]$Serial,
    [ValidateSet('baseline', 'pc-locked', 'unlocked', 'removed', 'worn')]
    [string]$Stage = 'baseline'
)
$ErrorActionPreference = 'Stop'
$target = @()
if ($Serial) { $target = @('-s', $Serial) }

function Read-ServiceDump([string]$Service) {
    $lines = & adb @target shell dumpsys $Service
    if ($LASTEXITCODE -ne 0) { throw "Cannot read $Service. Check adb devices and -Serial." }
    return ($lines -join "`n")
}

# Only emit known categories. Raw dumps include device names and addresses.
$audio = Read-ServiceDump audio
$bluetooth = Read-ServiceDump bluetooth_manager
$music = [regex]::Match($audio, '(?ms)^- STREAM_MUSIC:.*?(?=^- |\z)').Value
$devices = [regex]::Match($music, '(?m)^\s*Devices: *([^\n]*)').Groups[1].Value
$outputs = [regex]::Matches($devices, '(?i)\b(speaker|bt_a2dp(?:_headphones|_speaker)?|bt_sco|ble_headset|wired_headset|wired_headphone|usb_headset)\b')
$a2dp = [regex]::Match($bluetooth, '(?ms)^Profile: A2dpService\b.*?(?=^Profile:|\z)').Value
$active = [regex]::Match($a2dp, '(?m)^ *mActiveDevice: *([^\n]+)').Groups[1].Value.Trim()
[pscustomobject]@{
    Stage = $Stage
    MediaOutput = if ($outputs.Count) { $outputs.Value -join ',' } else { 'unknown' }
    Muted = if ($music -match '(?m)^ +Muted: *(true|false)') { $Matches[1] } else { 'unknown' }
    A2dpActive = if (!$active) { 'unknown' } elseif ($active -eq 'null') { 'no' } else { 'yes' }
    AnyA2dpPlaying = if ($a2dp -match 'mIsPlaying: true') { 'yes' } elseif ($a2dp -match 'mIsPlaying: false') { 'no' } else { 'unknown' }
}
