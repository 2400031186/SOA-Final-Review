$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$pidFile = Join-Path $project '.runtime/processes.json'
if (!(Test-Path -LiteralPath $pidFile)) {
    Write-Host 'No RecurringFlex processes are tracked.'
    return
}

[object[]]$entries = Get-Content -Raw -LiteralPath $pidFile | ConvertFrom-Json
[array]::Reverse($entries)
foreach ($entry in $entries) {
    $process = Get-Process -Id $entry.id -ErrorAction SilentlyContinue
    if ($process -and $process.ProcessName -eq 'java' -and
        $process.StartTime.ToUniversalTime().Ticks.ToString() -eq $entry.started) {
        Stop-Process -InputObject $process
        $process.WaitForExit()
        Write-Host "Stopped $($entry.name)."
    }
}
Remove-Item -LiteralPath $pidFile
