param(
    [string]$BinDirectory = $env:RF_PG_BIN,
    [switch]$Stop
)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$runtime = Join-Path $project '.runtime'
$cluster = Join-Path $runtime 'postgresql'
$clusterVersion = Join-Path $cluster 'PG_VERSION'
$adminFile = Join-Path $runtime 'postgres-admin.pass'
$serviceFile = Join-Path $runtime 'postgres.env'
$port = 5433
$services = [ordered]@{
    USER = 'recurringflex_users'
    SUBSCRIPTION = 'recurringflex_subscriptions'
    PAYMENT = 'recurringflex_payments'
}

if ($Stop -and !(Test-Path -LiteralPath $clusterVersion)) {
    Write-Host 'The project PostgreSQL cluster has not been initialized.'
    return
}
if (!$BinDirectory) {
    if (Test-Path -LiteralPath $clusterVersion) {
        $major = (Get-Content -Raw -LiteralPath $clusterVersion).Trim()
        $BinDirectory = Join-Path $env:ProgramFiles "PostgreSQL/$major/bin"
    } else {
        $installed = Get-ChildItem -LiteralPath (Join-Path $env:ProgramFiles 'PostgreSQL') -Directory -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -match '^\d+$' -and (Test-Path -LiteralPath (Join-Path $_.FullName 'bin/initdb.exe')) } |
            Sort-Object { [int]$_.Name } -Descending | Select-Object -First 1
        if ($installed) { $BinDirectory = Join-Path $installed.FullName 'bin' }
    }
}
if (!$BinDirectory -or !(Test-Path -LiteralPath (Join-Path $BinDirectory 'pg_ctl.exe'))) {
    throw 'Set RF_PG_BIN or pass -BinDirectory with the installed PostgreSQL bin directory.'
}
$pgCtl = Join-Path $BinDirectory 'pg_ctl.exe'
$psql = Join-Path $BinDirectory 'psql.exe'

function New-DatabasePassword {
    $bytes = New-Object byte[] 32
    $random = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $random.GetBytes($bytes) } finally { $random.Dispose() }
    [Convert]::ToBase64String($bytes)
}

if ($Stop) {
    & $pgCtl status -D $cluster | Out-Null
    if ($LASTEXITCODE -eq 0) {
        & $pgCtl stop -D $cluster -m fast -w
        if ($LASTEXITCODE -ne 0) { throw 'Could not stop the project PostgreSQL cluster.' }
    }
    return
}

New-Item -ItemType Directory -Force -Path $runtime | Out-Null
if (!(Test-Path -LiteralPath $clusterVersion)) {
    if (!(Test-Path -LiteralPath $adminFile)) {
        New-DatabasePassword | Set-Content -LiteralPath $adminFile -Encoding ASCII
    }
    $initdb = Join-Path $BinDirectory 'initdb.exe'
    & $initdb -D $cluster --username=recurringflex_admin --encoding=UTF8 --locale=C --auth=scram-sha-256 --pwfile $adminFile
    if ($LASTEXITCODE -ne 0) { throw 'Could not initialize the project PostgreSQL cluster.' }
    @("listen_addresses = '127.0.0.1'", "port = $port") |
        Add-Content -LiteralPath (Join-Path $cluster 'postgresql.conf') -Encoding ASCII
}
if (!(Test-Path -LiteralPath $adminFile)) {
    throw 'The project PostgreSQL bootstrap password file is missing.'
}

& $pgCtl status -D $cluster | Out-Null
if ($LASTEXITCODE -ne 0) {
    & $pgCtl start -D $cluster -l (Join-Path $runtime 'postgresql.log') -w
    if ($LASTEXITCODE -ne 0) { throw 'Could not start PostgreSQL on port 5433. See .runtime/postgresql.log.' }
}
if (!(Test-Path -LiteralPath $serviceFile)) {
    $settings = foreach ($name in $services.Keys) {
        $database = $services[$name]
        "RF_$($name)_DB_URL=jdbc:postgresql://127.0.0.1:$port/$database"
        "RF_$($name)_DB_USER=$database"
        "RF_$($name)_DB_PASSWORD=$(New-DatabasePassword)"
    }
    $settings | Set-Content -LiteralPath $serviceFile -Encoding ASCII
}

$credentials = ConvertFrom-StringData ((Get-Content -LiteralPath $serviceFile) -join [Environment]::NewLine)
$sql = foreach ($name in $services.Keys) {
    $database = $services[$name]
    $password = $credentials["RF_$($name)_DB_PASSWORD"]
    if ($password -notmatch '^[A-Za-z0-9+/]{43}=$') {
        throw 'Project PostgreSQL credentials are invalid. Use .env.local for external database settings.'
    }
    "SELECT format('CREATE ROLE %I LOGIN PASSWORD %L', '$database', '$password') WHERE NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '$database') \gexec"
    "SELECT format('CREATE DATABASE %I OWNER %I', '$database', '$database') WHERE NOT EXISTS (SELECT 1 FROM pg_catalog.pg_database WHERE datname = '$database') \gexec"
    "REVOKE CONNECT ON DATABASE ""$database"" FROM PUBLIC;"
}
$previousPassword = $env:PGPASSWORD
try {
    $env:PGPASSWORD = (Get-Content -Raw -LiteralPath $adminFile).Trim()
    $sql | & $psql --no-psqlrc --no-password --quiet --host=127.0.0.1 --port=$port --username=recurringflex_admin --dbname=postgres --set=ON_ERROR_STOP=1
    if ($LASTEXITCODE -ne 0) { throw 'Could not provision the project PostgreSQL databases.' }
} finally {
    [Environment]::SetEnvironmentVariable('PGPASSWORD', $previousPassword, 'Process')
}
Write-Host "RecurringFlex PostgreSQL is running on 127.0.0.1:$port."
