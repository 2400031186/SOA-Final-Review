$ErrorActionPreference = 'Stop'
$gateway = 'http://127.0.0.1:8080'

function Invoke-Check {
    param(
        [string]$Method,
        [string]$Path,
        [int]$Expected = 200,
        [string]$Token,
        [hashtable]$Body,
        [string]$ServiceUrl = $gateway
    )
    $headers = @{ Accept = 'application/json' }
    if ($Token) { $headers.Authorization = "Bearer $Token" }
    $request = @{
        Method = $Method
        Uri = "$ServiceUrl$Path"
        Headers = $headers
        UseBasicParsing = $true
        TimeoutSec = 10
    }
    if ($null -ne $Body) {
        $request.ContentType = 'application/json'
        $request.Body = ConvertTo-Json -InputObject $Body -Compress
    }
    try {
        $response = Invoke-WebRequest @request
        $status = [int]$response.StatusCode
    } catch {
        if (!$_.Exception.Response) { throw }
        $status = [int]$_.Exception.Response.StatusCode
    }
    if ($status -ne $Expected) { throw "$Method $Path returned $status. Expected $Expected." }
    if ($status -lt 400 -and $response.Headers['Content-Type'] -match 'application/json') {
        $result = ConvertFrom-Json -InputObject $response.Content
        if ($result.PSObject.Properties['currentPeriodEnd']) {
            # Pass the wire timestamp back without rounding its fractional seconds.
            $result.currentPeriodEnd = [regex]::Match($response.Content, '"currentPeriodEnd"\s*:\s*"([^"]+)"').Groups[1].Value
        }
        return $result
    }
}

function Assert-Check([bool]$Condition, [string]$Message) {
    if (!$Condition) { throw $Message }
}

function New-TestUser([string]$Name) {
    $suffix = [Guid]::NewGuid().ToString('N')
    $credentials = @{ email = "verify-$suffix@example.test"; password = [Guid]::NewGuid().ToString('N') }
    $registration = $credentials.Clone()
    $registration.displayName = $Name
    $registeredUser = Invoke-Check POST '/api/auth/register' -Expected 201 -Body $registration
    Assert-Check ($registeredUser.role -eq 'USER') 'Registration did not assign the USER role.'
    return (Invoke-Check POST '/api/auth/login' -Body $credentials).accessToken
}

$settings = @{
    RF_ADMIN_EMAIL = $env:RF_ADMIN_EMAIL
    RF_ADMIN_PASSWORD = $env:RF_ADMIN_PASSWORD
}
$config = Join-Path (Split-Path -Parent $PSScriptRoot) '.env.local'
if (Test-Path -LiteralPath $config) {
    foreach ($line in Get-Content -LiteralPath $config) {
        if ($line -cmatch '^(RF_ADMIN_EMAIL|RF_ADMIN_PASSWORD)=(.+)$') {
            $settings[$Matches[1]] = $Matches[2]
        }
    }
}
if (!$settings.RF_ADMIN_EMAIL -or !$settings.RF_ADMIN_PASSWORD) {
    throw 'Start the stack with scripts/start.ps1 or supply RF_ADMIN_EMAIL and RF_ADMIN_PASSWORD.'
}

$registry = Invoke-Check GET '/eureka/apps' -ServiceUrl 'http://127.0.0.1:8761'
foreach ($name in 'API-GATEWAY', 'USER-SERVICE', 'SUBSCRIPTION-SERVICE', 'MOCK-PAYMENT-SERVICE') {
    $app = $registry.applications.application | Where-Object { $_.name -eq $name }
    Assert-Check ('UP' -in $app.instance.status) "$name is missing or unhealthy in Eureka."
}
Invoke-Check GET '/swagger-ui.html' | Out-Null
$users = Invoke-Check GET '/openapi/users'
$subscriptions = Invoke-Check GET '/openapi/subscriptions'
Assert-Check ($null -ne $users.paths.'/api/auth/login') 'The Users OpenAPI definition is incomplete.'
Assert-Check ($null -ne $subscriptions.paths.'/api/subscriptions/{id}/renew') 'The Subscriptions OpenAPI definition is incomplete.'
Invoke-Check GET '/api/plans' -Expected 401 | Out-Null
Invoke-Check POST '/internal/payments/authorize' -Expected 404 | Out-Null
Invoke-Check POST '/internal/payments/authorize' -Expected 401 -ServiceUrl 'http://127.0.0.1:8083' | Out-Null
Write-Host 'Passed discovery, gateway routing, Swagger and unauthenticated access checks.'

$admin = (Invoke-Check POST '/api/auth/login' -Body @{
    email = $settings.RF_ADMIN_EMAIL
    password = $settings.RF_ADMIN_PASSWORD
}).accessToken
$owner = New-TestUser 'Lifecycle verification owner'
$approvalUser = New-TestUser 'Automatic renewal verification'
$optOutUser = New-TestUser 'Expiry verification'
$declineUser = New-TestUser 'Declined renewal verification'
$ownerProfile = Invoke-Check GET '/api/users/me' -Token $owner
Assert-Check ($ownerProfile.displayName -eq 'Lifecycle verification owner') 'Profile does not match the signed-in user.'

