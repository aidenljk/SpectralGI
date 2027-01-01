<#
.SYNOPSIS
    Exercise the offline GPU programs for one captured shot before a longer job.
.EXAMPLE
    .\tools\qa\Warm-Photo.ps1 .\coast.sgscene -Verify
.DESCRIPTION
    Runs a one-pass pinhole camera with the capture's graphics stages and
    aspect ratio. -Verify repeats the same probe in a separate Java process.
    Times include startup, loading the scene, program compilation if needed,
    the tiny render and file output. This does not set or erase a cache.
#>
[CmdletBinding(SupportsShouldProcess)]
param(
    [Parameter(Position=0,Mandatory)][string]$Scene,
    [ValidateSet('adaptive','unbiased','path','branched','bdpt','vcm','ppm','sppm','mlt')]
    [string]$Integrator = 'adaptive',
    [string]$Pack,
    [ValidatePattern('^[1-9][0-9]{0,4}[xX][1-9][0-9]{0,4}$')][string]$Frame,
    [switch]$Verify,
    [string]$Output = '.',
    [string]$Java = 'java',
    [string]$Jar
)
$ErrorActionPreference='Stop'
if (-not $Jar) {
    $Jar = Join-Path $PSScriptRoot '..\..\build\libs\spectralgi-0.6.0.jar'
    if (-not (Test-Path -LiteralPath $Jar -PathType Leaf)) {
        $Jar = Join-Path $PSScriptRoot '..\mod\spectralgi-0.6.0.jar'
    }
}
$exe = (Get-Command -Name $Java -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
$Jar = (Get-Item -LiteralPath $Jar -ErrorAction Stop).FullName
$Scene = (Get-Item -LiteralPath $Scene -ErrorAction Stop).FullName
$Integrator = $Integrator.ToLowerInvariant()
$base = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Output)
$opts = @()
if ($Pack) {
    if ($Pack -eq 'none') { $Pack = 'none' }
    else { $Pack = (Get-Item -LiteralPath $Pack -ErrorAction Stop).FullName }
    $opts = @('--pack',$Pack)
}
if (-not $PSCmdlet.ShouldProcess($base,"Probe offline $Integrator for $Scene")) { return }
$main = @('--enable-native-access=ALL-UNNAMED','-cp',$Jar,'dev.spectralgi.Headless')
if (-not $Frame) {
    $inspection = & $exe @main inspect $Scene
    if ($LASTEXITCODE -or ($inspection -join [Environment]::NewLine) -notmatch '(?m)^([0-9]+x[0-9]+), ') {
        throw 'Could not read the captured aspect ratio. Try -Frame 1920x1080.'
    }
    $Frame = $Matches[1]
}
$w,$h = $Frame.ToLowerInvariant().Split('x')
$scale = 192.0 / [Math]::Max([int]$w,[int]$h)
$size = '{0}x{1}' -f [Math]::Max(1,[int]($scale*[int]$w)),[Math]::Max(1,[int]($scale*[int]$h))
$run = 'warm-' + [Guid]::NewGuid().ToString('N').Substring(0,12)
$first = $null
[void][IO.Directory]::CreateDirectory($base)
Push-Location -LiteralPath $base
try {
    for ($pass=1; $pass -le (1+[int]$Verify.IsPresent); ++$pass) {
        $name = "$run-$pass"
        Write-Host "Probe $pass, $Integrator, $size. A first compile can take several minutes."
        $command = $main + @('photo',$Scene,$name,'--size',$size,'--samples','1','--integrator',$Integrator,
                '--device','gpu','--denoiser','none','--output','png','--exposure','captured') + $opts
        $watch = [Diagnostics.Stopwatch]::StartNew()
        & $exe @command | Out-Host
        $watch.Stop()
        if ($LASTEXITCODE) { throw "Offline probe failed with exit code $LASTEXITCODE" }
        $dir = Join-Path $base "spectralgi\renders\$name"
        $report = @{}
        foreach ($line in (Get-Content -LiteralPath (Join-Path $dir 'render.txt') -Encoding UTF8)) {
            if ($line -match '^([^=]+)=(.*)$') { $report[$Matches[1]]=$Matches[2] }
        }
        $family = if ($Integrator -eq 'unbiased') { 'adaptive' } else { $Integrator }
        $png = Get-Item -LiteralPath (Join-Path $dir 'final.png')
        if ($report.resolution -ne $size -or $report.gpu_used -ne 'true' -or $report.cpu_used -ne 'false' -or
            $report.integrator -notlike "$family*" -or $report.error_invalid_pixels -ne '0' -or
            ([int]$report.gpu_iterations + [int]$report.gpu_samples_per_pixel) -ne 1 -or
            $png.Length -le 0 -or $png.Length -ne [long]$report['bytes.final.png']) {
            throw "Unexpected probe output. Inspect $dir\render.txt"
        }
        if ($first -and ($first.integrator -ne $report.integrator -or $first.graphics_stages -ne $report.graphics_stages -or
                         $first.graphics_sha256 -ne $report.graphics_sha256)) {
            throw "The integrator or graphics program changed between probes. Inspect $dir\render.txt"
        }
        $first=$report
        [pscustomobject]@{
            Probe=$pass; Seconds=[Math]::Round($watch.Elapsed.TotalSeconds,3); Size=$size
            Integrator=$report.integrator; GraphicsStages=$report.graphics_stages
            Report=(Join-Path $dir 'render.txt')
        }
    }
} finally {
    Pop-Location
}
