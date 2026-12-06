param([Parameter(Mandatory = $true)][string[]]$Shot, [switch]$Preview, [int]$Seconds = 0, [int]$Width = 0, [int]$Height = 0,
      [int]$Fps = 24, [string]$Jar = '', [double]$Scale = 1.0)
# Renders showcase shots (built by `Showcase.java build`) as Ray Reconstruction (DLAA) clips with render-rr.ps1:
#   -Preview: a motion check, 640x360 at 1 s per frame (about 4 min for 8 s of track); -Seconds n there shows
#             how the final frames will look at 16 n s per frame;
#   default:  the final clip, 2560x1440 at the shot's frame-seconds.txt (set per scene in Scenes.java: 16..64 s per
#             frame, i.e. 6.4..26 min per second of track at 24 fps); -Seconds overrides it.
# -Shot all: every built shot. Each shot uses its own shot.job and track.txt; frames are resumable (an interrupted render continues).
# Output: <data>\promo\showcase\<shot>[-preview]\ (raw frames, rr\ PNGs, <shot>-<W>x<H>.mp4).
$ErrorActionPreference = 'Continue'
. (Join-Path $PSScriptRoot '..\..\Env.ps1')
if ($Preview) { if (-not $Seconds) { $Seconds = 1 }; if (-not $Width) { $Width = 640 }; if (-not $Height) { $Height = 360 } }
else { if (-not $Width) { $Width = 2560 }; if (-not $Height) { $Height = 1440 } }
$list = @($Shot | ForEach-Object { $_ -split ',' } | Where-Object { $_ })      # -File passes 'a,b' as one string
if ($list -contains 'all') { $list = @(Get-ChildItem (Join-Path $SgiData 'scenes\showcase') -Directory | Where-Object { Test-Path (Join-Path $_.FullName 'track.txt') } | ForEach-Object { $_.Name }) }
foreach ($s in $list) {
    $dir = Join-Path $SgiData "scenes\showcase\$s"
    $track = Join-Path $dir 'track.txt'
    if (-not (Test-Path $track)) { Write-Host "no shot $s (run Showcase.java build first)"; continue }
    $last = (Get-Content $track | Where-Object { $_ -match '^\s*[0-9]' } | Select-Object -Last 1).Trim().Split(' ')[0]
    $frames = [int][math]::Floor([double]::Parse($last, [Globalization.CultureInfo]::InvariantCulture) * $Fps) + 1
    $sec = $Seconds
    if (-not $sec) { $f = Join-Path $dir 'frame-seconds.txt'; $sec = if (Test-Path $f) { [int](Get-Content $f -First 1) } else { 8 } }
    $id = if ($Preview) { "$s-preview" } else { $s }
    $out = Join-Path $SgiData "promo\showcase\$id"
    Write-Host "$s : $frames frames, ${Width}x$Height, $sec s per frame -> $out"
    $p = @{ Recording = "showcase\$s"; Track = $track; Job = (Join-Path $dir 'shot.job'); Id = $id; Out = $out; Seconds = $sec;
               Frames = $frames; Width = $Width; Height = $Height; Fps = $Fps; Scale = $Scale }
    if ($Jar) { $p.Jar = $Jar }
    & (Join-Path $PSScriptRoot '..\render-rr.ps1') @p
    Get-Content (Join-Path $out 'render-rr.log') -Tail 3
}
