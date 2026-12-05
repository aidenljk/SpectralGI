param([string]$Id)
# Exposure / metered mean / far-field fit right before each QA screenshot of work/look/<Id>.log.
$prev = ''; $fit = ''
foreach ($x in Get-Content "$PSScriptRoot\$Id.log") {
    if ($x -match 'exposure [\d.]+ metered mean') { $prev = $x -replace '.*\] ', '' }
    if ($x -match 'far field fit: (.*)') { $fit = $Matches[1] }
    if ($x -match 'PROMO: screenshot (\S+)') { "{0,-22} {1}  {2}" -f $Matches[1], $prev, $fit }
    if ($x -match 'ERROR|Exception') { $x }
}
