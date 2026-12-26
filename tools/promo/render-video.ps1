param([string]$Recording = 'promo1\rec-overview', [string]$Track = '', [string]$Out = '', [string]$Id = 'atrium-orbit',
      [int]$Seconds = 80, [int]$Frames = 193, [int]$Width = 1280, [int]$Height = 800, [int]$Fps = 24, [string]$Job = '', [string]$Jar = '')
# Promo clip: renders a camera track over a cinema recording (<data>\scenes\<Recording>) with the Adaptive warm start
# (indexed .aov dumps, resumable), then OIDN plus the OptiX temporal 2x upscaling denoiser, then H.264.
# Outputs in <Out> (default <data>\promo\video): spectralgi\renders\<Id>\ frames, frames-2x\, <Id>-<2W>x<2H>.mp4.
# pngs2mp4.exe is built from tools\promo\pngs2mp4.cpp (see its header) and found beside this script, in the tools directory or in <Out>.
$ErrorActionPreference = 'Continue'
. (Join-Path $PSScriptRoot '..\Env.ps1')
if (-not $Jar) { $Jar = $SgiJar }
if (-not $Job) { $Job = Join-Path $PSScriptRoot 'jobs\video-nowd.job' }
if (-not $Track) { $Track = Join-Path $PSScriptRoot 'track-atrium-orbit.txt' }
if (-not $SgiData) { throw 'Set data in local.properties.' }
if (-not $Out) { $Out = Join-Path $SgiData 'promo\video' }
$rec = Join-Path $SgiData "scenes\$Recording"
$Track = (Resolve-Path -LiteralPath $Track -ErrorAction Stop).Path
$Job = (Resolve-Path -LiteralPath $Job -ErrorAction Stop).Path
$Jar = (Resolve-Path -LiteralPath $Jar -ErrorAction Stop).Path
if ($Frames -lt 1) { throw 'A clip needs at least one frame.' }
New-Item -ItemType Directory -Force $Out | Out-Null
Set-Location $Out
$Log = Join-Path $Out 'render-video.log'
function Write-Log([string]$s) { $s | Out-File -Append -Encoding utf8 $Log }
Write-Log "=== video render start $(Get-Date -Format HH:mm:ss) ($Seconds s per frame, $Frames frames)"
$frameDir = "spectralgi\renders\$Id"
for ($attempt = 1; $attempt -le 3; ++$attempt) {
    & $SgiJava --enable-native-access=ALL-UNNAMED '-Dspectralgi.cinemaOutput=aov' "-Dspectralgi.cinemaTrack=$Track" '-Dspectralgi.cinemaResume=true' -cp "$Jar;$PSScriptRoot" `
        "$PSScriptRoot\PromoVideo.java" $Job $rec $Id $Seconds $Width $Height $Fps $Frames 2>&1 |
        Select-String -Pattern 'PROMO VIDEO|Exception|Error|adaptive decision' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 200) { $l.Substring(0, 200) } else { $l } } |
        Out-File -Append -Encoding utf8 $Log
    $renderStatus = $LASTEXITCODE
    $done = @(Get-ChildItem "$frameDir\frame-*.aov" -ErrorAction SilentlyContinue).Count
    Write-Log "=== attempt $attempt ended $(Get-Date -Format HH:mm:ss): $done frames"
    if ($renderStatus -eq 0 -and $done -ge $Frames) { break }
}
if ($renderStatus -ne 0 -or $done -lt $Frames) { throw "Incomplete movie. Check $Log" }
Write-Log "=== upscale $(Get-Date -Format HH:mm:ss)"
& $SgiJava --enable-native-access=ALL-UNNAMED -cp "$Jar;$PSScriptRoot" "$PSScriptRoot\CinemaUpscale.java" $frameDir frames-2x 1 0 $Frames 2>&1 |
    Select-String -Pattern 'CinemaUpscale|Exception|Error' | ForEach-Object { $_.Line } | Out-File -Append -Encoding utf8 $Log
if ($LASTEXITCODE -ne 0) { throw "Reconstruction failed. Check $Log" }
$n = $Frames
$encoder = @((Join-Path $PSScriptRoot 'pngs2mp4.exe'), (Join-Path $SgiDeps 'tools\pngs2mp4.exe'), (Join-Path $Out 'pngs2mp4.exe')) | Where-Object { Test-Path $_ } | Select-Object -First 1
if ($encoder) {
    Write-Log "=== encode $(Get-Date -Format HH:mm:ss): $n frames"
    & $encoder 'frames-2x\frame-%05d.png' 0 $n $Fps 40 "$Id-$(2 * $Width)x$(2 * $Height).mp4" 2>&1 | Select-Object -Last 2 | ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
    if ($LASTEXITCODE -ne 0) { throw "Encoding failed. Check $Log" }
} else { Write-Log 'pngs2mp4.exe not found: frames-2x holds the frames' }
Write-Log "=== video done $(Get-Date -Format HH:mm:ss)"
