param([Parameter(Mandatory = $true)][string]$Shot, [int]$Seconds = 15, [int]$Width = 640, [int]$Height = 360, [string]$Jar = '')
# Preview stills of a showcase shot (start / middle / end of its camera track): the shot's job settings, OIDN, headless.
# Needs `Showcase.java build <scene>` first. Output: <data>\scenes\showcase\<shot>\preview\tNN.png and sheet.png.
$ErrorActionPreference = 'Continue'
. (Join-Path $PSScriptRoot '..\..\Env.ps1')
if (-not $Jar) { $Jar = $SgiJar }
$dir = Join-Path $SgiData "scenes\showcase\$Shot"
$work = Join-Path $dir 'preview'
New-Item -ItemType Directory -Force $work | Out-Null
Push-Location $work
$promo = Join-Path $PSScriptRoot '..'
$pngs = @()
foreach ($still in Get-ChildItem (Join-Path $dir 'stills') -Filter 't*.sgscene' | Sort-Object Name) {
    $id = "$Shot-$($still.BaseName)"
    & $SgiJava --enable-native-access=ALL-UNNAMED -cp "$Jar;$promo" (Join-Path $promo 'PromoRender.java') (Join-Path $dir 'shot.job') $still.FullName $id $Seconds $Width $Height 2>&1 |
        Select-String 'PROMO RENDER|Exception|Error' | ForEach-Object { $_.Line }
    $png = Join-Path $work "$($still.BaseName).png"
    Copy-Item -LiteralPath "spectralgi\renders\$id\final.png" $png -Force -ErrorAction SilentlyContinue
    $pngs += $png
}
& $SgiJava (Join-Path $PSScriptRoot 'Sheet.java') (Join-Path $work 'sheet.png') @pngs
Pop-Location
