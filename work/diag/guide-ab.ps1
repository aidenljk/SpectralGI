param([string]$Log)
# Guide training A/B (SPECTRALGI_GUIDE_MODE 0 / 1 / 2) on the controlled scenes: all-PT tiles, the estimator's own
# median per-pixel relative error at equal time (no reference needed; the short REF run is ignored).
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
foreach ($scene in @(@('room','false'), @('pool','false'), @('pool','true'))) {
    foreach ($mode in 0, 1, 2) {
        $env:SPECTRALGI_GUIDE_MODE = "$mode"
        "=== scene=$($scene[0]) under=$($scene[1]) mode=$mode" | Out-File -Append -Encoding utf8 $Log
        & $java --enable-native-access=ALL-UNNAMED -cp test-a9.jar "-Dscene=$($scene[0])" "-Dunder=$($scene[1])" '-Dms=15000' '-Dref=3000' '-Dreference=PT' '-Druns=GPT,GPT,AC' AdaptiveTest.java 2>&1 |
            Select-String -Pattern '^(GPT|AC)\s' | Out-File -Append -Encoding utf8 $Log
    }
}
Remove-Item Env:SPECTRALGI_GUIDE_MODE -ErrorAction SilentlyContinue
"=== done" | Out-File -Append -Encoding utf8 $Log
