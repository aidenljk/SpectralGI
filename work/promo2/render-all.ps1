param([string]$Log = 'render-all.log', [int]$Seconds = 1080, [string]$Only = '')
# Promo 2 stills: 1280x720, $Seconds each (18 min), the user's job settings (Adaptive, strict, OIDN, glass and water
# dispersion on), then the RTX OFF / ON composites. Outputs: spectralgi\renders\<id>\, final\<id>.png, final\<id>-rtx.png.
# The cellar is shown at half the metered exposure (a low-key night interior; the meter brightens the dark room 2x).
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
function Write-Log([string]$s) { "$(Get-Date -Format HH:mm:ss) $s" | Out-File -Append -Encoding utf8 $Log }
New-Item -ItemType Directory -Force final | Out-Null
$shots = @(
    @{ id = 'coast-113400';   job = 'photo.job';  scene = '..\promo\capture2\coast-113400.sgscene'; off = '..\promo\capture2\coast-113400-off.png'; ev = 1.0 },
    @{ id = 'cherry-grove';   job = 'photo.job';  scene = 'capture3\cherry.sgscene';               off = 'capture3\cherry-off.png'; ev = 1.0 },
    @{ id = 'forest-lake';    job = 'photo.job';  scene = 'capture4\lake2.sgscene';                off = 'capture4\lake2-off.png'; ev = 1.0 },
    @{ id = 'aquarium-cat';   job = 'photo.job';  scene = 'capture10\aqua.sgscene';                off = 'capture10\aqua-off.png'; ev = 1.4 },
    @{ id = 'lantern-cellar'; job = 'cellar.job'; scene = 'capture7\cellar.sgscene';               off = 'capture7\cellar-off.png'; ev = 0.5 })
$caption = [string][char]0x0053 + 'pectralGI  ' + [char]0x00B7 + '  spectral path tracing  ' + [char]0x00B7 + '  18 min'
foreach ($s in $shots) {
    if ($Only -and $s.id -notmatch $Only) { continue }
    Write-Log "=== $($s.id) start"
    & $java --enable-native-access=ALL-UNNAMED -cp 'render.jar;..\promo' ..\promo\PromoRender.java $s.job $s.scene $s.id $Seconds 1280 720 2>&1 |
        Select-String -Pattern 'PROMO RENDER|Exception|Error' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 220) { $l.Substring(0, 220) } else { $l } } |
        Out-File -Append -Encoding utf8 $Log
    $dirR = "spectralgi\renders\$($s.id)"
    $on = "$dirR\final.png"
    if ($s.ev -ne 1.0 -and (Test-Path "$dirR\denoised.exr")) {
        $e = [double](& $java -cp render.jar SnapExposure.java $s.scene 2>$null | Select-Object -Last 1).Split(' ')[-1]
        & $java ..\diag\ExrView.java 1280 720 "$dirR\denoised.exr" "$dirR\final-dark.png" ([string]($e * $s.ev)) 2>&1 | Out-Null
        if (Test-Path "$dirR\final-dark.png") { $on = "$dirR\final-dark.png"; Write-Log "exposure x$($s.ev) of $e" }
    }
    if (Test-Path $on) {
        Copy-Item $on "final\$($s.id).png" -Force
        & $java ..\promo\Composite.java $s.off $on "final\$($s.id)-rtx.png" 'RTX OFF' 'RTX ON' $caption 2>&1 | ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
    } else { Write-Log "no final image for $($s.id)" }
    Write-Log "=== $($s.id) done"
}
Write-Log '=== all done'
