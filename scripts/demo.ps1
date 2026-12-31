#requires -Version 5.1
<#
.SYNOPSIS
    Three-minute narrated walkthrough of the payment ledger (Windows PowerShell 5.1).

.DESCRIPTION
    Starts the application with `.\mvnw.cmd spring-boot:run` (unless -NoStart is given),
    creates two accounts, deposits from the SYSTEM account, transfers money, replays the
    same Idempotency-Key, shows that a different body for the same key is rejected, shows
    account entries, runs scripts\verify.sql, and stops the application again.

.EXAMPLE
    .\scripts\demo.ps1
    .\scripts\demo.ps1 -StepDelaySeconds 0
    .\scripts\demo.ps1 -NoStart   # when the app is already running on port 8080
#>
param(
    [int]$Port = 8080,
    [int]$StepDelaySeconds = 3,
    [switch]$NoStart
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $repoRoot

$BaseUrl = "http://localhost:$Port"
$runId = Get-Date -Format "yyyyMMddHHmmss"
$appProcess = $null
$startedHere = $false

function Write-Step {
    param([string]$Title, [string]$Text)
    Write-Host ""
    Write-Host ("=== " + $Title + " ===") -ForegroundColor Cyan
    if ($Text) { Write-Host $Text }
    if ($StepDelaySeconds -gt 0) { Start-Sleep -Seconds $StepDelaySeconds }
}

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Path,
        [object]$Body = $null,
        [string]$IdempotencyKey = $null
    )
    $headers = @{}
    if ($IdempotencyKey) { $headers["Idempotency-Key"] = $IdempotencyKey }
    $params = @{
        Uri             = "$BaseUrl$Path"
        Method          = $Method
        UseBasicParsing = $true
        Headers         = $headers
        ErrorAction     = "Stop"
    }
    if ($null -ne $Body) {
        $params["ContentType"] = "application/json"
        $params["Body"] = ($Body | ConvertTo-Json -Compress -Depth 10)
    }
    try {
        $response = Invoke-WebRequest @params
        return @{ Status = [int]$response.StatusCode; Body = $response.Content; Headers = $response.Headers }
    }
    catch {
        $webResponse = $_.Exception.Response
        if ($null -eq $webResponse) { throw }
        $content = $null
        if ($null -ne $_.ErrorDetails -and $_.ErrorDetails.Message) {
            $content = $_.ErrorDetails.Message
        }
        if (-not $content) {
            $stream = $webResponse.GetResponseStream()
            if ($null -ne $stream) {
                $reader = New-Object System.IO.StreamReader($stream)
                $content = $reader.ReadToEnd()
                $reader.Close()
            }
        }
        return @{ Status = [int]$webResponse.StatusCode; Body = $content; Headers = $webResponse.Headers }
    }
}

function Show-Json {
    param([string]$Text)
    try {
        $parsed = $Text | ConvertFrom-Json
        Write-Host ($parsed | ConvertTo-Json -Depth 10)
    }
    catch {
        Write-Host $Text
    }
}

