<#
.SYNOPSIS
    Convert existing SpectralGI colour layers to nonnegative, scene-linear RGB.
.EXAMPLE
    .\tools\Convert-LinearRgb.ps1 -InputFile beauty.exr,denoised.exr -Format npy
.EXAMPLE
    Get-ChildItem .\renders -Recurse -File -Filter beauty.exr | .\tools\Convert-LinearRgb.ps1
.DESCRIPTION
    Input must be a SpectralGI float32 RGB scanline EXR. Use colour images only.
    The default output is next to each input. Existing destinations and duplicate
    names are rejected before conversion. A decoder failure stops the batch.
    Each successful file is retained. Use -WhatIf to preview the planned names.
#>
[CmdletBinding(SupportsShouldProcess)]
param(
    [Parameter(Mandatory, Position=0, ValueFromPipeline, ValueFromPipelineByPropertyName)]
    [Alias('FullName')]
    [string[]]$InputFile,
    [ValidateSet('exr','pfm','npy')][string]$Format = 'exr',
    [string]$OutDirectory,
    [string]$Jar,
    [string]$Java = 'java'
)
begin {
    $ErrorActionPreference = 'Stop'
    $root = Split-Path $PSScriptRoot
    if (-not $Jar) {
        foreach ($relative in 'mod', 'build\libs') {
            $base = Join-Path $root $relative
            if (-not (Test-Path -LiteralPath $base -PathType Container)) { continue }
            $jars = @(Get-ChildItem -LiteralPath $base -Filter 'spectralgi-*.jar' -File |
                Where-Object { $_.Name -notmatch '-(sources|javadoc|dev-shadow)\.jar$' })
            $metadata = Join-Path $root 'src\main\resources\fabric.mod.json'
            if ($jars.Count -gt 1 -and (Test-Path -LiteralPath $metadata -PathType Leaf)) {
                $version = (Get-Content -LiteralPath $metadata -Raw -Encoding UTF8 | ConvertFrom-Json).version
                $current = @($jars | Where-Object { $_.Name -eq "spectralgi-$version.jar" })
                if ($current.Count -eq 1) { $jars = $current }
            }
            if ($jars.Count -gt 1) { throw "Several builds in $base. Select one with -Jar." }
            if ($jars.Count -eq 1) { $Jar = $jars[0].FullName; break }
        }
    }
    if (-not $Jar -or -not (Test-Path -LiteralPath $Jar -PathType Leaf)) {
        throw 'Select the SpectralGI mod with -Jar.'
    }
    $Jar = (Get-Item -LiteralPath $Jar).FullName
    if ($OutDirectory) {
        $OutDirectory = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutDirectory)
        if ((Test-Path -LiteralPath $OutDirectory) -and -not (Test-Path -LiteralPath $OutDirectory -PathType Container)) {
            throw "Expected output directory at $OutDirectory"
        }
    }
    $Format = $Format.ToLowerInvariant()
    $plans = [System.Collections.Generic.List[object]]::new()
    $targets = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
}
process {
    foreach ($name in $InputFile) {
        $file = Get-Item -LiteralPath $name
        if ($file -isnot [IO.FileInfo] -or $file.Extension -ne '.exr') {
            throw "Expected a SpectralGI EXR file at $name"
        }
        $dir = if ($OutDirectory) { $OutDirectory } else { $file.DirectoryName }
        $out = Join-Path $dir ($file.BaseName + '-rgb.' + $Format)
        if (-not $targets.Add($out)) { throw "Repeated destination $out" }
        if (Test-Path -LiteralPath $out) { throw "Output already exists $out" }
        $plans.Add([PSCustomObject]@{Source=$file.FullName; Destination=$out})
    }
}
end {
    foreach ($plan in $plans) {
        if ($PSCmdlet.ShouldProcess($plan.Destination, "Convert $($plan.Source)")) {
            if ($OutDirectory) { [void][IO.Directory]::CreateDirectory($OutDirectory) }
            & $Java -Xmx64m -cp $Jar dev.spectralgi.Headless rgb $plan.Source $plan.Destination | Out-Null
            if ($LASTEXITCODE -or -not (Test-Path -LiteralPath $plan.Destination -PathType Leaf)) {
                throw "Failed to convert $($plan.Source), Java exit $LASTEXITCODE"
            }
            $plan
        }
    }
}