param([string]$Log)
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
$game = 'C:\Users\ROG\Documents\Codex\2026-11-21\rtx\outputs\Spectral-1.21.1\.minecraft'
foreach ($run in @(@('0', 'PATH:150', 'waterDispersion=false;dispersion=false;adaptiveForce=2'), @('1', 'PATH:151', 'waterDispersion=false;dispersion=false;adaptiveForce=2'),
                   @('2', 'PATH:152', 'waterDispersion=false;dispersion=false;adaptiveForce=2'), @('4', 'PATH:153', 'waterDispersion=false;dispersion=false;adaptiveForce=2'),
                   @('7', 'PATH:154', 'waterDispersion=false;dispersion=false;adaptiveForce=2'), @('0', 'PATH:155', 'waterDispersion=false;dispersion=false;adaptiveForce=4'))) {
    $env:SPECTRALGI_PTC_OFF = $run[0]
    "=== off=$($run[0]) $($run[1]) $($run[2]) $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
    & $java --enable-native-access=ALL-UNNAMED -cp test-fix1.jar '-Djob=real-160135.job' "-Dgame=$game" "-Djobs=$($run[1])" '-Dw=640' '-Dh=360' "-Dset=$($run[2])" SceneCompare.java 2>&1 |
        Select-String -Pattern '\[SpectralGI\] render cmp' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 150) { $l.Substring(0, 150) } else { $l } } |
        Out-File -Append -Encoding utf8 $Log
}
Remove-Item Env:SPECTRALGI_PTC_OFF -ErrorAction SilentlyContinue
"=== done $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log