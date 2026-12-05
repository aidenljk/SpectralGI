# Launches the isolated Fabric development instance with a local single-player profile.
# Works from the repository (the instance is found through local.properties, see tools/Env.ps1) and as a copy
# placed in the instance folder itself, next to runtime\ (Play.cmd starts that copy).
[CmdletBinding()]
param(
    [switch]$Qa,
    [switch]$Suite,
    [switch]$Menu,
    [string]$World = 'Spectral Atrium',
    [string]$GameDirectory = '',
    [ValidateSet('Balanced','Performance','Quality')][string]$Preset = 'Balanced',
    [ValidateRange(16, 10000)][int]$Frames = 240,
    [ValidateRange(320, 7680)][int]$Width = 1280,
    [ValidateRange(240, 4320)][int]$Height = 720,
    [string]$CaptureDir = '',
    [string[]]$JvmOption = @()
)
$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'runtime')) { $instancePath = $PSScriptRoot }
else { . (Join-Path $PSScriptRoot '..\Env.ps1'); $instancePath = $SgiInstance }
$gamePath = Join-Path $instancePath '.minecraft'
if ($GameDirectory) { $gamePath = (Resolve-Path -LiteralPath $GameDirectory).Path }
$runtimePath = Join-Path $instancePath 'runtime'
$javaPath = Join-Path $runtimePath 'java21\bin\java.exe'
$classList = Get-Content -LiteralPath (Join-Path $runtimePath 'classpath.txt') -Encoding UTF8
$classPathValue = ($classList | ForEach-Object { Join-Path $instancePath $_ }) -join ';'
$nativePath = Join-Path $runtimePath 'natives'
$vm = @('-Xms512M', '-Xmx4G', '-XX:+UseG1GC', '-Dfile.encoding=UTF-8',
    "-Djava.library.path=$nativePath", "-Dorg.lwjgl.librarypath=$nativePath")
if ($Preset -eq 'Performance') {
    $vm += @('-Dspectralgi.scale=0.65','-Dspectralgi.maxWidth=960','-Dspectralgi.photonGrid=224',
             '-Dspectralgi.bounces=4','-Dspectralgi.budgetMs=11')
}
if ($Preset -eq 'Quality') {
    $vm += @('-Dspectralgi.scale=1','-Dspectralgi.maxWidth=1920','-Dspectralgi.photonGrid=448',
             '-Dspectralgi.bounces=7','-Dspectralgi.adaptive=false')
}
if ($Qa -or $Suite) {
    if (-not $CaptureDir) { $CaptureDir = Join-Path $gamePath 'screenshots\spectral-qa' }
    $CaptureDir = [IO.Path]::GetFullPath($CaptureDir)
    [void][IO.Directory]::CreateDirectory($CaptureDir)
    $vm += @('-Dspectralgi.qa=true', "-Dspectralgi.qaFrames=$Frames", "-Dspectralgi.qaDir=$CaptureDir")
    if ($Suite) { $vm += @('-Dspectralgi.qaSuite=true','-Dspectralgi.qaTime=12','-Dspectralgi.adaptive=false') }
}
$vm += $JvmOption
$client = @('-cp', $classPathValue, 'net.fabricmc.loader.impl.launch.knot.KnotClient',
    '--gameDir', $gamePath, '--assetsDir', (Join-Path $runtimePath 'assets'), '--assetIndex', '17',
    '--version', '1.21.1', '--versionType', 'SpectralGI Fabric', '--username', 'SpectralQA',
    '--uuid', '36ba0e159d6331d1b9e3f9b31689a86b', '--userType', 'legacy', '--accessToken', '0',
    '--disableMultiplayer', '--width', "$Width", '--height', "$Height")
if (-not $Menu) { $client += @('--quickPlaySingleplayer', $World) }
# One quoted argument per line avoids Win32's 32767-character command-line ceiling.
$argumentPath = Join-Path $runtimePath ('launch-' + $PID + '.args')
$vmArgs = @($vm + $client) | ForEach-Object { '"' + $_.Replace('\', '/').Replace('"', '\"') + '"' }
[IO.File]::WriteAllLines($argumentPath, $vmArgs, [Text.UTF8Encoding]::new($false))
Push-Location -LiteralPath $gamePath
try {
    & $javaPath ('@' + $argumentPath)
    $gameExitCode = $LASTEXITCODE
} finally {
    Pop-Location
    [IO.File]::Delete($argumentPath)
}
exit $gameExitCode