function Wait-ForHealth {
    param([int]$TimeoutSeconds = 120)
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

function Resolve-DatabaseSettings {
    $url = $env:DB_URL
    if (-not $url) { $url = "jdbc:postgresql://localhost:5432/ledger_test" }
    if ($url -notmatch '^jdbc:postgresql://([^:/]+)(?::(\d+))?/([^?]+)') {
        throw "Unsupported DB_URL '$url'. Expected jdbc:postgresql://host:port/database"
    }
    $hostName = $Matches[1]
    $portNumber = 5432
    if ($Matches[2]) { $portNumber = [int]$Matches[2] }
    $database = $Matches[3]
    $user = $env:DB_USER
    if (-not $user) { $user = "ledger" }
    $password = $env:DB_PASSWORD
    if (-not $password) { $password = "ledger" }
    return @{ Host = $hostName; Port = $portNumber; Database = $database; User = $user; Password = $password }
}

try {
    if (-not $NoStart) {
        Write-Step "Start application" "Running .\mvnw.cmd spring-boot:run (waiting for /actuator/health)..."
        $stdoutLog = Join-Path $repoRoot "target\demo-app.out.log"
        $stderrLog = Join-Path $repoRoot "target\demo-app.err.log"
        New-Item -ItemType Directory -Force -Path (Join-Path $repoRoot "target") | Out-Null
        $appProcess = Start-Process -FilePath "cmd.exe" `
            -ArgumentList "/c", ".\mvnw.cmd spring-boot:run" `
            -WorkingDirectory $repoRoot `
            -RedirectStandardOutput $stdoutLog `
            -RedirectStandardError $stderrLog `
            -PassThru -WindowStyle Hidden
        $startedHere = $true
    }

    if (-not (Wait-ForHealth 120)) {
        throw "Application did not become healthy at $BaseUrl/actuator/health within 120 seconds. See target\demo-app.out.log"
    }
    Write-Host "Application is healthy at $BaseUrl/actuator/health"

    Write-Step "1. Create accounts" "POST /accounts creates normal accounts with balance 0."
    $aliceResponse = Invoke-Api -Method "POST" -Path "/accounts" -Body @{ ownerName = "Demo Alice $runId" }
    $bobResponse = Invoke-Api -Method "POST" -Path "/accounts" -Body @{ ownerName = "Demo Bob $runId" }
    if ($aliceResponse.Status -ne 201 -or $bobResponse.Status -ne 201) {
        throw "Account creation failed: $($aliceResponse.Body) $($bobResponse.Body)"
    }
    $alice = $aliceResponse.Body | ConvertFrom-Json
    $bob = $bobResponse.Body | ConvertFrom-Json
    Write-Host ("Alice: id=" + $alice.id + ", balance=" + $alice.balance)
    Write-Host ("Bob:   id=" + $bob.id + ", balance=" + $bob.balance)
    Show-Json $aliceResponse.Body

    Write-Step "2. Deposit from the SYSTEM account" "Money is only ever created as a transfer from account 1 (SYSTEM, allow_negative=true)."
    $depositKey = "demo-deposit-$runId"
    $deposit = Invoke-Api -Method "POST" -Path "/transfers" -IdempotencyKey $depositKey -Body @{
        fromAccountId = 1
        toAccountId   = [long]$alice.id
        amountPaise   = 100000
    }
    Write-Host ("HTTP " + $deposit.Status)
    Show-Json $deposit.Body

    Write-Step "3. Transfer Alice -> Bob" "POST /transfers with header Idempotency-Key: demo-transfer-$runId"
    $transferKey = "demo-transfer-$runId"
    $transferBody = @{
        fromAccountId = [long]$alice.id
        toAccountId   = [long]$bob.id
        amountPaise   = 25000
    }
    $transfer = Invoke-Api -Method "POST" -Path "/transfers" -IdempotencyKey $transferKey -Body $transferBody
    Write-Host ("HTTP " + $transfer.Status)
    Show-Json $transfer.Body
    $transferJson = $transfer.Body | ConvertFrom-Json

    Write-Step "4. Replay the SAME key and body" "The service must return the stored response and the Idempotent-Replayed: true header."
    $replay = Invoke-Api -Method "POST" -Path "/transfers" -IdempotencyKey $transferKey -Body $transferBody
    $replayedHeader = $replay.Headers["Idempotent-Replayed"]
    Write-Host ("HTTP " + $replay.Status + ", Idempotent-Replayed: " + $replayedHeader)
    Write-Host ("Response body identical to original: " + ($replay.Body -eq $transfer.Body))
    Show-Json $replay.Body

    Write-Step "5. Reuse the key with a DIFFERENT body" "The request hash differs, so the service returns 422 and does not move money."
    $conflict = Invoke-Api -Method "POST" -Path "/transfers" -IdempotencyKey $transferKey -Body @{
        fromAccountId = [long]$alice.id
        toAccountId   = [long]$bob.id
        amountPaise   = 25001
    }
    Write-Host ("HTTP " + $conflict.Status)
    if ($conflict.Status -ne 422) { throw "Expected HTTP 422 for a reused key with a different body, got $($conflict.Status)" }
    Show-Json $conflict.Body

    Write-Step "6. Show current balances" "GET /accounts/{id} for Alice, Bob and SYSTEM."
    $aliceNow = (Invoke-Api -Method "GET" -Path ("/accounts/" + $alice.id)).Body | ConvertFrom-Json
    $bobNow = (Invoke-Api -Method "GET" -Path ("/accounts/" + $bob.id)).Body | ConvertFrom-Json
    $systemNow = (Invoke-Api -Method "GET" -Path "/accounts/1").Body | ConvertFrom-Json
    Write-Host ("Alice balance:  " + $aliceNow.balance + " paise")
    Write-Host ("Bob balance:    " + $bobNow.balance + " paise")
    Write-Host ("SYSTEM balance: " + $systemNow.balance + " paise")

    Write-Step "7. Show ledger entries" "GET /accounts/{id}/entries?page=0&size=20 ordered by created_at DESC, id DESC."
    $entries = (Invoke-Api -Method "GET" -Path ("/accounts/" + $alice.id + "/entries?page=0&size=20")).Body | ConvertFrom-Json
    $entries.entries | Format-Table id, transferId, accountId, amount, createdAt -AutoSize | Out-String | Write-Host
    Write-Host "GET /transfers/{id} returns the transfer and its two entries:"
    $byTransfer = (Invoke-Api -Method "GET" -Path ("/transfers/" + $transferJson.id)).Body | ConvertFrom-Json
    Show-Json ($byTransfer | ConvertTo-Json -Depth 10)

    Write-Step "8. Run scripts/verify.sql" "Empty output means all five invariants hold."
    $db = Resolve-DatabaseSettings
    $psql = (Get-Command psql -ErrorAction SilentlyContinue)
    if ($psql) {
        $psqlPath = $psql.Source
    }
    else {
        $defaultPsql = "C:\Program Files\PostgreSQL\18\bin\psql.exe"
        if (-not (Test-Path $defaultPsql)) {
            throw "psql was not found on PATH and not at $defaultPsql"
        }
        $psqlPath = $defaultPsql
    }
    $previousPassword = $env:PGPASSWORD
    $env:PGPASSWORD = $db.Password
    try {
        $violations = & $psqlPath -h $db.Host -p $db.Port -U $db.User -d $db.Database -v ON_ERROR_STOP=1 -tA -f "scripts/verify.sql"
        $exitCode = $LASTEXITCODE
    }
    finally {
        if ($null -eq $previousPassword) { Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue }
        else { $env:PGPASSWORD = $previousPassword }
    }
    if ($exitCode -ne 0) { throw "verify.sql failed with exit code $exitCode" }
    $violations = @($violations | Where-Object { $_ -ne $null -and $_.ToString().Trim().Length -gt 0 })
    if ($violations.Count -eq 0) {
        Write-Host "PASS: verify.sql returned 0 rows - no invariant violations." -ForegroundColor Green
    }
    else {
        Write-Host "FAIL: verify.sql reported violating rows:" -ForegroundColor Red
        $violations | ForEach-Object { Write-Host $_ }
        throw "Ledger invariants were violated"
    }

    Write-Step "Done" "Demo completed successfully (run id $runId)."
}
finally {
    if ($startedHere -and $null -ne $appProcess) {
        Write-Host ""
        Write-Host "Stopping the demo application..."
        & taskkill /PID $appProcess.Id /T /F 2>$null | Out-Null
    }
}
