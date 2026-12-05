param([string]$Log = 'run-all.log', [int]$Seconds = 1800, [string]$Only = '', [switch]$PostOnly)
# Promo 3 = the final promo set (promo2's five stills) again with the current offline renderer, 30 min each, plus each
# still through two installed shader packs (BSL, Complementary) - the SAME render's denoised image through SpectralGI's
# offline pack post-process (ShaderPost.processImage, as final-post.png), so only the pack differs.
# Nothing in promo2 is touched. Outputs: final\<id>.png, final\<id>-bsl.png, final\<id>-complementary.png,
# final\<id>-rtx.png (RTX OFF / ON), final\<id>-packs.png (side by side), raw data in spectralgi\renders\<id>\.
$ErrorActionPreference = 'Continue'
Set-Location $PSScriptRoot
$root = 'C:\Users\ROG\Documents\Codex\2026-11-21\rtx'
$p2 = "$root\work\promo2"
$java = 'C:\Program Files\Java\jdk-25.0.5.0.3\bin\java.exe'
function Write-Log([string]$s) { "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $s" | Out-File -Append -Encoding utf8 $Log }
New-Item -ItemType Directory -Force final | Out-Null
$packs = @('BSL_v10.1.8.zip', 'ComplementaryReimagined_r5.10.zip')
$shots = @(
    @{ id = 'coast-113400';   job = "$p2\photo.job";  scene = "$root\work\promo\capture2\coast-113400.sgscene"; off = "$root\work\promo\capture2\coast-113400-off.png"; ev = 1.0 },
    @{ id = 'cherry-grove';   job = "$p2\photo.job";  scene = "$p2\capture3\cherry.sgscene";  off = "$p2\capture3\cherry-off.png"; ev = 1.0 },
    @{ id = 'forest-lake';    job = "$p2\photo.job";  scene = "$p2\capture4\lake2.sgscene";   off = "$p2\capture4\lake2-off.png"; ev = 1.0 },
    @{ id = 'aquarium-cat';   job = "$p2\photo.job";  scene = "$p2\capture10\aqua.sgscene";   off = "$p2\capture10\aqua-off.png"; ev = 1.4 },
    @{ id = 'lantern-cellar'; job = "$p2\cellar.job"; scene = "$p2\capture7\cellar.sgscene";  off = "$p2\capture7\cellar-off.png"; ev = 0.5 })
$min = [int]($Seconds / 60)
$caption = 'SpectralGI  ' + [char]0x00B7 + '  spectral path tracing  ' + [char]0x00B7 + "  $min min"

# the current offline renderer = the deployed jar (AGENTS.md 2026-12-05 later: test-tiers.jar = build/libs = mods)
if (-not $PostOnly) {
    Copy-Item "$root\work\diag\test-tiers.jar" render.jar -Force
    Copy-Item "$p2\SnapExposure.java" . -Force
    Write-Log "render.jar = work\diag\test-tiers.jar SHA-256 $((Get-FileHash render.jar -Algorithm SHA256).Hash)"
}
$post = @()
foreach ($s in $shots) {
    if ($Only -and $s.id -notmatch $Only) { continue }
    $dirR = "spectralgi\renders\$($s.id)"
    if (-not $PostOnly) {
        Write-Log "=== $($s.id) start ($Seconds s)"
        & $java --enable-native-access=ALL-UNNAMED -cp "render.jar;$root\work\promo" "$root\work\promo\PromoRender.java" $s.job $s.scene $s.id $Seconds 1280 720 2>&1 |
            Select-String -Pattern 'PROMO RENDER|Exception|Error' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 220) { $l.Substring(0, 220) } else { $l } } |
            Out-File -Append -Encoding utf8 $Log
    }
    $e = [double](& $java -cp render.jar SnapExposure.java $s.scene 2>$null | Select-Object -Last 1).Split(' ')[-1]
    $ee = $e * $s.ev
    $on = "$dirR\final.png"
    if ($s.ev -ne 1.0 -and (Test-Path "$dirR\denoised.exr")) {
        & $java "$root\work\diag\ExrView.java" 1280 720 "$dirR\denoised.exr" "$dirR\final-dark.png" ([string]$ee) 2>&1 | Out-Null
        if (Test-Path "$dirR\final-dark.png") { $on = "$dirR\final-dark.png"; Write-Log "exposure x$($s.ev) of $e" }
    }
    if (Test-Path $on) {
        Copy-Item $on "final\$($s.id).png" -Force
        if (-not $PostOnly) {
            & $java "$root\work\promo\Composite.java" $s.off $on "final\$($s.id)-rtx.png" 'RTX OFF' 'RTX ON' $caption 2>&1 | ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
        }
        if (Test-Path "$dirR\denoised.exr") { $post += "$PSScriptRoot\$dirR\denoised.exr|1280|720|$([string]::Format([cultureinfo]::InvariantCulture, '{0}', $ee))|$PSScriptRoot\final\$($s.id)" }
    } else { Write-Log "no final image for $($s.id)" }
    if (Test-Path "$dirR\render.txt") { Copy-Item "$dirR\render.txt" "final\$($s.id)-render.txt" -Force }
    Write-Log "=== $($s.id) done"
}

# shader packs: a throw-away game directory (mods: the same SpectralGI jar + the promo-post tool; the two packs),
# started at the title screen; the tool post-processes every denoised image with both packs and quits.
if ($post.Count -gt 0) {
    Write-Log "=== shader packs start ($($post.Count) images x $($packs.Count) packs)"
    $game = "$PSScriptRoot\game"
    New-Item -ItemType Directory -Force "$game\mods", "$game\shaderpacks" | Out-Null
    Copy-Item render.jar "$game\mods\spectralgi-1.0.0.jar" -Force
    Copy-Item promo-post.jar "$game\mods\promo-post.jar" -Force
    foreach ($p in $packs) { Copy-Item "$root\work\qa-review3\game\shaderpacks\$p" "$game\shaderpacks\$p" -Force }
    if (-not (Test-Path "$game\options.txt")) { Copy-Item "$root\work\qa-review3\game\options.txt" "$game\options.txt" -Force }
    $list = "$PSScriptRoot\post-list.txt"
    [IO.File]::WriteAllLines($list, $post, [Text.UTF8Encoding]::new($false))
    if (Test-Path "$list.log") { Remove-Item "$list.log" -Force }
    $jvm = "'-Dpromo.post=$list','-Dpromo.packs=$($packs -join ',')'"
    Push-Location "$root\outputs\Spectral-1.21.1"
    powershell -NoProfile -ExecutionPolicy Bypass -Command "& .\Launch.ps1 -Menu -GameDirectory '$game' -JvmOption @($jvm)" *> "$PSScriptRoot\game-post.log"
    Pop-Location
    if (Test-Path "$list.log") { Get-Content "$list.log" | Out-File -Append -Encoding utf8 $Log } else { Write-Log 'shader pack tool wrote no log (see game-post.log)' }
    foreach ($s in $shots) {
        if ($Only -and $s.id -notmatch $Only) { continue }
        $b = "final\$($s.id)"
        & $java Sheet3.java "$b-packs.png" $s.id "$b.png" 'SpectralGI' "$b-bsl.png" 'BSL v10.1.8' "$b-complementary.png" 'Complementary r5.10' 2>&1 | ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
    }
    Write-Log '=== shader packs done'
}
Write-Log '=== all done'
