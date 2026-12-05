param([string]$Set = 'promo3', [string]$Out = '', [int]$Seconds = 1800, [string]$Only = '', [switch]$PostOnly,
      [int]$Width = 1280, [int]$Height = 720, [string]$Jar = '', [string[]]$Packs = @('BSL_v10.1.8.zip', 'ComplementaryReimagined_r5.10.zip'))
# Renders a set of promo stills (tools/promo/sets/<Set>.txt) with the offline renderer and passes each denoised image
# through shader packs with SpectralGI's offline pack post-process, so only the pack differs between the variants.
# Outputs in <Out> (default <data>\promo\<Set>):
#   final\<id>.png                 the render (exposure factor applied)
#   final\<id>-rtx.png             RTX OFF / RTX ON split against the vanilla screenshot
#   final\<id>-<pack>.png          the same render through each pack; final\<id>-packs.png side by side
#   final\<id>-render.txt          the render manifest
#   spectralgi\renders\<id>\       raw data (beauty / albedo / normal / denoised EXR)
# -Only <regex> limits the ids; -PostOnly skips rendering and redoes the composites and pack images.
# The packs are read from <deps>\shaderpacks (third-party files, not part of this repository).
$ErrorActionPreference = 'Continue'
. (Join-Path $PSScriptRoot '..\Env.ps1')
if (-not $Jar) { $Jar = $SgiJar }
if (-not $SgiData) { throw 'Set data in local.properties (scene snapshots live in <data>\scenes).' }
if (-not $Out) { $Out = Join-Path $SgiData "promo\$Set" }
$scenes = Join-Path $SgiData 'scenes'
New-Item -ItemType Directory -Force $Out, (Join-Path $Out 'final') | Out-Null
Set-Location $Out
$Log = Join-Path $Out 'run.log'
function Write-Log([string]$s) { "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $s" | Out-File -Append -Encoding utf8 $Log }
$shots = @()
foreach ($line in Get-Content (Join-Path $PSScriptRoot "sets\$Set.txt")) {
    if (-not $line.Trim() -or $line.StartsWith('#')) { continue }
    $f = $line.Split('|')
    $shots += @{ id = $f[0]; job = (Join-Path $PSScriptRoot "jobs\$($f[1])"); scene = (Join-Path $scenes $f[2]); off = (Join-Path $scenes $f[3])
                 ev = [double]::Parse($f[4], [cultureinfo]::InvariantCulture) }
}
$min = [int]($Seconds / 60)
$caption = 'SpectralGI  ' + [char]0x00B7 + '  spectral path tracing  ' + [char]0x00B7 + "  $min min"
Write-Log "jar $Jar SHA-256 $((Get-FileHash $Jar -Algorithm SHA256).Hash)"
$post = @()
foreach ($s in $shots) {
    if ($Only -and $s.id -notmatch $Only) { continue }
    $dirR = "spectralgi\renders\$($s.id)"
    if (-not $PostOnly) {
        Write-Log "=== $($s.id) start ($Seconds s)"
        & $SgiJava --enable-native-access=ALL-UNNAMED -cp "$Jar;$PSScriptRoot" "$PSScriptRoot\PromoRender.java" $s.job $s.scene $s.id $Seconds $Width $Height 2>&1 |
            Select-String -Pattern 'PROMO RENDER|Exception|Error' | ForEach-Object { $l = $_.Line; if ($l.Length -gt 220) { $l.Substring(0, 220) } else { $l } } |
            Out-File -Append -Encoding utf8 $Log
    }
    $e = [double]::Parse((& $SgiJava -cp $Jar "$PSScriptRoot\SnapExposure.java" $s.scene 2>$null | Select-Object -Last 1).Split(' ')[-1], [cultureinfo]::InvariantCulture)
    $ee = $e * $s.ev
    $eeText = [string]::Format([cultureinfo]::InvariantCulture, '{0}', $ee)
    $on = "$dirR\final.png"
    if ($s.ev -ne 1.0 -and (Test-Path "$dirR\denoised.exr")) {
        & $SgiJava "$SgiRepo\tests\ExrView.java" $Width $Height "$dirR\denoised.exr" "$dirR\final-exposed.png" $eeText 2>&1 | Out-Null
        if (Test-Path "$dirR\final-exposed.png") { $on = "$dirR\final-exposed.png"; Write-Log "exposure x$($s.ev) of $e" }
    }
    if (Test-Path $on) {
        Copy-Item $on "final\$($s.id).png" -Force
        if (Test-Path $s.off) {
            & $SgiJava "$PSScriptRoot\Composite.java" $s.off $on "final\$($s.id)-rtx.png" 'RTX OFF' 'RTX ON' $caption 2>&1 | ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
        }
        if (Test-Path "$dirR\denoised.exr") { $post += "$Out\$dirR\denoised.exr|$Width|$Height|$eeText|$Out\final\$($s.id)|$($s.scene)" }
    } else { Write-Log "no final image for $($s.id)" }
    if (Test-Path "$dirR\render.txt") { Copy-Item "$dirR\render.txt" "final\$($s.id)-render.txt" -Force }
    Write-Log "=== $($s.id) done"
}

