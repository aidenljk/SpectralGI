# Locations of everything the build and the tools need outside the repository. Dot-source this file.
# Each setting is looked up as the environment variable SPECTRALGI_<NAME>, then as the line `<name>=<value>` of
# local.properties in the repository root, then falls back to its default. See local.properties.example.
$SgiRepo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
function Get-SgiSetting([string]$Name, [string]$Default = '') {
    $value = [Environment]::GetEnvironmentVariable('SPECTRALGI_' + $Name.ToUpperInvariant())
    $file = Join-Path $SgiRepo 'local.properties'
    if (-not $value -and (Test-Path -LiteralPath $file)) {
        foreach ($line in [IO.File]::ReadAllLines($file)) {
            $text = $line.Trim()
            $at = $text.IndexOf('=')
            if ($at -gt 0 -and -not $text.StartsWith('#') -and $text.Substring(0, $at).Trim() -eq $Name) {
                $value = $text.Substring($at + 1).Trim()
            }
        }
    }
    if ($value) { $value } else { $Default }
}
function Get-SgiDirectory([string]$Name, [string]$Default) { [IO.Path]::GetFullPath((Get-SgiSetting $Name $Default)) }
$SgiDeps = Get-SgiDirectory 'deps' (Join-Path $SgiRepo '.deps')             # sdk\, libs\, java\, msvc\
$SgiInstance = Get-SgiDirectory 'instance' (Join-Path $SgiDeps 'instance')   # runtime\ and .minecraft\
$SgiQaGame = Get-SgiSetting 'qaGame'                                         # throw-away game directory for QA runs
$SgiData = Get-SgiSetting 'data'                                             # scene snapshots, promo inputs
$SgiJdk = Get-SgiSetting 'jdk' $env:JAVA_HOME
$SgiJava = if ($SgiJdk) { Join-Path $SgiJdk 'bin\java.exe' } else { 'java.exe' }
# The mod version lives in fabric.mod.json; the jar is named after it.
$SgiVersion = ([IO.File]::ReadAllText((Join-Path $SgiRepo 'src\main\resources\fabric.mod.json')) | ConvertFrom-Json).version
$SgiJar = Join-Path $SgiRepo "build\libs\spectralgi-$SgiVersion.jar"
# Use the selected jar's Fabric version, not the checkout's version, for QA baselines.
function Install-SgiJar([string]$Jar, [string]$Game) {
    $install = Join-Path $SgiRepo 'tools\instance\install_jar.py'
    $interpreter = Get-SgiSetting 'python'
    if ($interpreter) { & $interpreter $install $Jar $Game }
    elseif (Get-Command py.exe -ErrorAction SilentlyContinue) { & py.exe -3 $install $Jar $Game }
    else { & python $install $Jar $Game }
    if ($LASTEXITCODE -ne 0) { throw "Failed to install SpectralGI from $Jar" }
}
function Assert-SgiQaGame {
    if (-not $SgiQaGame -or -not (Test-Path -LiteralPath $SgiQaGame)) {
        throw 'Set qaGame in local.properties to a throw-away copy of a game directory (never your real saves).'
    }
}

# Keep flags local to one test-list row, including when the command throws.
# PowerShell can coerce $null to an empty string at the .NET boundary. In
# a child with the UCRT, getenv then returns "" and atoi silently picks 0.
function Invoke-SgiTestCase([string]$Overrides, [scriptblock]$Run) {
    $original = @{}
    try {
        foreach ($entry in $Overrides.Split(';')) {
            if (-not $entry) { continue }
            $cut = $entry.IndexOf('=')
            if ($cut -le 0) { throw "Expected NAME=value in the test environment" }
            $key = $entry.Substring(0, $cut)
            if (-not $original.ContainsKey($key)) {
                $original[$key] = [Environment]::GetEnvironmentVariable($key)
            }
            [Environment]::SetEnvironmentVariable($key, $entry.Substring($cut + 1))
        }
        & $Run
    } finally {
        foreach ($key in $original.Keys) {
            if ($null -eq $original[$key]) {
                Remove-Item -LiteralPath ('Env:\' + $key) -ErrorAction SilentlyContinue
            } else {
                [Environment]::SetEnvironmentVariable($key, $original[$key])
            }
        }
    }
}
