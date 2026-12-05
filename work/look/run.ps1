param([string[]]$Runs = @('on','off'), [string]$Shots = 'shots.txt', [string]$Jar = '', [switch]$Full, [string]$Extra = '')
$root = 'C:\Users\ROG\Documents\Codex\2026-11-21\rtx'
$copy = "$root\work\qa-review3\game"
if (-not $Jar) { $Jar = "$root\outputs\SpectralGI\build\libs\spectralgi-1.0.0.jar" }; Copy-Item $Jar "$copy\mods\spectralgi-1.0.0.jar" -Force
Set-Location "$root\outputs\Spectral-1.21.1"
$env:SPECTRALGI_EXPOSURE_LOG = '1'
foreach ($id in $Runs) {
    $cap = "$PSScriptRoot\$id"
    if (Test-Path $cap) { Remove-Item -Recurse -Force $cap }
    $look = if ($id -like 'off*') { 'false' } else { 'true' }
    $jvm = "'-Dspectralgi.qaPromo=$PSScriptRoot\$Shots','-Dspectralgi.qaPromoScout=$(-not $Full)','-Dspectralgi.qaDir=$cap','-Dspectralgi.lightLook=$look'$Extra"
    powershell -NoProfile -ExecutionPolicy Bypass -Command "& .\Launch.ps1 -World coast -Width 2560 -Height 1600 -GameDirectory '$copy' -JvmOption @($jvm)" *> "$cap.log"
    "$id done"
}


