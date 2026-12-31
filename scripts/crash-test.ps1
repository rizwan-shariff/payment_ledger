#requires -Version 5.1
<#
.SYNOPSIS
    Crash test for the payment ledger (Windows PowerShell 5.1).

.DESCRIPTION
    Starts the Docker Compose stack, drives concurrent transfers from worker jobs,
    kills the app container mid-load with `docker compose kill app`, restarts it,
    and lets every worker retry its unanswered request with the SAME Idempotency-Key
    until it gets a response. Afterwards it runs scripts/verify.sql and compares the
    number of unique successful keys reported by the client with the number of
    transfer rows stored in PostgreSQL.

.EXAMPLE
    .\scripts\crash-test.ps1
    .\scripts\crash-test.ps1 -LoadSeconds 20 -KillAfterSeconds 8 -Workers 4
#>
param(
    [int]$LoadSeconds = 20,
    [int]$KillAfterSeconds = 8,
    [int]$Workers = 4,
    [int]$InitialAccounts = 4,
    [int]$Port = 8080
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $repoRoot
$BaseUrl = "http://localhost:$Port"

function Assert-LastExitCode {
    param([string]$What)
    if ($LASTEXITCODE -ne 0) { throw "$What failed with exit code $LASTEXITCODE" }
}

function Wait-ForHealth {
    param([int]$TimeoutSeconds = 150)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $r = Invoke-WebRequest -Uri "$BaseUrl/actuator/health" -UseBasicParsing -TimeoutSec 3 -ErrorAction Stop
            if ([int]$r.StatusCode -eq 200) { return $true }
        }
        catch {
            Start-Sleep -Seconds 2
        }
    }
    return $false
}

function Invoke-Api {
    param([string]$Method, [string]$Path, [object]$Body = $null, [string]$IdempotencyKey = $null)
    $headers = @{}
    if ($IdempotencyKey) { $headers["Idempotency-Key"] = $IdempotencyKey }
    $params = @{ Uri = "$BaseUrl$Path"; Method = $Method; UseBasicParsing = $true; Headers = $headers; ErrorAction = "Stop" }
    if ($null -ne $Body) {
        $params["ContentType"] = "application/json"
        $params["Body"] = ($Body | ConvertTo-Json -Compress -Depth 10)
    }
    try {
        $response = Invoke-WebRequest @params
        return @{ Status = [int]$response.StatusCode; Body = $response.Content }
    }
    catch {
        $webResponse = $_.Exception.Response
        if ($null -eq $webResponse) { throw }
        $content = $null
        if ($null -ne $_.ErrorDetails -and $_.ErrorDetails.Message) { $content = $_.ErrorDetails.Message }
        return @{ Status = [int]$webResponse.StatusCode; Body = $content }
    }
}

function Invoke-Psql {
    param([string]$Sql)
    $output = $Sql | & docker compose exec -T postgres psql -U ledger -d ledger -v ON_ERROR_STOP=1 -tA 2>&1
    if ($LASTEXITCODE -ne 0) { throw "psql failed: $($output -join [Environment]::NewLine)" }
    return @($output | ForEach-Object { $_.ToString().Trim() } | Where-Object { $_ -ne "" })
}

Write-Host "=== Crash test: starting Docker Compose stack ===" -ForegroundColor Cyan
& docker compose up -d --build
Assert-LastExitCode "docker compose up -d --build"

if (-not (Wait-ForHealth 150)) {
    throw "App did not become healthy at $BaseUrl/actuator/health"
}

$runId = Get-Date -Format "yyyyMMddHHmmssfff"
Write-Host "Run id: $runId"

# Create and fund the accounts used by the workers.
$accountIds = @()
for ($i = 0; $i -lt $InitialAccounts; $i++) {
    $created = Invoke-Api -Method "POST" -Path "/accounts" -Body @{ ownerName = "crash-$runId-$i" }
    if ($created.Status -ne 201) { throw "Account creation failed: $($created.Status) $($created.Body)" }
    $account = $created.Body | ConvertFrom-Json
    $accountIds += [long]$account.id

    $deposit = Invoke-Api -Method "POST" -Path "/transfers" -IdempotencyKey "crash-setup-$runId-$i" -Body @{
        fromAccountId = 1
        toAccountId   = [long]$account.id
        amountPaise   = 1000000000
    }
    if ($deposit.Status -ne 201) { throw "Deposit failed: $($deposit.Status) $($deposit.Body)" }
}
Write-Host ("Funded accounts: " + ($accountIds -join ", "))

