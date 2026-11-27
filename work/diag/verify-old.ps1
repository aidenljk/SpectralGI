param([string]$Log)
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
$game = 'C:\Users\ROG\Documents\Codex\2026-11-21\rtx\outputs\Spectral-1.21.1\.minecraft'
foreach ($run in @(@('old-deployed.jar', 'PATH:302', 'noiseThreshold=0.0001'), @('test-fix1.jar', 'PATH:303', 'adaptiveForce=4'),
                   @('test-fix1.jar', 'PATH:180', 'volumes=false'), @('test-fix1.jar', 'PATH:181', 'waterDispersion=false;dispersion=false'))) {
    "=== $($run[0]) $($run[1]) $($run[2]) $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
    & $java --enable-native-access=ALL-UNNAMED -cp $run[0] '-Djob=real-160135.job' "-Dgame=$game" "-Djobs=$($run[1])" '-Dw=640' '-Dh=360' "-Dset=$($run[2])" SceneCompare.java 2>&1 |
        Select-String -Pattern '\[SpectralGI\] render cmp' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 150) { $l.Substring(0, 150) } else { $l } } |
        Out-File -Append -Encoding utf8 $Log
}
"=== done $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log