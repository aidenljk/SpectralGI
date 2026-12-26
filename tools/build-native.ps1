[CmdletBinding()]
param(
    [string]$OptixRoot = $env:OPTIX_ROOT,
    [string]$CudaRoot = $env:CUDA_PATH,
    [string]$Jdk = $env:JAVA_HOME,
    [string]$Compiler,
    [string]$OutFile
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Env.ps1')
$project = $SgiRepo
$sdk = Join-Path $SgiDeps 'sdk'
if (!$OptixRoot) { $OptixRoot = Join-Path $sdk 'optix' }
if (!$CudaRoot) { $CudaRoot = Join-Path $sdk 'cuda' }
if (!$Jdk) { $Jdk = $SgiJdk }
if (!$Jdk) {
    $settings = (& java -XshowSettings:properties -version 2>&1 | Out-String)
    if ($settings -match '(?m)^\s*java.home\s*=\s*(.+)$') { $Jdk = $Matches[1].Trim() }
}
if (!$Compiler) { $Compiler = Get-SgiSetting 'gxx' }
if (!$Compiler) {
    $found = Get-Command 'g++.exe' -ErrorAction SilentlyContinue
    if (!$found) { throw 'MinGW-w64 g++ not found: put it on PATH, pass -Compiler or set gxx in local.properties.' }
    $Compiler = $found.Source
}
if (!$OutFile) { $OutFile = Join-Path $project 'src\main\resources\native\windows-x86_64\spectralgi.dll' }
$includeDirs = @((Join-Path $OptixRoot 'include'), (Join-Path $CudaRoot 'include'), (Join-Path $Jdk 'include'), (Join-Path $Jdk 'include\win32'))
$driverImport = Join-Path $CudaRoot 'lib\x64\cuda.lib'
$required = @((Join-Path $includeDirs[0] 'optix.h'), (Join-Path $includeDirs[1] 'cuda.h'), (Join-Path $includeDirs[2] 'jni.h'), $driverImport, $Compiler)
foreach ($file in $required) { if (!(Test-Path -LiteralPath $file)) { throw "Native build dependency missing: $file" } }
$compilerBin = Split-Path -Parent $Compiler
$env:Path = "$compilerBin;$env:Path"
$outputDir = Split-Path -Parent ([IO.Path]::GetFullPath($OutFile))
[IO.Directory]::CreateDirectory($outputDir) | Out-Null
$argsList = @('-std=c++17','-O2','-DNDEBUG','-DNOMINMAX','-D_WIN32_WINNT=0x0A00','-Wall','-Wextra','-Wno-unknown-pragmas','-shared','-static','-static-libgcc','-static-libstdc++')
foreach ($dir in $includeDirs) { $argsList += "-I$dir" }
foreach ($unit in @('host', 'renderer', 'optix_programs', 'geometry', 'emitter_table', 'geometry_build', 'water_geometry', 'atmosphere', 'realtime', 'live_frame', 'offline_render', 'adaptive', 'adaptive_budget', 'offline')) {
    $argsList += (Join-Path $project "native\$unit.cpp")
}
$argsList += @($driverImport, '-lcfgmgr32','-ladvapi32','-lopengl32','-Wl,--strip-all','-o', $OutFile)
& $Compiler @argsList
if ($LASTEXITCODE -ne 0) { throw "Native compiler exited with $LASTEXITCODE." }
Get-Item -LiteralPath $OutFile | Select-Object FullName,Length