$workerScript = {
    param([string]$BaseUrl, [string]$RunId, [int]$WorkerId, [long[]]$AccountIds, [int]$LoadSeconds)

    $stopwatch = [System.Diagnostics.Stopwatch]::StartNew()
    $seq = 0
    $requests = 0
    $retries = 0
    $successKeys = New-Object System.Collections.ArrayList
    $failureStatuses = New-Object System.Collections.ArrayList

    while ($stopwatch.Elapsed.TotalSeconds -lt $LoadSeconds) {
        $from = $AccountIds[($seq + $WorkerId) % $AccountIds.Count]
        $to = $AccountIds[($seq + $WorkerId + 1) % $AccountIds.Count]
        $key = "crash-$RunId-w$WorkerId-n$seq"
        $body = '{"fromAccountId":' + $from + ',"toAccountId":' + $to + ',"amountPaise":1}'
        $seq++

        $answered = $false
        $answerDeadline = [DateTime]::UtcNow.AddSeconds(120)
        while (-not $answered) {
            $status = 0
            try {
                $response = Invoke-WebRequest -Uri "$BaseUrl/transfers" -Method POST `
                    -Headers @{ "Idempotency-Key" = $key } -ContentType "application/json" -Body $body `
                    -UseBasicParsing -TimeoutSec 5 -ErrorAction Stop
                $status = [int]$response.StatusCode
            }
            catch {
                $webResponse = $_.Exception.Response
                if ($null -ne $webResponse) { $status = [int]$webResponse.StatusCode }
            }

            if ($status -eq 201) {
                [void]$successKeys.Add($key)
                $requests++
                $answered = $true
            }
            elseif ($status -ge 400 -and $status -lt 500) {
                # A definitive client-error response is still an answer; the key is done.
                [void]$failureStatuses.Add($status)
                $requests++
                $answered = $true
            }
            elseif ([DateTime]::UtcNow -gt $answerDeadline) {
                [void]$failureStatuses.Add($status)
                $requests++
                $answered = $true
            }
            else {
                # Connection failure, timeout, connection reset while the app was killed,
                # or a 5xx: retry the SAME unanswered request with the SAME Idempotency-Key.
                $retries++
                Start-Sleep -Milliseconds 200
            }
        }
    }

    [pscustomobject]@{
        Worker          = $WorkerId
        Requests        = $requests
        Retries         = $retries
        SuccessKeys     = @($successKeys)
        FailureStatuses = @($failureStatuses)
    }
}

Write-Host ("=== Starting {0} load workers for {1}s ===" -f $Workers, $LoadSeconds) -ForegroundColor Cyan
$jobs = @()
$results = @()
try {
    for ($w = 0; $w -lt $Workers; $w++) {
        $jobs += Start-Job -ScriptBlock $workerScript -ArgumentList $BaseUrl, $runId, $w, $accountIds, $LoadSeconds
    }

    Start-Sleep -Seconds $KillAfterSeconds
    Write-Host "=== Killing app container mid-load: docker compose kill app ===" -ForegroundColor Yellow
    & docker compose kill app
    Assert-LastExitCode "docker compose kill app"

    Start-Sleep -Seconds 2
    Write-Host "=== Restarting app container: docker compose up -d app ===" -ForegroundColor Yellow
    & docker compose up -d app
    Assert-LastExitCode "docker compose up -d app"
    if (-not (Wait-ForHealth 150)) {
        throw "App did not become healthy again after restart"
    }
    Write-Host "App is healthy again; workers are retrying unanswered requests with the same keys."

    $finished = Wait-Job -Job $jobs -Timeout ($LoadSeconds + 180)
    if (@($finished).Count -ne $jobs.Count) {
        throw "Not all load workers finished within the timeout"
    }
    foreach ($job in $jobs) {
        $results += Receive-Job -Job $job -ErrorAction Stop
    }
}
finally {
    foreach ($job in $jobs) {
        Remove-Job -Job $job -Force -ErrorAction SilentlyContinue
    }
}

