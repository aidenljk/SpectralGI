param([string[]]$Runs = @('on'), [string]$Shots = 'shots.txt', [string]$Out = '', [string]$Jar = '', [string]$World = 'coast',
      [int]$Width = 2560, [int]$Height = 1600, [switch]$Full, [string]$Extra = '', [string[]]$JvmOption = @(),
      [switch]$FreshWorld)
# One game session per id in a throw-away game directory (qaGame in local.properties).
# Choose a list from tools\qa\shots or pass a path. Images land in <Out>\<id> and the game log in <Out>\<id>.log.
# Existing captures are kept. The default output is build\qa. Prefix an id with "off" to disable the light look.
#   -Full                  capture vanilla comparisons and scene snapshots too
#   -JvmOption @('-Dspectralgi.captureHorizon=true', '-Dspectralgi.qaCaptureRadius=5')
#   -FreshWorld            start each run in a new copy of the closed QA world. Copies are kept.
#   -Jar <file>            another build of the mod for comparisons
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\Env.ps1')
Assert-SgiQaGame
if (-not $Jar) { $Jar = $SgiJar }
if (-not $Out) { $Out = Join-Path $SgiRepo 'build\qa' }
# Keep experiments that place blocks out of later takes, including their
# reflections, shadows, height maps and archived distant terrain.
function New-SgiShotWorld([string]$Name, [string]$Run) {
    if ([string]::IsNullOrWhiteSpace($Name) -or $Name -in @('.', '..') -or
            $Name.IndexOfAny([IO.Path]::GetInvalidFileNameChars()) -ge 0) {
        throw 'Expected the name of a world in the QA saves directory'
    }
    $saves = Get-Item -LiteralPath (Join-Path $SgiQaGame 'saves') -Force
    $source = Get-Item -LiteralPath (Join-Path $saves.FullName $Name) -Force
    if (-not (Test-Path -LiteralPath (Join-Path $source.FullName 'level.dat') -PathType Leaf) -or
            (($saves.Attributes -bor $source.Attributes) -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'Expected a regular QA save with level.dat'
    }
    $copy = "sgi-$Run-" + [Guid]::NewGuid().ToString('N').Substring(0,12)
    $target = Join-Path $saves.FullName $copy
    # Copy regular files only, skipping Minecraft's live lock. Neither
    # hard links to the original nor links outside the save are safe.
    $lock = Join-Path $source.FullName 'session.lock'
    $handle = $null
    try {
        if (Test-Path -LiteralPath $lock -PathType Leaf) {
            $handle = [IO.File]::Open($lock, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::None)
        }
        $pending = New-Object 'System.Collections.Generic.Stack[System.IO.DirectoryInfo]'
        $pending.Push($source)
        while ($pending.Count) {
            $folder = $pending.Pop()
            $dst = $target + $folder.FullName.Substring($source.FullName.Length)
            [void][IO.Directory]::CreateDirectory($dst)
            foreach ($item in $folder.GetFileSystemInfos()) {
                if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) {
                    throw "Cannot clone linked entry $($item.FullName)"
                }
                if ($item -is [IO.DirectoryInfo]) {
                    $pending.Push($item)
                } elseif ($item.Name -ne 'session.lock') {
                    $item.CopyTo((Join-Path $dst $item.Name), $false) | Out-Null
                }
            }
        }
    } finally {
        if ($handle) { $handle.Dispose() }
    }
    return $copy
}

$list = if (Test-Path -LiteralPath $Shots) { $Shots } else { Join-Path $PSScriptRoot "shots\$Shots" }
if (-not (Test-Path -LiteralPath $list -PathType Leaf)) { throw "Shot list not found: $Shots" }
$list = (Resolve-Path -LiteralPath $list).Path
foreach ($id in $Runs) {
    if ($id -notmatch '^[a-zA-Z0-9_-]+(?:\.[a-zA-Z0-9_-]+)*$') { throw "Expected a simple run id. Got $id" }
}
# Support the historical -Extra ",'-Dfoo=x','-Dbar=y'" syntax as data.
if ($Extra) {
    $pattern = '\G\s*,\s*(?:''([^'']*)''|"([^"]*)")\s*'
    $offset = 0
    foreach ($match in [regex]::Matches($Extra, $pattern)) {
        $JvmOption += $match.Groups[1].Value + $match.Groups[2].Value
        $offset += $match.Length
    }
    if ($offset -ne $Extra.Length) { throw 'Use -JvmOption with an array of JVM options.' }
}
[void][IO.Directory]::CreateDirectory($ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Out))
$Out = (Resolve-Path -LiteralPath $Out).Path
Install-SgiJar $Jar $SgiQaGame
$launch = Join-Path $SgiRepo 'tools\instance\Launch.ps1'
$previousLog = $env:SPECTRALGI_EXPOSURE_LOG
try {
    $env:SPECTRALGI_EXPOSURE_LOG = '1'
    foreach ($id in $Runs) {
        $cap = Join-Path $Out $id
        $suffix = 1
        while ((Test-Path -LiteralPath $cap) -or (Test-Path -LiteralPath "$cap.log")) {
            $suffix += 1
            $cap = Join-Path $Out "$id-$suffix"
        }
        $look = if ($id -like 'off*') { 'false' } else { 'true' }
        $jvm = @("-Dspectralgi.qaPromo=$list", "-Dspectralgi.qaPromoScout=$(-not $Full)",
                 "-Dspectralgi.qaDir=$cap", "-Dspectralgi.lightLook=$look", '-Dspectralgi.qaWorldTime=3400') + $JvmOption
        $take = if ($FreshWorld) { New-SgiShotWorld $World $id } else { $World }
        "Capturing $cap in $take"
        & $launch -World $take -Width $Width -Height $Height -GameDirectory $SgiQaGame -JvmOption $jvm *> "$cap.log"
        if ($LASTEXITCODE -ne 0 -or !(Select-String -LiteralPath "$cap.log" -Pattern 'PROMO: done' -Quiet) -or
                (Select-String -LiteralPath "$cap.log" -Pattern 'PROMO: .+failed|PROMO: timed out' -Quiet)) {
            throw "Incomplete capture. See $cap.log (exit $LASTEXITCODE)."
        }
        "Saved $cap"
    }
} finally {
    $env:SPECTRALGI_EXPOSURE_LOG = $previousLog
}
