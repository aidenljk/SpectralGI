# Renders behind the figures of 'How Light Travels' (tools/film/tech.py reads them from -Out):
#   conv-N                 plain path tracing after N samples per pixel, raw (the convergence series)
#   recon-<size>-<off|on>-<n>, reconnection.log
#                          wavelength reconnection off / on at equal time (60 s), Adaptive, no denoiser, at 640 x 360
#                          and 1280 x 720, twice each with the order reversed and another seed the second time
# figures.ps1 -Out <dir> -Jar <spectralgi jar> -Scene <snapshot for the series> -Water <snapshot seen from above water>
#             -Job <Adaptive job file, e.g. the one of the stills>
# Run it on an idle machine: the comparison is at equal time. A render that exists is not repeated.
param([Parameter(Mandatory)][string]$Out, [Parameter(Mandatory)][string]$Jar, [Parameter(Mandatory)][string]$Scene,
      [Parameter(Mandatory)][string]$Water, [Parameter(Mandatory)][string]$Job)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\..\Env.ps1')
$java = if ($SgiJdk) { Join-Path $SgiJdk 'bin\java.exe' } else { 'java' }
$promo = Join-Path $SgiRepo 'tools\promo'
New-Item -ItemType Directory -Force $Out | Out-Null
Set-Location $Out
$settings = Get-Content $Job
[IO.File]::WriteAllLines("$Out\adaptive.job", $settings)
[IO.File]::WriteAllLines("$Out\adaptive-s2.job", ($settings -replace '^seed=.*$', 'seed=2'))
[IO.File]::WriteAllLines("$Out\pt.job", ($settings -replace '^mode=.*$', 'mode=MANUAL' -replace '^integrator=.*$', 'integrator=PATH' -replace '^manifold=.*$', 'manifold=false'))
$ErrorActionPreference = 'Continue'

function Render([string]$id, [string]$job, [string]$scene, [int]$seconds, [int]$w, [int]$h, [string[]]$props, [string]$log) {
    if (Test-Path "spectralgi\renders\$id\final.png") { return }
    & $java --enable-native-access=ALL-UNNAMED '-Ddenoiser=NONE' @props -cp "$Jar;$promo" "$promo\PromoRender.java" $job $scene $id $seconds $w $h 2>&1 |
        Select-String -Pattern 'PROMO RENDER|Exception|Error|reconnected' |
        ForEach-Object { $l = $_.Line; if ($l.Length -gt 200) { $l.Substring(0, 200) } else { $l } } | Out-File -Append -Encoding utf8 $log
}

foreach ($n in 1, 4, 16, 64, 256, 1024) { Render "conv-$n" 'pt.job' $Scene 3600 1280 720 @("-Dsamples=$n") 'figures.log' }

function Reconnection([string]$size, [int]$w, [int]$h, [string]$mode, [int]$n) {
    $id = "recon-$size-$(if ($mode -eq '1') { 'on' } else { 'off' })-$n"
    $job = if ($n -eq 1) { 'adaptive.job' } else { 'adaptive-s2.job' }
    $env:SPECTRALGI_RECONNECT = $mode
    "$(Get-Date -Format 'HH:mm:ss') $id start (reconnect $mode, $job, ${w}x$h)" | Out-File -Append -Encoding utf8 reconnection.log
    Render $id $job $Water 60 $w $h @() 'reconnection.log'
}
Reconnection '360' 640 360 '0' 1
Reconnection '360' 640 360 '1' 1
Reconnection '720' 1280 720 '1' 1
Reconnection '720' 1280 720 '0' 1
Reconnection '720' 1280 720 '0' 2
Reconnection '720' 1280 720 '1' 2
Reconnection '360' 640 360 '1' 2
Reconnection '360' 640 360 '0' 2
Remove-Item Env:SPECTRALGI_RECONNECT
