param([string]$Log)
# Adaptive v2 controlled scenes with test-a4.jar: AC with the fixed cost model, and the variance-aware guide A/B.
Set-Location $PSScriptRoot
Get-Process java -ErrorAction SilentlyContinue | ForEach-Object { $_.WaitForExit() }
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
function Run([string]$label, [string[]]$props, [bool]$mean) {
    "=== $label $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
    if ($mean) { $env:SPECTRALGI_GUIDE_MEAN = '1' } else { Remove-Item Env:SPECTRALGI_GUIDE_MEAN -ErrorAction SilentlyContinue }
    $jargs = @('--enable-native-access=ALL-UNNAMED', '-cp', 'test-a7.jar') + $props + @('AdaptiveTest.java')
    & $java @jargs 2>&1 | Select-String -Pattern '^(REF|GPT|GVCM|AC|PT)\s|^\s+tile' | Out-File -Append -Encoding utf8 $Log
}
Run 'pool above, AC cost fix' @('-Dscene=pool', '-Dunder=false', '-Dms=15000', '-Dref=240000', '-Dreference=GPT', '-Druns=AC,GPT,GVCM') $false
Run 'pool under, AC cost fix' @('-Dscene=pool', '-Dunder=true', '-Dms=15000', '-Dref=240000', '-Dreference=GPT', '-Druns=AC,GPT,GVCM') $false
Run 'room, second moment' @('-Dscene=room', '-Dms=15000', '-Dref=240000', '-Dreference=GPT', '-Druns=GPT,AC,GPT,AC') $false
Run 'room, mean (A/B)' @('-Dscene=room', '-Dms=15000', '-Dref=240000', '-Dreference=GPT', '-Druns=GPT,AC,GPT,AC') $true
"=== done $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
