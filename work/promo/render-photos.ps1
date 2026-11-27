param([string]$Log)
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
$cap = 'C:\Users\ROG\Documents\Codex\2026-11-21\rtx\work\promo\capture2'
$shots = @(@('overview-sunset', "$cap\overview-sunset.sgscene"), @('underwater-noon', "$cap\underwater-noon.sgscene"),
           @('glass-afternoon', "$cap\glass-afternoon.sgscene"), @('overview-night', "$cap\overview-night.sgscene"),
           @('coast-113400', 'C:\Users\ROG\Documents\Codex\2026-11-21\rtx\outputs\Spectral-1.21.1\.minecraft\spectralgi\scenes\photo-20261127-113400.sgscene'))
foreach ($s in $shots) {
    "=== $($s[0]) $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
    & $java --enable-native-access=ALL-UNNAMED -cp 'promo.jar;.' PromoRender.java ..\diag\real-160135.job $s[1] $s[0] 1080 2>&1 |
        Select-String -Pattern 'PROMO RENDER|render .*: \d+ samples, (300|600|900) s|Exception|Error' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 220) { $l.Substring(0, 220) } else { $l } } |
        Out-File -Append -Encoding utf8 $Log
}
"=== done $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log