param([Parameter(Mandatory)][string]$List, [string]$Jar = '', [string]$Out = '', [string]$Results = 'results.txt')
# Offline experiment runner. Each line of $List is
#   id|job|scene|seconds|width|height|ENV=value;ENV2=value        (# starts a comment)
# job: a file in tools\bench\jobs or tools\promo\jobs (or a path); scene: a .sgscene path, relative paths are looked
# up in <data>\scenes. Every run renders through the real queue path (tools\promo\PromoRender.java) in <Out>
# (default build\bench): spectralgi\renders\<id>\ holds the images and render.txt, logs\<id>.log the full output,
# and <Results> collects one line of metrics plus the Adaptive summary per run.
$ErrorActionPreference = 'Continue'
. (Join-Path $PSScriptRoot '..\Env.ps1')
if (-not $Jar) { $Jar = $SgiJar }
if (-not $Out) { $Out = Join-Path $SgiRepo 'build\bench' }
$lines = Get-Content -LiteralPath $List
New-Item -ItemType Directory -Force $Out, (Join-Path $Out 'logs') | Out-Null
$Out = (Resolve-Path -LiteralPath $Out).Path
Set-Location $Out
$promo = Join-Path $SgiRepo 'tools\promo'
function Find-Input([string]$name, [string[]]$folders) {
    if (Test-Path -LiteralPath $name) { return (Resolve-Path -LiteralPath $name).Path }
    foreach ($d in $folders) { $p = Join-Path $d $name; if ($d -and (Test-Path -LiteralPath $p)) { return $p } }
    throw "Not found: $name"
}
foreach ($line in $lines) {
    if (-not $line.Trim() -or $line.StartsWith('#')) { continue }
    $f = $line.Split('|')
    $id = $f[0]; $sec = $f[3]; $w = $f[4]; $h = $f[5]
    $job = Find-Input $f[1] @((Join-Path $PSScriptRoot 'jobs'), (Join-Path $promo 'jobs'))
    $scene = Find-Input $f[2] @($(if ($SgiData) { Join-Path $SgiData 'scenes' }))
    $saved = @{}
    if ($f.Count -gt 6 -and $f[6]) { foreach ($kv in $f[6].Split(';')) { $p = $kv.Split('='); $saved[$p[0]] = [Environment]::GetEnvironmentVariable($p[0]); [Environment]::SetEnvironmentVariable($p[0], $p[1]) } }
    $all = & $SgiJava --enable-native-access=ALL-UNNAMED -cp "$Jar;$promo" "$promo\PromoRender.java" $job $scene $id $sec $w $h 2>&1 | ForEach-Object { "$_" }
    [IO.File]::WriteAllLines((Join-Path $Out "logs\$id.log"), [string[]]$all)
    $res = $all | Select-String 'PROMO RENDER|Exception' | ForEach-Object { $_.Line }
    foreach ($k in $saved.Keys) { [Environment]::SetEnvironmentVariable($k, $saved[$k]) }
    $txt = "spectralgi\renders\$id\render.txt"
    $ad = if (Test-Path $txt) { (Select-String -Path $txt -Pattern '^adaptive=' | Select-Object -First 1).Line } else { 'no render.txt' }
    "$(Get-Date -Format HH:mm:ss) [$($f[6])] $res" | Out-File -Append -Encoding utf8 $Results
    "    $ad" | Out-File -Append -Encoding utf8 $Results
}
'=== done' | Out-File -Append -Encoding utf8 $Results
