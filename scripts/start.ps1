param([switch]$SkipBuild, [switch]$Supabase, [switch]$LocalPostgres)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$runtime = Join-Path $project '.runtime'
$config = Join-Path $project '.env.local'
$pidFile = Join-Path $runtime 'processes.json'
$supabaseSettings = Join-Path $runtime 'supabase.env'
if ($Supabase -and $LocalPostgres) { throw 'Choose either -Supabase or -LocalPostgres.' }
$useSupabase = !$LocalPostgres -and (Test-Path -LiteralPath $supabaseSettings -PathType Leaf)
if ($Supabase -and !$useSupabase) {
    throw 'Complete the Supabase database cutover before using -Supabase.'
}
$services = [ordered]@{
    'discovery-server' = 8761
    'mock-payment-service' = 8083
    'user-service' = 8081
    'subscription-service' = 8082
    'api-gateway' = 8080
}

function New-LocalSecret {
    $bytes = New-Object byte[] 32
    $random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $random.GetBytes($bytes) } finally { $random.Dispose() }
    [Convert]::ToBase64String($bytes)
}

function Test-LocalPort([int]$Port) {
    $connection = New-Object System.Net.Sockets.TcpClient
    try {
        $connection.Connect('127.0.0.1', $Port)
        return $true
    } catch [System.Net.Sockets.SocketException] {
        return $false
    } finally {
        $connection.Dispose()
    }
}

function Wait-LocalService([string]$Url, [string]$Name) {
    $expires = [DateTime]::UtcNow.AddSeconds(90)
    do {
        $process = $children[$Name]
        $process.Refresh()
        if ($process.HasExited) {
            throw "$Name exited. See .runtime/logs/$Name.out.log and $Name.err.log."
        }
        try {
            Invoke-RestMethod -Uri $Url -TimeoutSec 3 | Out-Null
            return
        } catch {
            Start-Sleep -Milliseconds 700
        }
    } while ([DateTime]::UtcNow -lt $expires)
    throw "Timed out waiting for $Url. Inspect .runtime/logs."
}

function Start-LocalService([string]$Name) {
    $jar = "$Name/target/$Name-1.0.0.jar"
    $process = Start-Process -FilePath $java -ArgumentList @('-jar', $jar) -WorkingDirectory $project `
        -WindowStyle Hidden -RedirectStandardOutput (Join-Path $runtime "logs/$Name.out.log") `
        -RedirectStandardError (Join-Path $runtime "logs/$Name.err.log") -PassThru
    $children[$Name] = $process
    $tracked.Add([pscustomobject]@{
        name = $Name
        id = $process.Id
        started = $process.StartTime.ToUniversalTime().Ticks.ToString()
    })
    ConvertTo-Json -InputObject @($tracked.ToArray()) | Set-Content -LiteralPath $pidFile -Encoding UTF8
}

