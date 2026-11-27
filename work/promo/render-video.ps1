param([string]$Log, [int]$Seconds = 80, [int]$Frames = 193, [string]$Job = '..\..\diag\real-160135.job')
# Promo clip: waits for the photo batch, renders the orbit over the atrium recording (1280x800, 24 fps, Adaptive warm
# start, raw frames + .aov dumps, resumable), then the OptiX temporal 2x upscaling denoiser (2560x1600) and H.264 MP4.
Set-Location (Join-Path $PSScriptRoot 'video')
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
function Write-Log([string]$s) { $s | Out-File -Append -Encoding utf8 $Log }
while (Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='powershell.exe'" |
       Where-Object { $_.CommandLine -like '*PromoRender*' -or $_.CommandLine -like '*render-photos.ps1*' }) { Start-Sleep 15 }
Write-Log "=== video render start $(Get-Date -Format HH:mm:ss) ($Seconds s per frame, $Frames frames)"
$out = 'spectralgi\renders\atrium-orbit'
for ($attempt = 1; $attempt -le 3; ++$attempt) {
    & $java --enable-native-access=ALL-UNNAMED '-Dspectralgi.cinemaAov=true' '-Dspectralgi.cinemaResume=true' -cp '..\video.jar;..' `
        ..\PromoVideo.java $Job rec-overview atrium-orbit $Seconds 1280 800 24 2>&1 |
        Select-String -Pattern 'PROMO VIDEO|Exception|Error|adaptive decision' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 200) { $l.Substring(0, 200) } else { $l } } |
        Out-File -Append -Encoding utf8 $Log
    $done = @(Get-ChildItem "$out\frame-*.png" -ErrorAction SilentlyContinue).Count
    Write-Log "=== attempt $attempt ended $(Get-Date -Format HH:mm:ss): $done frames"
    if ($done -ge $Frames) { break }
}
Write-Log "=== upscale $(Get-Date -Format HH:mm:ss)"
& $java --enable-native-access=ALL-UNNAMED -cp '..\video.jar;..' ..\CinemaUpscale.java $out frames-2x 1 2>&1 |
    Select-String -Pattern 'CinemaUpscale|Exception|Error' | ForEach-Object { $_.Line } | Out-File -Append -Encoding utf8 $Log
$n = @(Get-ChildItem 'frames-2x\frame-*.png' -ErrorAction SilentlyContinue).Count
Write-Log "=== encode $(Get-Date -Format HH:mm:ss): $n frames"
& ..\pngs2mp4.exe 'frames-2x\frame-%05d.png' 0 $n 24 40 'atrium-orbit-2560x1600.mp4' 2>&1 | Select-Object -Last 2 | ForEach-Object { "$_" } |
    Out-File -Append -Encoding utf8 $Log
Write-Log "=== video done $(Get-Date -Format HH:mm:ss)"
