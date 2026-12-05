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
$SgiJar = Join-Path $SgiRepo 'build\libs\spectralgi-1.0.0.jar'
function Assert-SgiQaGame {
    if (-not $SgiQaGame -or -not (Test-Path -LiteralPath $SgiQaGame)) {
        throw 'Set qaGame in local.properties to a throw-away copy of a game directory (never your real saves).'
    }
}
