<#
.SYNOPSIS
    FlashSeat load tests (Stage 8). k6 runs in Docker: nothing to install.

.DESCRIPTION
    After every flash-sale run, an AUDIT compares booking_db, inventory_db,
    payment_db and the mock bank. Fast but wrong is worthless: the run only
    counts if no seat was sold twice and nobody was charged twice.

.EXAMPLE
    .\scripts\load-test.ps1 up                       # start the stack for load testing (low trace sampling, extras off)
    .\scripts\load-test.ps1 up -Untuned              # the same with the settings from before the tuning (to compare)
    .\scripts\load-test.ps1 users -Users 5000        # create + log in 5,000 Keycloak users (~5 min, tokens last 4 hours)
    .\scripts\load-test.ps1 spike -Users 5000        # the flash sale: 5,000 users, 500 seats, then the audit
    .\scripts\load-test.ps1 spike -Users 1000 -NoWaitingRoom     # the same without the queue
    .\scripts\load-test.ps1 spike -Users 1000 -Seats 2000 -NoWaitingRoom  # plenty of seats: how fast can we SELL?
    .\scripts\load-test.ps1 browse -Rate 300         # read-only traffic at a fixed rate
    .\scripts\load-test.ps1 idempotency              # the same Idempotency-Key sent many times at once
    .\scripts\load-test.ps1 audit -ShowId <id>       # only the audit, for any show

    -Label baseline   saves the result as load-tests\.data\results\baseline.json
