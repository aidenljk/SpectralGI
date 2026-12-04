param([string]$List = 'runs.txt', [string]$Jar = 'exp.jar', [string]$Out = 'results.txt')
# Experiment runner: each line of $List is  id|job|scene|seconds|w|h|ENV=v;ENV2=v  (# comments).
# Renders through PromoRender (the real queue path), appends metrics + the Adaptive summary to $Out.
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
foreach ($line in Get-Content $List) {
    if (-not $line.Trim() -or $line.StartsWith('#')) { continue }
    $f = $line.Split('|')
    $id = $f[0]; $job = $f[1]; $scene = $f[2]; $sec = $f[3]; $w = $f[4]; $h = $f[5]
    $saved = @{}
    if ($f.Count -gt 6 -and $f[6]) { foreach ($kv in $f[6].Split(';')) { $p = $kv.Split('='); $saved[$p[0]] = [Environment]::GetEnvironmentVariable($p[0]); [Environment]::SetEnvironmentVariable($p[0], $p[1]) } }
    $all = & $java --enable-native-access=ALL-UNNAMED -cp "$Jar;..\promo" ..\promo\PromoRender.java $job $scene $id $sec $w $h 2>&1 | ForEach-Object { "$_" }
    New-Item -ItemType Directory -Force logs | Out-Null; [IO.File]::WriteAllLines("$PSScriptRoot\logs\$id.log", [string[]]$all)   # full output (debug prints)
    $res = $all | Select-String 'PROMO RENDER|Exception' | ForEach-Object { $_.Line }
    foreach ($k in $saved.Keys) { [Environment]::SetEnvironmentVariable($k, $saved[$k]) }
    $txt = "spectralgi\renders\$id\render.txt"
    $ad = if (Test-Path $txt) { (Select-String -Path $txt -Pattern '^adaptive=' | Select-Object -First 1).Line } else { 'no render.txt' }
    "$(Get-Date -Format HH:mm:ss) [$($f[6])] $res" | Out-File -Append -Encoding utf8 $Out
    "    $ad" | Out-File -Append -Encoding utf8 $Out
}
'=== done' | Out-File -Append -Encoding utf8 $Out
