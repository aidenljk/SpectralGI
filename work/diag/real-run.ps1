param([string]$Log)
# Real-scene comparison (scene photo-20261127-160135, the user's job settings, 640x360): 10 min forced VCM reference,
# then 60 s runs. Waits for any running java test first (GPU contention).
Set-Location $PSScriptRoot
Get-Process java -ErrorAction SilentlyContinue | ForEach-Object { $_.WaitForExit() }
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
$game = 'C:\Users\ROG\Documents\Codex\2026-11-21\rtx\outputs\Spectral-1.21.1\.minecraft'
function Run([string]$jar, [string]$spec, [string]$set) {
    "=== $jar $spec $set $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
    $jargs = @('--enable-native-access=ALL-UNNAMED', '-cp', $jar, '-Djob=real-160135.job', "-Dgame=$game", "-Djobs=$spec", '-Dw=640', '-Dh=360')
    if ($set) { $jargs += "-Dset=$set" }
    $jargs += 'SceneCompare.java'
    & $java @jargs 2>&1 | Select-String -Pattern 'SpectralGI\] (render|adaptive decision [0-9]*0:)|^\s*(all|whole|mean)|cmp-' | Out-File -Append -Encoding utf8 $Log
}
Run 'test-a3.jar' 'PATH:600' 'adaptiveForce=4'
Run 'test-a3.jar' 'PATH:60' ''
Run 'test-a3.jar' 'PATH:61' 'adaptiveForce=2'
Run 'test-a3.jar' 'PATH:62' 'adaptiveForce=4'
Run 'old-deployed.jar' 'PATH:63' ''
"=== done $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