#>
param(
    [Parameter(Position = 0)]
    [ValidateSet("up", "users", "spike", "browse", "idempotency", "audit", "help")]
    [string]$Command = "help",
    [int]$Users = 1000,
    [int]$Seats = 500,
    [int]$Ramp = 10,
    [int]$Rate = 300,
    [int]$Duration = 60,
    [switch]$NoWaitingRoom,
    [switch]$Untuned,
    [string]$ShowId,
    [string]$Label
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$ComposeFile = Join-Path $Root "infra\docker\docker-compose.yml"
$ScriptsDir = Join-Path $Root "load-tests\k6"
$DataDir = Join-Path $Root "load-tests\.data"          # git-ignored: holds access tokens
$ResultsDir = Join-Path $DataDir "results"
$K6Image = "grafana/k6:2.4.0"
$TokenMinutes = 240                                    # access.token.lifespan of the load-test client

# Runs one k6 script inside the compose network. Returns k6's exit code:
# 0 = fine, 99 = finished but a threshold (latency target) was missed.
function Invoke-K6 {
    param([string]$Script, [hashtable]$Variables)
    New-Item -ItemType Directory -Force $ResultsDir | Out-Null
    # --memory: if the load generator is too hungry, IT dies, not the machine (and the system under test)
    $dockerArgs = @("run", "--rm", "--network", "flashseat_default", "--ulimit", "nofile=65536:65536", "--memory", "2500m",
        "-v", "${ScriptsDir}:/scripts:ro", "-v", "${DataDir}:/data", "-v", "${ResultsDir}:/results")
    foreach ($name in $Variables.Keys) { $dockerArgs += @("-e", "$name=$($Variables[$name])") }
    & docker @($dockerArgs + @($K6Image, "run", "--quiet", "/scripts/$Script")) | Out-Host
    return $LASTEXITCODE
}

function Assert-Tokens {
    param([int]$Needed)
    $file = Join-Path $DataDir "tokens.json"
    if (-not (Test-Path $file)) { throw "No tokens yet. Run: .\scripts\load-test.ps1 users -Users $Needed" }
    $age = ((Get-Date) - (Get-Item $file).LastWriteTime).TotalMinutes
    if ($age -gt ($TokenMinutes - 10)) { throw "Tokens are $([int]$age) min old (they expire after $TokenMinutes). Run 'users' again." }
}

# Runs SQL in one of the service databases, returns the rows as text lines.
function Invoke-Sql {
    param([string]$Database, [string]$Sql)
    $rows = & docker exec flashseat-postgres-1 psql -U flashseat -d $Database -At -v ON_ERROR_STOP=1 -c $Sql
    if ($LASTEXITCODE -ne 0) { throw "SQL failed on $Database" }
    # The leading comma matters: without it PowerShell "unrolls" a one-row array into
    # a plain string, and [0] is then its first CHARACTER ('0' -> character code 48).
    return , @($rows | Where-Object { $_ })
}

# One number from Prometheus: the MAXIMUM of $Query between two moments.
function Get-PeakMetric {
    param([string]$Query, [datetime]$From, [datetime]$To)
    $epoch = [datetime]::SpecifyKind([datetime]"1970-01-01", "Utc")
    $start = [int64]($From.ToUniversalTime() - $epoch).TotalSeconds
    $end = [int64]($To.ToUniversalTime() - $epoch).TotalSeconds
    $url = "http://localhost:9090/api/v1/query_range?query=$([uri]::EscapeDataString($Query))&start=$start&end=$end&step=5"
    $series = (Invoke-RestMethod $url).data.result
    $peaks = [ordered]@{}
    foreach ($s in ($series | Sort-Object { $_.metric.application })) {
        $name = if ($s.metric.application) { $s.metric.application } else { "total" }
        $max = ($s.values | ForEach-Object { if ($_[1] -ne "NaN") { [double]$_[1] } } | Measure-Object -Maximum).Maximum
        $peaks[$name] = [math]::Round([double]$max, 2)
    }
    return $peaks
}

# The proof. Every line must be 0 (or equal), whatever the load did.
function Invoke-Audit {
    param([string]$Show, [datetime]$Since = [datetime]::MinValue)
    [void][guid]$Show      # only a real UUID goes into the SQL below
    Write-Host "Audit of show $Show" -ForegroundColor Cyan

    # Let the saga finish: outboxes drained and no booking still on its way
    for ($i = 0; $i -lt 90; $i++) {
        $open = [int](Invoke-Sql "booking_db" "SELECT count(*) FROM booking WHERE show_id = '$Show' AND status IN ('PENDING','SEATS_HELD','PAYMENT_PENDING','CONFIRMING','REFUND_PENDING')")[0]
        $outbox = 0
        foreach ($db in "booking_db", "inventory_db", "payment_db") {
            $outbox += [int](Invoke-Sql $db "SELECT count(*) FROM outbox_event WHERE published_at IS NULL")[0]
        }
        if ($open -eq 0 -and $outbox -eq 0) { break }
        Start-Sleep -Seconds 1
    }

    # 1. booking_db: one seat in two CONFIRMED bookings?
    $doubleSold = [int](Invoke-Sql "booking_db" @"
SELECT count(*) FROM (
  SELECT bi.seat_id FROM booking_item bi JOIN booking b ON b.id = bi.booking_id
   WHERE b.show_id = '$Show' AND b.status = 'CONFIRMED' GROUP BY bi.seat_id HAVING count(*) > 1) t
"@)[0]

    # 2. Do booking and inventory agree, seat by seat, on WHO owns it?
    $soldByBooking = Invoke-Sql "booking_db" "SELECT bi.seat_id || ' ' || b.id FROM booking_item bi JOIN booking b ON b.id = bi.booking_id WHERE b.show_id = '$Show' AND b.status = 'CONFIRMED'"
    $soldByInventory = Invoke-Sql "inventory_db" "SELECT seat_id || ' ' || booking_id FROM show_seat WHERE show_id = '$Show' AND status = 'BOOKED'"
    $disagree = @(Compare-Object @($soldByBooking) @($soldByInventory)).Count
    $seatCounts = (Invoke-Sql "inventory_db" "SELECT count(*) FILTER (WHERE status='BOOKED') || ' ' || count(*) FILTER (WHERE status='HELD') || ' ' || count(*) FILTER (WHERE status='AVAILABLE') FROM show_seat WHERE show_id = '$Show'")[0] -split " "

    # 3. Money: charged (and not refunded) <=> has tickets
    $confirmed = Invoke-Sql "booking_db" "SELECT id FROM booking WHERE show_id = '$Show' AND status = 'CONFIRMED'"
    $allBookings = Invoke-Sql "booking_db" "SELECT id FROM booking WHERE show_id = '$Show'"
    $payments = Invoke-Sql "payment_db" "SELECT booking_id || ' ' || bank_charge_id FROM payment WHERE status = 'SUCCEEDED'"
    $ours = New-Object "System.Collections.Generic.HashSet[string]" (, [string[]]@($allBookings))
    $paidHere = @($payments | Where-Object { $ours.Contains(($_ -split " ")[0]) })
    $moneyMismatch = @(Compare-Object @($confirmed) @($paidHere | ForEach-Object { ($_ -split " ")[0] })).Count

    # 4. The BANK's own records: money it took that payment-service doesn't know about
    #    (a double charge would show up here: two charges, one payment row)
    $known = New-Object "System.Collections.Generic.HashSet[string]" (, [string[]]@($payments | ForEach-Object { ($_ -split " ")[1] }))
    $charges = Invoke-RestMethod "http://localhost:8090/v1/charges"
    $unknownCharges = @($charges | Where-Object {
            $_.charge.status -eq "SUCCEEDED" -and -not $_.refunded -and
            ([datetimeoffset]$_.charge.createdAt).UtcDateTime -ge $Since -and -not $known.Contains($_.charge.id) }).Count

    # 5. Double-entry ledger: debits = credits, always
    $ledger = [int64](Invoke-Sql "payment_db" "SELECT coalesce(sum(CASE direction WHEN 'DEBIT' THEN amount_paise ELSE -amount_paise END), 0) FROM ledger_entry")[0]

    $audit = [ordered]@{
        doubleSoldSeats = $doubleSold; bookingInventoryMismatches = $disagree; paidWithoutTicketsOrReverse = $moneyMismatch
        bankChargesUnknownToUs = $unknownCharges; ledgerImbalancePaise = $ledger
        unfinishedBookings = $open; unpublishedEvents = $outbox; seatsStillHeld = [int]$seatCounts[1]
        seatsBooked = [int]$seatCounts[0]; seatsAvailable = [int]$seatCounts[2]; confirmedBookings = @($confirmed).Count
    }
    $mustBeZero = "doubleSoldSeats", "bookingInventoryMismatches", "paidWithoutTicketsOrReverse", "bankChargesUnknownToUs",
                  "ledgerImbalancePaise", "unfinishedBookings", "unpublishedEvents", "seatsStillHeld"
    $audit["passed"] = -not ($mustBeZero | Where-Object { $audit[$_] -ne 0 })
    foreach ($key in $mustBeZero) {
        Write-Host ("  {0,-30} {1}" -f $key, $audit[$key]) -ForegroundColor $(if ($audit[$key] -eq 0) { "Green" } else { "Red" })
    }
    Write-Host "  $($audit.seatsBooked) seats booked in $($audit.confirmedBookings) bookings, $($audit.seatsAvailable) available"
    if ($open -gt 0) {
        # Not a bug by itself: a customer who walks away with seats on hold keeps them until the hold expires
        Write-Host "  Abandoned checkouts keep their seats for up to 7 minutes. Audit again later: .\scripts\load-test.ps1 audit -ShowId $Show" -ForegroundColor Yellow
    }
    Write-Host $(if ($audit.passed) { "AUDIT PASSED" } else { "AUDIT FAILED" }) -ForegroundColor $(if ($audit.passed) { "Green" } else { "Red" })
    return $audit
}

switch ($Command) {
    "up" {
        # 1% of traces is plenty under load. docker compose reads this variable.
        $env:TRACING_SAMPLING_PROBABILITY = "0.01"
        # --build: test the code as it is now. Without -Untuned, changed settings recreate the containers.
        $files = @("-f", $ComposeFile)
        if ($Untuned) { $files += @("-f", (Join-Path $Root "infra\docker\docker-compose.untuned.yml")) }
        & docker compose @files --profile app up -d --build
        if ($LASTEXITCODE -ne 0) { throw "docker compose failed" }
        # One laptop runs everything, k6 included: free the memory of what the test doesn't need
        & docker compose -f $ComposeFile --profile app stop kafka-ui frontend loki alloy grafana mailpit alertmanager
        Write-Host "Ready for load tests. (dev.ps1 app-up brings the stopped containers back.)" -ForegroundColor Green
    }
    "users" {
        $code = Invoke-K6 "prepare-users.js" @{ USERS = $Users }
        if ($code -ne 0) { throw "prepare-users failed (exit code $code)" }
        # Hashing thousands of passwords leaves Keycloak with a swollen heap; a restart gives the memory back
        & docker restart flashseat-keycloak-1 | Out-Null
        Write-Host "Keycloak restarting (about 30 s)..."
        for ($i = 0; $i -lt 60; $i++) {
            if ((docker inspect -f "{{.State.Health.Status}}" flashseat-keycloak-1) -eq "healthy") { break }
            Start-Sleep -Seconds 2
        }
    }
    "spike" {
        Assert-Tokens $Users
        $started = (Get-Date).ToUniversalTime()
        $code = Invoke-K6 "flash-sale-spike.js" @{
            USERS = $Users; SEATS = $Seats; RAMP = $Ramp; WAITING_ROOM = $(if ($NoWaitingRoom) { "off" } else { "on" })
        }
        if ($code -ne 0 -and $code -ne 99) { throw "k6 failed (exit code $code)" }
        $ended = (Get-Date).ToUniversalTime()
        $result = Get-Content (Join-Path $ResultsDir "last-run.json") -Raw | ConvertFrom-Json
        $audit = Invoke-Audit $result.showId $started

        # What the services looked like at their busiest (Prometheus scrapes every 15 s)
        Start-Sleep -Seconds 15
        $peaks = [ordered]@{
            gatewayRequestsPerSecond = Get-PeakMetric 'sum by (application) (rate(http_server_requests_seconds_count{application="api-gateway"}[30s]))' $started $ended
            cpuShareOfMachine        = Get-PeakMetric 'max by (application) (process_cpu_usage)' $started $ended
            dbConnectionsWaiting     = Get-PeakMetric 'max by (application) (hikaricp_connections_pending)' $started $ended
            outboxPending            = Get-PeakMetric 'max by (application) (flashseat_outbox_pending)' $started $ended
            kafkaLag                 = Get-PeakMetric 'max by (application) (kafka_consumer_fetch_manager_records_lag_max)' $started $ended
        }
        Write-Host "Peaks:" -ForegroundColor Cyan
        foreach ($name in $peaks.Keys) {
            Write-Host ("  {0,-26} {1}" -f $name, (($peaks[$name].GetEnumerator() | ForEach-Object { "$($_.Key)=$($_.Value)" }) -join "  "))
        }
        $result | Add-Member audit $audit
        $result | Add-Member peaks $peaks
        $name = if ($Label) { $Label } else { "spike-$(Get-Date -Format yyyyMMdd-HHmmss)" }
        $file = Join-Path $ResultsDir "$name.json"
        $result | ConvertTo-Json -Depth 8 | Out-File $file -Encoding utf8
        Write-Host "Saved: $file"
        if (-not $audit.passed) { exit 1 }
    }
    "browse" {
        Assert-Tokens 500
        $code = Invoke-K6 "steady-browse.js" @{ RATE = $Rate; DURATION = $Duration; SEATS = $Seats }
        if ($code -ne 0 -and $code -ne 99) { throw "k6 failed (exit code $code)" }
    }
    "idempotency" {
        Assert-Tokens 50
        $code = Invoke-K6 "idempotency-retry.js" @{}
        if ($code -ne 0) { throw "Idempotency test FAILED (exit code $code)" }
    }
    "audit" {
        if (-not $ShowId) { throw "Usage: .\scripts\load-test.ps1 audit -ShowId <id>" }
        $audit = Invoke-Audit $ShowId
        if (-not $audit.passed) { exit 1 }
    }
    default { Get-Help $PSCommandPath -Detailed }
}
