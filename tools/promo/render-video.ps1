param([string]$Recording = 'promo1\rec-overview', [string]$Track = '', [string]$Out = '', [string]$Id = 'atrium-orbit',
      [int]$Seconds = 80, [int]$Frames = 193, [int]$Width = 1280, [int]$Height = 800, [int]$Fps = 24, [string]$Job = '', [string]$Jar = '')
# Promo clip: renders a camera track over a cinema recording (<data>\scenes\<Recording>) with the Adaptive warm start
# (raw frames and .aov dumps, resumable), then OIDN plus the OptiX temporal 2x upscaling denoiser, then H.264.
# Outputs in <Out> (default <data>\promo\video): spectralgi\renders\<Id>\ frames, frames-2x\, <Id>-<2W>x<2H>.mp4.
# pngs2mp4.exe is built from tools\promo\pngs2mp4.cpp (see its header) and expected next to this script or in <Out>.
$ErrorActionPreference = 'Continue'
. (Join-Path $PSScriptRoot '..\Env.ps1')
if (-not $Jar) { $Jar = $SgiJar }
if (-not $Job) { $Job = Join-Path $PSScriptRoot 'jobs\video-nowd.job' }
if (-not $Track) { $Track = Join-Path $PSScriptRoot 'track-atrium-orbit.txt' }
if (-not $SgiData) { throw 'Set data in local.properties.' }
if (-not $Out) { $Out = Join-Path $SgiData 'promo\video' }
$rec = Join-Path $SgiData "scenes\$Recording"
New-Item -ItemType Directory -Force $Out | Out-Null
Set-Location $Out
$Log = Join-Path $Out 'render-video.log'
function Write-Log([string]$s) { $s | Out-File -Append -Encoding utf8 $Log }
Copy-Item -LiteralPath $Track (Join-Path $rec 'track.txt') -Force
Write-Log "=== video render start $(Get-Date -Format HH:mm:ss) ($Seconds s per frame, $Frames frames)"
$frames = "spectralgi\renders\$Id"
for ($attempt = 1; $attempt -le 3; ++$attempt) {
    & $SgiJava --enable-native-access=ALL-UNNAMED '-Dspectralgi.cinemaAov=true' '-Dspectralgi.cinemaResume=true' -cp "$Jar;$PSScriptRoot" `
        "$PSScriptRoot\PromoVideo.java" $Job $rec $Id $Seconds $Width $Height $Fps 2>&1 |
        Select-String -Pattern 'PROMO VIDEO|Exception|Error|adaptive decision' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 200) { $l.Substring(0, 200) } else { $l } } |
        Out-File -Append -Encoding utf8 $Log
    $done = @(Get-ChildItem "$frames\frame-*.png" -ErrorAction SilentlyContinue).Count
    Write-Log "=== attempt $attempt ended $(Get-Date -Format HH:mm:ss): $done frames"
    if ($done -ge $Frames) { break }
}
Write-Log "=== upscale $(Get-Date -Format HH:mm:ss)"
& $SgiJava --enable-native-access=ALL-UNNAMED -cp "$Jar;$PSScriptRoot" "$PSScriptRoot\CinemaUpscale.java" $frames frames-2x 1 2>&1 |
    Select-String -Pattern 'CinemaUpscale|Exception|Error' | ForEach-Object { $_.Line } | Out-File -Append -Encoding utf8 $Log
$n = @(Get-ChildItem 'frames-2x\frame-*.png' -ErrorAction SilentlyContinue).Count
$encoder = @((Join-Path $PSScriptRoot 'pngs2mp4.exe'), (Join-Path $Out 'pngs2mp4.exe')) | Where-Object { Test-Path $_ } | Select-Object -First 1
if ($encoder) {
    Write-Log "=== encode $(Get-Date -Format HH:mm:ss): $n frames"
    & $encoder 'frames-2x\frame-%05d.png' 0 $n $Fps 40 "$Id-$(2 * $Width)x$(2 * $Height).mp4" 2>&1 | Select-Object -Last 2 | ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
} else { Write-Log 'pngs2mp4.exe not found: frames-2x holds the frames' }
Write-Log "=== video done $(Get-Date -Format HH:mm:ss)"
