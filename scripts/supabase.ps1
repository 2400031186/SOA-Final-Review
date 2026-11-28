param(
    [ValidateSet('Check', 'Copy', 'Verify')]
    [string]$Action = 'Check',
    [string]$DriverJar
)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$runtime = Join-Path $project '.runtime'
$connectionFile = Join-Path $runtime 'supabase-connection.env'
$allowed = 'SUPABASE_POOLER_HOST','SUPABASE_PROJECT_REF','SUPABASE_DB_PASSWORD','SUPABASE_CA_CERT'
$environmentBefore = @{}

if (!$DriverJar) {
    $mavenDrivers = Join-Path $env:USERPROFILE '.m2/repository/org/postgresql/postgresql'
    $driver = Get-ChildItem -LiteralPath $mavenDrivers -Filter 'postgresql-*.jar' -Recurse -File -ErrorAction SilentlyContinue |
        Where-Object Name -Match '^postgresql-\d+\.\d+\.\d+\.jar$' |
        Sort-Object { [version]($_.BaseName -replace '^postgresql-') } -Descending |
        Select-Object -First 1
    if (!$driver) { throw 'Build the backend with Maven or specify -DriverJar with your PostgreSQL JDBC driver.' }
    $DriverJar = $driver.FullName
}
$DriverJar = (Resolve-Path -LiteralPath $DriverJar).Path
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java.exe' }

Push-Location $project
try {
    if ($Action -ne 'Verify' -and (Test-Path -LiteralPath $connectionFile)) {
        foreach ($line in Get-Content -LiteralPath $connectionFile) {
            if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith('#')) { continue }
            $key, $value = $line -split '=', 2
            if ($key -cnotin $allowed) { throw 'Unknown key in .runtime/supabase-connection.env.' }
            if (!$value -or [Environment]::GetEnvironmentVariable($key, 'Process')) { continue }
            $environmentBefore[$key] = $null
            [Environment]::SetEnvironmentVariable($key, $value, 'Process')
        }
    }

    if ($Action -eq 'Copy') {
        $localOverrides = @(Get-Content -LiteralPath '.env.local' -ErrorAction SilentlyContinue |
            Where-Object { $_ -cmatch '^RF_(USER|SUBSCRIPTION|PAYMENT)_DB_(URL|USER|PASSWORD)=' })
        if ($localOverrides.Count) { throw 'This copy uses .runtime/postgres.env. Check the database overrides in .env.local first.' }
        $servicePorts = @(8081, 8082, 8083)
        $running = Get-NetTCPConnection -State Listen -LocalPort $servicePorts -ErrorAction SilentlyContinue
        if ($running) { throw 'Stop the RecurringFlex backend before copying so scheduled jobs cannot change local records.' }
    }

    & $java --class-path $DriverJar (Join-Path $PSScriptRoot 'SupabaseCutover.java') $Action.ToLowerInvariant()
    if ($LASTEXITCODE -ne 0) { throw "Supabase $Action failed." }
} finally {
    foreach ($key in $environmentBefore.Keys) {
        [Environment]::SetEnvironmentVariable($key, $environmentBefore[$key], 'Process')
    }
    Pop-Location
}
