# Execute with Windows PowerShell and pwsh. No game, GPU or jar required.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\tools\Env.ps1')
$newKey = "SGI_TEST_NEW_$PID"
$oldKey = "SGI_TEST_OLD_$PID"
if ($null -ne [Environment]::GetEnvironmentVariable($newKey) -or
    $null -ne [Environment]::GetEnvironmentVariable($oldKey)) { throw 'test variable already in use' }
try {
    [Environment]::SetEnvironmentVariable($oldKey, 'original')
    $row = 'id|job|scene'.Split('|')
    $v = Invoke-SgiTestCase $row[6] { 'unchanged' }
    if ($v -ne 'unchanged') { throw 'no-override row' }
    $v = Invoke-SgiTestCase "$newKey=0;$oldKey=1;$oldKey=red=blue;" {
        [Environment]::GetEnvironmentVariable($newKey)
        [Environment]::GetEnvironmentVariable($oldKey)
    }
    if (($v -join ',') -ne '0,red=blue') { throw 'override or output lost' }
    if ($null -ne [Environment]::GetEnvironmentVariable($newKey)) { throw 'new flag leaked' }
    try {
        Invoke-SgiTestCase "$oldKey=second;$newKey=3" { throw 'injected' }
        throw 'missing failure'
    } catch { if ($_.Exception.Message -ne 'injected') { throw } }
    if ($null -ne [Environment]::GetEnvironmentVariable($newKey) -or
        [Environment]::GetEnvironmentVariable($oldKey) -ne 'original') { throw 'exception leaked flags' }
    'PASS scoped environment, duplicate keys, absent variable, exception'
} finally {
    Remove-Item -LiteralPath ("Env:\"+$oldKey),("Env:\"+$newKey) -ErrorAction SilentlyContinue
}
