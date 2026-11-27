param([string]$Log)
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
$game = 'C:\Users\ROG\Documents\Codex\2026-11-21\rtx\outputs\Spectral-1.21.1\.minecraft'
foreach ($run in @(@('test-fix3.jar', 'PATH:90'), @('test-n1.jar', 'PATH:91'))) {
    "=== $($run[0]) $($run[1]) $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
    & $java --enable-native-access=ALL-UNNAMED -cp $run[0] '-Djob=real-160135.job' "-Dgame=$game" "-Djobs=$($run[1])" '-Dw=640' '-Dh=360' SceneCompare.java 2>&1 |
        Select-String -Pattern '\[SpectralGI\] render cmp' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 330) { $l.Substring(0, 330) } else { $l } } |
        Out-File -Append -Encoding utf8 $Log
}
& $java ExrMse.java 640 360 spectralgi/renders/cmp-path-600/beauty.exr spectralgi/renders/cmp-path-90/beauty.exr spectralgi/renders/cmp-path-91/beauty.exr 2>&1 | Out-File -Append -Encoding utf8 $Log
"=== done $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log