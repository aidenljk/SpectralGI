param([string]$List = 'runs.txt')
# Real-time stability bisection in the throw-away game copy: each line of $List is
#   id|jar|view|jvm options separated by ';'
# A still view (Benchmark, 2560x1600), the last 40 frames saved (burst-NNN.png), then FrameJitter's per-pair change.
$ErrorActionPreference = 'Continue'
$root = 'C:\Users\ROG\Documents\Codex\2026-11-21\rtx'
$copy = "$root\work\qa-review3\game"
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
Set-Location "$root\outputs\Spectral-1.21.1"
foreach ($line in Get-Content "$PSScriptRoot\$List") {
    if (-not $line.Trim() -or $line.StartsWith('#')) { continue }
    $f = $line.Split('|')
    $id = $f[0]; $jar = $f[1]; $view = $f[2]; $opts = if ($f.Count -gt 3) { $f[3].Split(';') | Where-Object { $_ } } else { @() }
    if (Get-Process java,javaw -ErrorAction SilentlyContinue) { "$id skipped: a game is running"; continue }
    Copy-Item $jar "$copy\mods\spectralgi-1.0.0.jar" -Force
    $envs = @{}; if ($f.Count -gt 4 -and $f[4]) { foreach ($kv in $f[4].Split(";")) { $p = $kv.Split("="); $envs[$p[0]] = [Environment]::GetEnvironmentVariable($p[0]); [Environment]::SetEnvironmentVariable($p[0], $p[1]) } }
    $cap = "$PSScriptRoot\$id"
    if (Test-Path $cap) { Remove-Item -Recurse -Force $cap }
    $jvm = @("-Dspectralgi.qaView=$view", '-Dspectralgi.qaWorldTime=3400', '-Dspectralgi.qaBurst=40') + $opts
    $jvmText = ($jvm | ForEach-Object { "'$_'" }) -join ','
    powershell -NoProfile -ExecutionPolicy Bypass -Command "& .\Launch.ps1 -Qa -Frames 300 -Width 2560 -Height 1600 -GameDirectory '$copy' -CaptureDir '$cap' -JvmOption @($jvmText)" *> "$cap.log"
    foreach ($k in $envs.Keys) { [Environment]::SetEnvironmentVariable($k, $envs[$k]) }
    $s = Get-Content "$cap\summary.txt" -TotalCount 1 -ErrorAction SilentlyContinue
    "{0}: {1}" -f $id, ($s -replace '.*internal=','internal=' -replace ' transfer.*optix_p50',' optix_p50' -replace ' optix_p95.*','')
}
