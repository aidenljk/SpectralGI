param([string]$Log)
# After the photo batch: the under-water shot again without water dispersion (18 min), its RTX OFF / ON composite,
# then the video (render-video.ps1, 75 s per frame, same settings).
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
function Write-Log([string]$s) { $s | Out-File -Append -Encoding utf8 $Log }
while (Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='powershell.exe'" |
       Where-Object { $_.CommandLine -like '*PromoRender*' -or $_.CommandLine -like '*render-photos.ps1*' }) { Start-Sleep 15 }
Write-Log "=== underwater-noon-v2 (no water dispersion) $(Get-Date -Format HH:mm:ss)"
& $java --enable-native-access=ALL-UNNAMED -cp 'video.jar;.' PromoRender.java settings-nowd.job capture2\underwater-noon.sgscene underwater-noon-v2 1080 2>&1 |
    Select-String -Pattern 'PROMO RENDER|Exception|Error' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 220) { $l.Substring(0, 220) } else { $l } } |
    Out-File -Append -Encoding utf8 $Log
$on = 'spectralgi\renders\underwater-noon-v2\final.png'
if (Test-Path $on) {
    Copy-Item $on 'final\underwater-noon.png' -Force
    & $java Composite.java 'capture2\underwater-noon-off.png' $on 'final\underwater-noon-rtx.png' 'RTX OFF' 'RTX ON' ([string][char]0x0053 + 'pectralGI  ' + [char]0x00B7 + '  spectral path tracing  ' + [char]0x00B7 + '  18 min') 2>&1 |
        ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
}
Write-Log "=== video $(Get-Date -Format HH:mm:ss)"
& powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'render-video.ps1') -Log (Join-Path $PSScriptRoot 'render-video.log') -Seconds 75 -Job '..\settings-nowd.job'
Write-Log "=== chain done $(Get-Date -Format HH:mm:ss)"