Push-Location $project
$children = @{}
$tracked = New-Object 'System.Collections.Generic.List[object]'
$environmentBeforeStart = @{}
try {
    if ($env:JAVA_HOME) {
        $java = Join-Path $env:JAVA_HOME 'bin/java.exe'
        if (!(Test-Path -LiteralPath $java)) { throw 'JAVA_HOME must point to a Java 21+ JDK.' }
    } else {
        $java = (Get-Command java -CommandType Application | Select-Object -First 1).Source
    }
    $release = & $java --version | Select-Object -First 1
    if ($release -notmatch '(?:openjdk|java) (\d+)' -or [int]$Matches[1] -lt 21) {
        throw 'Set JAVA_HOME to a Java 21+ JDK and retry.'
    }

    foreach ($port in $services.Values) {
        if (Test-LocalPort $port) { throw "Port $port is in use. Stop the prior local stack before starting." }
    }
    if (Test-Path -LiteralPath $pidFile) {
        [object[]]$previous = Get-Content -Raw -LiteralPath $pidFile | ConvertFrom-Json
        foreach ($entry in $previous) {
            $prior = Get-Process -Id $entry.id -ErrorAction SilentlyContinue
            if ($prior -and $prior.ProcessName -eq 'java' -and
                $prior.StartTime.ToUniversalTime().Ticks.ToString() -eq $entry.started) {
                throw 'A tracked service is still running. Run .\scripts\stop.ps1 first.'
            }
        }
    }

    if (!$SkipBuild) {
        & .\mvnw.cmd -B -ntp verify
        if ($LASTEXITCODE -ne 0) { throw 'Maven verification failed.' }
    }
    foreach ($name in $services.Keys) {
        if (!(Test-Path -LiteralPath "$name/target/$name-1.0.0.jar")) {
            throw "Build the jars with .\mvnw.cmd verify before using -SkipBuild."
        }
    }

    New-Item -ItemType Directory -Path (Join-Path $runtime 'logs') -Force | Out-Null
    if (!(Test-Path -LiteralPath $config)) {
        @(
            "RF_JWT_SECRET=$(New-LocalSecret)"
            "RF_PAYMENT_SECRET=$(New-LocalSecret)"
            'RF_ADMIN_EMAIL=admin@recurringflex.test'
            "RF_ADMIN_PASSWORD=$(New-LocalSecret)"
            'RF_DEMO_PLAN=true'
        ) | Set-Content -LiteralPath $config -Encoding UTF8
    }
    $allowedSettings = 'RF_JWT_SECRET','RF_PAYMENT_SECRET','RF_ADMIN_EMAIL','RF_ADMIN_PASSWORD',
        'RF_DATA_DIR','RF_EUREKA_URL','RF_SCHEDULER_DELAY_MS','RF_DEMO_PLAN'
    foreach ($service in 'USER','SUBSCRIPTION','PAYMENT') {
        foreach ($field in 'URL','USER','PASSWORD') { $allowedSettings += "RF_$($service)_DB_$field" }
    }
    $settingsFiles = if ($useSupabase) { $config, $supabaseSettings } else { (Join-Path $runtime 'postgres.env'), $config }
    if ($useSupabase) {
        $supabaseKeys = @(Get-Content -LiteralPath $supabaseSettings | ForEach-Object {
            if ($_ -cmatch '^(RF_(USER|SUBSCRIPTION|PAYMENT)_DB_(URL|USER|PASSWORD))=.+$') { $Matches[1] }
        })
        foreach ($service in 'USER','SUBSCRIPTION','PAYMENT') {
            foreach ($field in 'URL','USER','PASSWORD') {
                if ("RF_$($service)_DB_$field" -cnotin $supabaseKeys) {
                    throw 'The Supabase settings file is incomplete.'
                }
            }
        }
    }
    foreach ($settingsFile in $settingsFiles) {
        if (!(Test-Path -LiteralPath $settingsFile)) { continue }
        foreach ($line in (Get-Content -LiteralPath $settingsFile)) {
            if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith('#')) { continue }
            $key, $value = $line -split '=', 2
            if ($key -notin $allowedSettings -or [string]::IsNullOrWhiteSpace($value)) {
                throw "Invalid line in $([IO.Path]::GetFileName($settingsFile)). Use a documented KEY=VALUE setting."
            }
            if (!$environmentBeforeStart.ContainsKey($key)) {
                $environmentBeforeStart[$key] = [Environment]::GetEnvironmentVariable($key)
            }
            [Environment]::SetEnvironmentVariable($key, $value, 'Process')
        }
    }
    foreach ($service in 'USER','SUBSCRIPTION','PAYMENT') {
        $key = "RF_$($service)_DB_PASSWORD"
        if (![Environment]::GetEnvironmentVariable($key)) {
            throw "Set $key in .env.local or run .\scripts\postgres.ps1 to provision local databases."
        }
    }

    Start-LocalService 'discovery-server'
    Wait-LocalService 'http://127.0.0.1:8761/actuator/health' 'discovery-server'
    foreach ($name in $services.Keys | Where-Object { $_ -ne 'discovery-server' }) { Start-LocalService $name }
    foreach ($name in $services.Keys | Where-Object { $_ -ne 'discovery-server' }) {
        Wait-LocalService "http://127.0.0.1:$($services[$name])/actuator/health" $name
    }
    Wait-LocalService 'http://127.0.0.1:8080/openapi/users' 'api-gateway'
    Wait-LocalService 'http://127.0.0.1:8080/openapi/subscriptions' 'api-gateway'

    if ($useSupabase) { Write-Host 'RecurringFlex is running on Supabase PostgreSQL.' }
    else { Write-Host 'RecurringFlex is running.' }
    Write-Host 'Swagger UI  http://127.0.0.1:8080/swagger-ui.html'
    Write-Host 'Eureka      http://127.0.0.1:8761/'
    Write-Host 'Local administrator credentials are in .env.local.'
} catch {
    if ($children.Count -gt 0) { & (Join-Path $PSScriptRoot 'stop.ps1') }
    throw
} finally {
    foreach ($key in $environmentBeforeStart.Keys) {
        [Environment]::SetEnvironmentVariable($key, $environmentBeforeStart[$key], 'Process')
    }
    Pop-Location
}
