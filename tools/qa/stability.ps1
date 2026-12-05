param([Parameter(Mandatory)][string]$List, [string]$Out = '')
# Real-time comparisons in the throw-away QA game directory (qaGame in local.properties). Each line of $List is
#   id|jar|view|jvm options separated by ';'|ENV=value;ENV2=value
# (jar empty = the current build). A still view (Benchmark, 2560x1600, 300 frames) with the last 40 frames saved
# as burst-NNN.png; tests\FrameJitter.java measures the change between consecutive frames of such a burst.
$ErrorActionPreference = 'Continue'
. (Join-Path $PSScriptRoot '..\Env.ps1')
Assert-SgiQaGame
if (-not $Out) { $Out = Join-Path $SgiRepo 'build\qa' }
New-Item -ItemType Directory -Force $Out | Out-Null
$Out = (Resolve-Path -LiteralPath $Out).Path
$launch = Join-Path $SgiRepo 'tools\instance\Launch.ps1'
foreach ($line in Get-Content -LiteralPath $List) {
    if (-not $line.Trim() -or $line.StartsWith('#')) { continue }
    $f = $line.Split('|')
    $id = $f[0]; $jar = if ($f[1]) { $f[1] } else { $SgiJar }; $view = $f[2]
    $opts = if ($f.Count -gt 3) { $f[3].Split(';') | Where-Object { $_ } } else { @() }
    if (Get-Process java, javaw -ErrorAction SilentlyContinue) { "$id skipped: a game is running"; continue }
    Copy-Item -LiteralPath $jar (Join-Path $SgiQaGame 'mods\spectralgi-1.0.0.jar') -Force
    $envs = @{}
    if ($f.Count -gt 4 -and $f[4]) { foreach ($kv in $f[4].Split(';')) { $p = $kv.Split('='); $envs[$p[0]] = [Environment]::GetEnvironmentVariable($p[0]); [Environment]::SetEnvironmentVariable($p[0], $p[1]) } }
    $cap = Join-Path $Out $id
    if (Test-Path -LiteralPath $cap) { Remove-Item -Recurse -Force -LiteralPath $cap }
    $jvm = @("-Dspectralgi.qaView=$view", '-Dspectralgi.qaWorldTime=3400', '-Dspectralgi.qaBurst=40') + $opts
    $jvmText = ($jvm | ForEach-Object { "'$_'" }) -join ','
    powershell -NoProfile -ExecutionPolicy Bypass -Command "& '$launch' -Qa -Frames 300 -Width 2560 -Height 1600 -GameDirectory '$SgiQaGame' -CaptureDir '$cap' -JvmOption @($jvmText)" *> "$cap.log"
    foreach ($k in $envs.Keys) { [Environment]::SetEnvironmentVariable($k, $envs[$k]) }
    $s = Get-Content "$cap\summary.txt" -TotalCount 1 -ErrorAction SilentlyContinue
    "{0}: {1}" -f $id, ($s -replace '.*internal=', 'internal=' -replace ' transfer.*optix_p50', ' optix_p50' -replace ' optix_p95.*', '')
}
