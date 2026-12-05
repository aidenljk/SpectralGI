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
# Puts a build of the mod into a game directory's mods folder as the only SpectralGI jar there.
function Install-SgiJar([string]$Jar, [string]$Game) {
    $mods = Join-Path $Game 'mods'
    New-Item -ItemType Directory -Force $mods | Out-Null
    Get-ChildItem -LiteralPath $mods -Filter 'spectralgi-*.jar' | Remove-Item -Force
    Copy-Item -LiteralPath $Jar (Join-Path $mods "spectralgi-$SgiVersion.jar") -Force
}
function Assert-SgiQaGame {
    if (-not $SgiQaGame -or -not (Test-Path -LiteralPath $SgiQaGame)) {
        throw 'Set qaGame in local.properties to a throw-away copy of a game directory (never your real saves).'
    }
}
