param([Parameter(Mandatory)][string]$Log)
# Exposure, metered mean and far-field fit printed before each QA screenshot of a shots.ps1 game log.
# The native exposure log is buffered stdout and can land in blocks: treat the pairing as approximate.
$prev = ''; $fit = ''
foreach ($x in Get-Content -LiteralPath $Log) {
    if ($x -match 'exposure [\d.]+ metered mean') { $prev = $x -replace '.*\] ', '' }
    if ($x -match 'far field fit: (.*)') { $fit = $Matches[1] }
    if ($x -match 'PROMO: screenshot (\S+)') { "{0,-22} {1}  {2}" -f $Matches[1], $prev, $fit }
    if ($x -match 'ERROR|Exception') { $x }
}
