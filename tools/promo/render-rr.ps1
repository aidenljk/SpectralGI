param([string]$Recording = 'promo1\rec-overview', [string]$Track = '', [string]$Out = '', [string]$Id = 'atrium-rr',
      [int]$Seconds = 8, [int]$Frames = 193, [int]$Width = 2560, [int]$Height = 1440, [int]$Fps = 24, [string]$Job = '',
      [string]$Jar = '', [int]$Quality = 5, [string]$OutSize = '', [double]$Scale = 1.0, [switch]$Split)
# Promo clip denoised by DLSS Ray Reconstruction: renders a camera track over a cinema recording
# (<data>\scenes\<Recording>) with a short time per frame and one Halton sub-pixel jitter per frame
# (-Dspectralgi.cinemaRr, .aov dumps with the RR guides, resumable), then RrDenoise.java (RR in frame order,
# the real-time display curve at the clip's median exposure x Scale), then H.264.
# Quality 5 = DLAA (the frames are the output size); 2 = Quality etc. render at the mode's optimal size: pass that as
# Width x Height and the final size as -OutSize WxH (RrDenoise reports the size it needs when they do not match).
# Outputs in <Out> (default <data>\promo\rr\<Id>): spectralgi\renders\<Id>\ raw frames, rr\ PNGs, <Id>-<W>x<H>.mp4.
$ErrorActionPreference = 'Continue'
. (Join-Path $PSScriptRoot '..\Env.ps1')
if (-not $Jar) { $Jar = $SgiJar }
if (-not $Job) { $Job = Join-Path $PSScriptRoot 'jobs\video-nowd.job' }
if (-not $Track) { $Track = Join-Path $PSScriptRoot 'track-atrium-orbit.txt' }
if (-not $SgiData) { throw 'Set data in local.properties.' }
if (-not $Out) { $Out = Join-Path $SgiData "promo\rr\$Id" }
$rec = Join-Path $SgiData "scenes\$Recording"
$Track = (Resolve-Path -LiteralPath $Track -ErrorAction Stop).Path
$Job = (Resolve-Path -LiteralPath $Job -ErrorAction Stop).Path
$Jar = (Resolve-Path -LiteralPath $Jar -ErrorAction Stop).Path
if ($Frames -lt 1) { throw 'A clip needs at least one frame.' }
New-Item -ItemType Directory -Force $Out | Out-Null
Set-Location $Out
$Log = Join-Path $Out 'render-rr.log'
function Write-Log([string]$s) { $s | Out-File -Append -Encoding utf8 $Log }
$rrScale = if ($OutSize) { [double]($OutSize.Split('x')[0]) / $Width } else { 1.0 }
Write-Log "=== RR render start $(Get-Date -Format HH:mm:ss) ($Seconds s per frame, $Frames frames, ${Width}x$Height, scale $rrScale)"
$frameDir = "spectralgi\renders\$Id"   # not $frames: PowerShell names are case-insensitive ($Frames is the count)
for ($attempt = 1; $attempt -le 3; ++$attempt) {
    & $SgiJava --enable-native-access=ALL-UNNAMED '-Dspectralgi.cinemaOutput=aov' "-Dspectralgi.cinemaTrack=$Track" '-Dspectralgi.cinemaResume=true' "-Dspectralgi.cinemaRr=$rrScale" `
        -cp "$Jar;$PSScriptRoot" "$PSScriptRoot\PromoVideo.java" $Job $rec $Id $Seconds $Width $Height $Fps $Frames 2>&1 |
        Select-String -Pattern 'PROMO VIDEO|Exception|Error' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 200) { $l.Substring(0, 200) } else { $l } } |
        Out-File -Append -Encoding utf8 $Log
    $renderStatus = $LASTEXITCODE
    $done = @(Get-ChildItem "$frameDir\frame-*.aov" -ErrorAction SilentlyContinue).Count
    Write-Log "=== attempt $attempt ended $(Get-Date -Format HH:mm:ss): $done frames"
    if ($renderStatus -eq 0 -and $done -ge $Frames) { break }
}
if ($renderStatus -ne 0 -or $done -lt $Frames) { throw "Incomplete movie. Check $Log" }
Write-Log "=== Ray Reconstruction $(Get-Date -Format HH:mm:ss)"
$props = @("-Dquality=$Quality", "-Dfps=$Fps")
if ($OutSize) { $props += "-Dout=$OutSize" }
if ($Split) { $props += '-Dsplit=true' }
& $SgiJava --enable-native-access=ALL-UNNAMED @props -cp "$Jar" "$PSScriptRoot\RrDenoise.java" $frameDir rr $Scale 0 $Frames 2>&1 |
    Select-String -Pattern 'RrDenoise|frame|Exception|Error' | ForEach-Object { $_.Line } | Out-File -Append -Encoding utf8 $Log
if ($LASTEXITCODE -ne 0) { throw "Reconstruction failed. Check $Log" }
$n = $Frames
$encoder = @((Join-Path $PSScriptRoot 'pngs2mp4.exe'), (Join-Path $SgiDeps 'tools\pngs2mp4.exe'), (Join-Path $Out 'pngs2mp4.exe')) |
    Where-Object { Test-Path $_ } | Select-Object -First 1
$size = if ($OutSize) { $OutSize } else { "${Width}x$Height" }
if ($encoder) {
    Write-Log "=== encode $(Get-Date -Format HH:mm:ss): $n frames"
    & $encoder 'rr\frame-%05d.png' 0 $n $Fps 60 "$Id-$size.mp4" 2>&1 | Select-Object -Last 2 | ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
    if ($LASTEXITCODE -ne 0) { throw "Encoding failed. Check $Log" }
} else { Write-Log 'pngs2mp4.exe not found: rr\ holds the frames' }
Write-Log "=== RR video done $(Get-Date -Format HH:mm:ss)"
