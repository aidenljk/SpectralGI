# Overview of the promo-2 composites (final\*-rtx.png) in a 2-column sheet, 960x540 per tile.
Add-Type -AssemblyName System.Drawing
Set-Location $PSScriptRoot
$names = 'coast-113400', 'cherry-grove', 'forest-lake', 'aquarium-cat', 'lantern-cellar'
$w = 960; $h = 540; $cols = 2; $rows = [math]::Ceiling($names.Count / $cols)
$sheet = New-Object System.Drawing.Bitmap ($w * $cols), ($h * $rows)
$g = [System.Drawing.Graphics]::FromImage($sheet)
$g.InterpolationMode = 'HighQualityBicubic'
$g.Clear([System.Drawing.Color]::FromArgb(16, 16, 18))
for ($i = 0; $i -lt $names.Count; $i++) {
    $p = "final\$($names[$i])-rtx.png"
    if (-not (Test-Path $p)) { continue }
    $img = [System.Drawing.Image]::FromFile((Resolve-Path $p))
    $g.DrawImage($img, ($i % $cols) * $w, [math]::Floor($i / $cols) * $h, $w, $h)
    $img.Dispose()
}
$sheet.Save("$PSScriptRoot\final\rtx-on-off-sheet.png", [System.Drawing.Imaging.ImageFormat]::Png)
$g.Dispose(); $sheet.Dispose()
'sheet written'