$totalRequests = 0
$totalRetries = 0
$successKeys = @()
$failureStatuses = @()
foreach ($result in $results) {
    $totalRequests += [int]$result.Requests
    $totalRetries += [int]$result.Retries
    $successKeys += @($result.SuccessKeys | Where-Object { $null -ne $_ })
    $failureStatuses += @($result.FailureStatuses | Where-Object { $null -ne $_ })
}
$uniqueSuccessKeys = @($successKeys | Sort-Object -Unique)

Write-Host ""
Write-Host "=== Results ===" -ForegroundColor Cyan
Write-Host ("Client logical requests:      " + $totalRequests)
Write-Host ("Client retries (same key):    " + $totalRetries)
Write-Host ("Client successful keys:       " + $successKeys.Count)
Write-Host ("Client unique successful keys:" + $uniqueSuccessKeys.Count)
if ($failureStatuses.Count -gt 0) {
    Write-Host ("Non-2xx final statuses:       " + (($failureStatuses | Group-Object | ForEach-Object { "$($_.Name) x$($_.Count)" }) -join ", ")) -ForegroundColor Red
}

$dbTransferCount = [int]((Invoke-Psql "SELECT count(*) FROM transfers WHERE idempotency_key LIKE 'crash-$runId-w%';") | Select-Object -First 1)
$dbSuccessfulKeyCount = [int]((Invoke-Psql "SELECT count(*) FROM idempotency_keys WHERE key LIKE 'crash-$runId-w%' AND response_status = 201;") | Select-Object -First 1)
Write-Host ("DB transfers for this run:    " + $dbTransferCount)
Write-Host ("DB stored 201 keys for run:   " + $dbSuccessfulKeyCount)

Write-Host ""
Write-Host "=== Running scripts/verify.sql inside postgres container ===" -ForegroundColor Cyan
& docker compose cp scripts/verify.sql postgres:/tmp/verify.sql
Assert-LastExitCode "docker compose cp verify.sql"
$verifyOutput = & docker compose exec -T postgres psql -U ledger -d ledger -v ON_ERROR_STOP=1 -tA -f /tmp/verify.sql 2>&1
if ($LASTEXITCODE -ne 0) { throw "verify.sql failed: $($verifyOutput -join [Environment]::NewLine)" }
$violations = @($verifyOutput | ForEach-Object { $_.ToString().Trim() } | Where-Object { $_ -ne "" })
if ($violations.Count -gt 0) {
    Write-Host "Invariant violations:" -ForegroundColor Red
    $violations | ForEach-Object { Write-Host $_ }
    throw "verify.sql reported $($violations.Count) violating rows"
}
Write-Host "verify.sql returned 0 rows." -ForegroundColor Green

if ($failureStatuses.Count -gt 0) {
    throw "Some requests ended with a non-2xx status: $($failureStatuses -join ', ')"
}
if ($uniqueSuccessKeys.Count -ne $dbTransferCount) {
    throw "Mismatch: client reported $($uniqueSuccessKeys.Count) unique successful keys but DB has $dbTransferCount transfers for this run"
}
if ($uniqueSuccessKeys.Count -ne $dbSuccessfulKeyCount) {
    throw "Mismatch: client reported $($uniqueSuccessKeys.Count) unique successful keys but DB has $dbSuccessfulKeyCount stored 201 keys"
}
if ($totalRequests -ne $uniqueSuccessKeys.Count) {
    throw "Client logical requests ($totalRequests) differ from unique successful keys ($($uniqueSuccessKeys.Count))"
}

Write-Host ""
Write-Host ("PASS: {0} unique successful keys == {1} stored transfers; verify.sql returned 0 rows; {2} retries used the same Idempotency-Key." -f $uniqueSuccessKeys.Count, $dbTransferCount, $totalRetries) -ForegroundColor Green
