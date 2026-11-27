param([string]$Log)
# Waits for each promo photo's final.png and writes final/<shot>.png + final/<shot>-rtx.png (RTX OFF | RTX ON split).
Set-Location $PSScriptRoot
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
New-Item -ItemType Directory -Force final | Out-Null
$shots = @('overview-sunset', 'underwater-noon', 'glass-afternoon', 'overview-night', 'coast-113400')
foreach ($s in $shots) {
    $on = "spectralgi\renders\$s\final.png"
    $deadline = (Get-Date).AddHours(3)
    while (-not (Test-Path "spectralgi\renders\$s\render.txt") -and (Get-Date) -lt $deadline) { Start-Sleep 20 }
    Start-Sleep 5
    if (-not (Test-Path $on)) { "${s}: no final.png" | Out-File -Append -Encoding utf8 $Log; continue }
    Copy-Item $on "final\$s.png" -Force
    & $java Composite.java "capture2\$s-off.png" $on "final\$s-rtx.png" 'RTX OFF' 'RTX ON' ([string][char]0x0053 + 'pectralGI  ' + [char]0x00B7 + '  spectral path tracing  ' + [char]0x00B7 + '  18 min') 2>&1 |
        ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
}
"composites done $(Get-Date -Format HH:mm:ss)" | Out-File -Append -Encoding utf8 $Log
