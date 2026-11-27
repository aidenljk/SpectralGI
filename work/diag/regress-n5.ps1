param([string]$Log)
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
"=== OpticsCheck $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
& $java --enable-native-access=ALL-UNNAMED -cp test-n5.jar ../../outputs/SpectralGI/tools/OpticsCheck.java 2>&1 | Select-String -Pattern '^(PASS|FAIL)' | ForEach-Object { $_.Line.Substring(0, [Math]::Min(100, $_.Line.Length)) } | Out-File -Append -Encoding utf8 $Log
foreach ($cfg in @(@('pool','true'), @('pool','false'), @('room','false'))) {
    "=== $($cfg[0]) under=$($cfg[1]) $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
    & $java --enable-native-access=ALL-UNNAMED -cp test-n5.jar "-Dscene=$($cfg[0])" "-Dunder=$($cfg[1])" '-Dms=15000' '-Dref=120000' '-Dreference=GVCM' '-Druns=AC,GPT' AdaptiveTest.java 2>&1 |
        Select-String -Pattern '^(REF|GPT|AC)\s' | Out-File -Append -Encoding utf8 $Log
}
"=== done $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log