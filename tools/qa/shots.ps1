param([string[]]$Runs = @('on'), [string]$Shots = 'shots.txt', [string]$Out = '', [string]$Jar = '', [string]$World = 'coast',
      [int]$Width = 2560, [int]$Height = 1600, [switch]$Full, [string]$Extra = '')
# Scripted in-game screenshots (PromoQa) in the throw-away QA game directory (qaGame in local.properties): one game
# session per run id, shots from tools\qa\shots\<Shots> (or any path), results in <Out>\<id> with the game log in
# <Out>\<id>.log. Default <Out>: build\qa. Run ids starting with "off" run with the light look off.
#   -Full                        also vanilla comparison screenshots and scene snapshots
#   -Extra ",'-Dspectralgi.x=y'" more JVM options
#   -Jar <file>                  another build of the mod (old jars for comparisons)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\Env.ps1')
Assert-SgiQaGame
if (-not $Jar) { $Jar = $SgiJar }
if (-not $Out) { $Out = Join-Path $SgiRepo 'build\qa' }
$list = if (Test-Path -LiteralPath $Shots) { (Resolve-Path -LiteralPath $Shots).Path } else { Join-Path $PSScriptRoot "shots\$Shots" }
if (-not (Test-Path -LiteralPath $list)) { throw "Shot list not found: $Shots" }
New-Item -ItemType Directory -Force (Join-Path $SgiQaGame 'mods'), $Out | Out-Null
$Out = (Resolve-Path -LiteralPath $Out).Path
Copy-Item -LiteralPath $Jar (Join-Path $SgiQaGame 'mods\spectralgi-1.0.0.jar') -Force
$env:SPECTRALGI_EXPOSURE_LOG = '1'
$launch = Join-Path $SgiRepo 'tools\instance\Launch.ps1'
foreach ($id in $Runs) {
    $cap = Join-Path $Out $id
    if (Test-Path -LiteralPath $cap) { Remove-Item -Recurse -Force -LiteralPath $cap }
    $look = if ($id -like 'off*') { 'false' } else { 'true' }
    $jvm = "'-Dspectralgi.qaPromo=$list','-Dspectralgi.qaPromoScout=$(-not $Full)','-Dspectralgi.qaDir=$cap','-Dspectralgi.lightLook=$look'$Extra"
    powershell -NoProfile -ExecutionPolicy Bypass -Command "& '$launch' -World '$World' -Width $Width -Height $Height -GameDirectory '$SgiQaGame' -JvmOption @($jvm)" *> "$cap.log"
    "$id done (exit $LASTEXITCODE)"
}
