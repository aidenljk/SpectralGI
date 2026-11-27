param([string]$Log)
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
$game = 'C:\Users\ROG\Documents\Codex\2026-11-21\rtx\outputs\Spectral-1.21.1\.minecraft'
foreach ($u in 'true', 'false') {
    "=== pool under=$u $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
    & $java --enable-native-access=ALL-UNNAMED -cp test-fix2.jar '-Dscene=pool' "-Dunder=$u" '-Dms=15000' '-Dref=120000' '-Dreference=GVCM' '-Druns=GPT,AC' AdaptiveTest.java 2>&1 |
        Select-String -Pattern '^(REF|GPT|AC)\s' | Out-File -Append -Encoding utf8 $Log
}
foreach ($run in @(@('PATH:156', 'waterDispersion=false;dispersion=false;adaptiveForce=2'), @('PATH:304', ''))) {
    "=== $($run[0]) $($run[1]) $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
    & $java --enable-native-access=ALL-UNNAMED -cp test-fix2.jar '-Djob=real-160135.job' "-Dgame=$game" "-Djobs=$($run[0])" '-Dw=640' '-Dh=360' "-Dset=$($run[1])" SceneCompare.java 2>&1 |
        Select-String -Pattern '\[SpectralGI\] render cmp' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 150) { $l.Substring(0, 150) } else { $l } } |
        Out-File -Append -Encoding utf8 $Log
}
"=== done $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log