$planInput = @{
    name = "Lifecycle verification $([Guid]::NewGuid().ToString('N'))"
    description = 'Temporary plan for a local end-to-end verification'
    amount = 4.99
    currency = 'USD'
    billingIntervalSeconds = 60
}
Invoke-Check POST '/api/plans' -Expected 403 -Token $owner -Body $planInput | Out-Null
$plan = Invoke-Check POST '/api/plans' -Expected 201 -Token $admin -Body $planInput
try {
    $activation = @{ planId = $plan.id; autoRenew = $false; paymentMethod = 'MOCK_APPROVE' }
    $initial = Invoke-Check POST '/api/subscriptions' -Expected 201 -Token $owner -Body $activation
    Assert-Check ($initial.status -eq 'ACTIVE' -and $initial.accessActive) 'Activation did not grant access.'
    $path = "/api/subscriptions/$($initial.id)"
    Invoke-Check GET $path -Expected 404 -Token $optOutUser | Out-Null

    $planInput.billingIntervalSeconds = 15
    $updated = Invoke-Check PUT "/api/plans/$($plan.id)" -Token $admin -Body $planInput
    Assert-Check ($updated.billingIntervalSeconds -eq 15) 'Plan update did not change its billing interval.'
    $renewal = @{ expectedPeriodEnd = $initial.currentPeriodEnd }
    $extended = Invoke-Check POST "$path/renew" -Token $owner -Body $renewal
    $extension = ([DateTimeOffset]::Parse($extended.currentPeriodEnd) - [DateTimeOffset]::Parse($initial.currentPeriodEnd)).TotalSeconds
    Assert-Check ($extension -eq 60) 'Renewal did not extend the original 60-second billing interval.'
    Invoke-Check POST "$path/renew" -Expected 409 -Token $owner -Body $renewal | Out-Null

    $declining = @{ autoRenew = $false; paymentMethod = 'MOCK_DECLINE' }
    Invoke-Check PUT "$path/billing" -Token $owner -Body $declining | Out-Null
    Invoke-Check POST "$path/renew" -Expected 402 -Token $owner -Body @{ expectedPeriodEnd = $extended.currentPeriodEnd } | Out-Null
    $stillActive = Invoke-Check GET $path -Token $owner
    Assert-Check ($stillActive.accessActive -and $stillActive.currentPeriodEnd -eq $extended.currentPeriodEnd) 'Declined billing changed paid access.'
    $cancelled = Invoke-Check POST "$path/cancel" -Token $owner
    Assert-Check ($cancelled.status -eq 'CANCELLED' -and $cancelled.accessActive -and !$cancelled.autoRenew) 'Cancellation did not preserve paid access.'
    Assert-Check ($cancelled.currentPeriodEnd -eq $extended.currentPeriodEnd) 'Cancellation changed the paid-through date.'
    Write-Host 'Passed role and ownership checks, paid activation, manual renewal, decline and cancellation.'

    $optedOut = Invoke-Check POST '/api/subscriptions' -Expected 201 -Token $optOutUser -Body $activation
    $activation.autoRenew = $true
    $approved = Invoke-Check POST '/api/subscriptions' -Expected 201 -Token $approvalUser -Body $activation
    $declined = Invoke-Check POST '/api/subscriptions' -Expected 201 -Token $declineUser -Body $activation
    Invoke-Check PUT "/api/subscriptions/$($declined.id)/billing" -Token $declineUser -Body @{
        autoRenew = $true
        paymentMethod = 'MOCK_DECLINE'
    } | Out-Null

    $deadline = [DateTimeOffset]::UtcNow.AddSeconds(25)
    do {
        Start-Sleep -Milliseconds 500
        $renewed = Invoke-Check GET "/api/subscriptions/$($approved.id)" -Token $approvalUser
        $expired = Invoke-Check GET "/api/subscriptions/$($optedOut.id)" -Token $optOutUser
        $failed = Invoke-Check GET "/api/subscriptions/$($declined.id)" -Token $declineUser
        if ($renewed.currentPeriodEnd -ne $approved.currentPeriodEnd -and $expired.status -eq 'EXPIRED' -and $failed.status -eq 'EXPIRED') {
            break
        }
    } while ([DateTimeOffset]::UtcNow -lt $deadline)
    Assert-Check ($renewed.status -eq 'ACTIVE' -and $renewed.accessActive -and
        $renewed.currentPeriodStart -eq $approved.currentPeriodStart -and
        [DateTimeOffset]::Parse($renewed.currentPeriodEnd) -gt [DateTimeOffset]::Parse($approved.currentPeriodEnd)) 'Automatic renewal did not preserve the paid window.'
    Assert-Check ($expired.status -eq 'EXPIRED' -and !$expired.accessActive -and
        $expired.currentPeriodEnd -eq $optedOut.currentPeriodEnd) 'An opted-out subscription did not expire at its paid-through date.'
    Assert-Check ($failed.status -eq 'EXPIRED' -and !$failed.accessActive -and
        $failed.currentPeriodEnd -eq $declined.currentPeriodEnd) 'A declined automatic payment changed the paid-through date.'
    Invoke-Check POST "/api/subscriptions/$($approved.id)/cancel" -Token $approvalUser | Out-Null
    Write-Host 'Passed scheduled renewal without a gap, opted-out expiry and declined automatic billing.'
} finally {
    $retired = Invoke-Check DELETE "/api/plans/$($plan.id)" -Token $admin
    Assert-Check $retired.retired 'The verification plan was not retired.'
}
Write-Host 'RecurringFlex gateway verification passed.'