# Shader packs: a throw-away game directory (mods: the SpectralGI jar and the pack-post tool mod; the packs), started
# at the title screen; the tool post-processes every denoised image with every pack and quits.
$have = @($Packs | Where-Object { Test-Path (Join-Path $SgiDeps "shaderpacks\$_") })
if ($post.Count -gt 0 -and $have.Count -gt 0) {
    Write-Log "=== shader packs start ($($post.Count) images x $($have.Count) packs)"
    $game = Join-Path $Out 'game'
    $toolDir = Join-Path $Out 'pack-post'
    New-Item -ItemType Directory -Force "$game\mods", "$game\shaderpacks", "$toolDir\promo" | Out-Null
    $loader = Get-ChildItem (Join-Path $SgiInstance 'runtime\libraries\net\fabricmc\fabric-loader') -Recurse -Filter 'fabric-loader-*.jar' | Select-Object -First 1
    $javac = Join-Path (Split-Path $SgiJava) 'javac.exe'; $jarTool = Join-Path (Split-Path $SgiJava) 'jar.exe'
    & $javac --release 21 -proc:none -cp $loader.FullName -d $toolDir "$PSScriptRoot\PackPost.java" 2>&1 | ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
    Copy-Item "$PSScriptRoot\pack-post.mod.json" "$toolDir\fabric.mod.json" -Force
    & $jarTool --create --file "$game\mods\promo-post.jar" -C $toolDir fabric.mod.json -C $toolDir promo 2>&1 | ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
    Copy-Item $Jar "$game\mods\spectralgi-1.0.0.jar" -Force
    foreach ($p in $have) { Copy-Item (Join-Path $SgiDeps "shaderpacks\$p") "$game\shaderpacks\$p" -Force }
    $list = Join-Path $Out 'post-list.txt'
    [IO.File]::WriteAllLines($list, [string[]]$post, [Text.UTF8Encoding]::new($false))
    if (Test-Path "$list.log") { Remove-Item "$list.log" -Force }
    $jvm = "'-Dpromo.post=$list','-Dpromo.packs=$($have -join ',')'"
    powershell -NoProfile -ExecutionPolicy Bypass -Command "& '$SgiRepo\tools\instance\Launch.ps1' -Menu -GameDirectory '$game' -JvmOption @($jvm)" *> (Join-Path $Out 'game-post.log')
    if (Test-Path "$list.log") { Get-Content "$list.log" | Out-File -Append -Encoding utf8 $Log } else { Write-Log 'shader pack tool wrote no log (see game-post.log)' }
    foreach ($s in $shots) {
        if ($Only -and $s.id -notmatch $Only) { continue }
        $b = "final\$($s.id)"
        $sheet = @("$b-packs.png", $s.id, "$b.png", 'SpectralGI')
        foreach ($p in $have) { $name = $p -replace '\.zip$', ''; $id = if ($p -like 'BSL*') { 'bsl' } elseif ($p -like 'Complementary*') { 'complementary' } else { ($name.ToLowerInvariant() -replace '[^a-z0-9]+', '-') }; $sheet += @("$b-$id.png", ($name -replace '_', ' ')) }
        & $SgiJava "$PSScriptRoot\Sheet3.java" @sheet 2>&1 | ForEach-Object { "$_" } | Out-File -Append -Encoding utf8 $Log
    }
    Write-Log '=== shader packs done'
}
Write-Log '=== all done'
