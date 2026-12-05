# Builds native/ngxbridge.dll (DLSS Ray Reconstruction bridge) with a portable MSVC toolchain and copies it,
# together with NVIDIA's nvngx_dlssd.dll, into the mod's native resources.
param(
    [string]$Msvc,       # portable MSVC with setup_x64.bat (default: <deps>\msvc)
    [string]$Dlss,       # DLSS SDK 310.9.16: DLSS 4.5 Ray Reconstruction, preset F (default: <deps>\sdk\dlss-310.9.16)
    [string]$CudaRoot    # CUDA headers and cuda.lib (default: <deps>\sdk\cuda)
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Env.ps1')
if (!$Msvc) { $Msvc = Join-Path $SgiDeps 'msvc' }
if (!$Dlss) { $Dlss = Join-Path $SgiDeps 'sdk\dlss-310.9.16' }
if (!$CudaRoot) { $CudaRoot = Join-Path $SgiDeps 'sdk\cuda' }
$root = $SgiRepo
$out = Join-Path $root 'src\main\resources\native\windows-x86_64'
$obj = Join-Path $root 'build\ngxbridge'
New-Item -ItemType Directory -Force $obj | Out-Null
$setup = Join-Path (Resolve-Path $Msvc) 'setup_x64.bat'
if (-not (Test-Path $setup)) { throw "MSVC setup script not found: $setup" }
$dlssRoot = Resolve-Path $Dlss
$cuda = Resolve-Path $CudaRoot
$cmd = "`"$setup`" && cl /nologo /O2 /MT /EHsc /LD /std:c++17 /W3 /I`"$dlssRoot\include`" /I`"$cuda\include`" " +
       "/Fo`"$obj\\`" `"$root\native\ngxbridge.cpp`" /link /NOLOGO `"$dlssRoot\lib\nvsdk_ngx_s.lib`" `"$cuda\lib\x64\cuda.lib`" " +
       "advapi32.lib user32.lib shell32.lib ole32.lib /IMPLIB:`"$obj\ngxbridge.lib`" /OUT:`"$obj\ngxbridge.dll`""
cmd /c $cmd
if ($LASTEXITCODE -ne 0) { throw "ngxbridge build failed ($LASTEXITCODE)" }
Copy-Item "$obj\ngxbridge.dll" $out -Force
Copy-Item "$dlssRoot\lib\nvngx_dlssd.dll" $out -Force
Get-Item "$out\ngxbridge.dll", "$out\nvngx_dlssd.dll"
