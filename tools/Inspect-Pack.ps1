<#
.SYNOPSIS
    Estimate block sprites and detail slots in a Java Edition resource pack.
.EXAMPLE
    .\tools\Inspect-Pack.ps1 .\Garden.zip -Budget 48 -Atlas 2048,1024
.EXAMPLE
    .\tools\Inspect-Pack.ps1 .\Garden.zip -Budget 48 -Log .\latest.log -Json
.DESCRIPTION
    This read-only check needs Python 3.10 or later and its standard library.
    Supply one ZIP. Use -Budget with the same value as spectralgi.detailPoolMiB.
    With a log from the same pack stack the most recent block atlas provides
    its dimensions. Results omit other resource packs and vanilla content.
#>
[CmdletBinding(DefaultParameterSetName='Atlas')]
param(
    [Parameter(Position=0,Mandatory)][string]$Pack,
    [ValidateRange(-1,1536)][int]$Budget=-1,
    [Parameter(ParameterSetName='Log',Mandatory)][string]$Log,
    [Parameter(ParameterSetName='Atlas')][ValidateCount(2,2)][int[]]$Atlas,
    [switch]$KeepCompanions,
    [switch]$Json,
    [switch]$English,
    [string]$Python=$env:SPECTRALGI_PYTHON
)
$ErrorActionPreference='Stop'
function Resolve-SgiInspectionFile([string]$Name) {
    $item=Get-Item -LiteralPath $Name
    if ($item -isnot [System.IO.FileInfo]) { throw "Expected a file at $Name" }
    $item.FullName
}
if (-not $Python) { $Python='python' }
$scriptPath=Join-Path $PSScriptRoot 'materials\inspect_pack.py'
$arguments=@('-I','-B','-X','utf8',$scriptPath,(Resolve-SgiInspectionFile $Pack),'--budget',"$Budget")
if ($Log) { $arguments+=@('--log',(Resolve-SgiInspectionFile $Log)) }
if ($Atlas) { $arguments+=@('--atlas',"$($Atlas[0])","$($Atlas[1])") }
if ($KeepCompanions) { $arguments+='--keep-companions' }
if ($Json) { $arguments+='--json' }
elseif (-not $English) { $arguments+='--zh' }
$encoding=[Console]::OutputEncoding
try {
    [Console]::OutputEncoding=[System.Text.UTF8Encoding]::new($false)
    & $Python @arguments
    if ($LASTEXITCODE -ne 0) { throw "Pack inspection failed. Check the pack and Python 3.10+ path." }
} finally {
    [Console]::OutputEncoding=$encoding
}
