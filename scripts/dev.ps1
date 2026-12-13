<#
.SYNOPSIS
    FlashSeat developer helper for Windows (replaces the Makefile from the README).

.EXAMPLE
    .\scripts\dev.ps1 infra-up        # start Postgres, Kafka, Redis, Keycloak, Kafka UI, Mailpit
    .\scripts\dev.ps1 status          # show containers and their health
    .\scripts\dev.ps1 build           # build all modules (skip tests)
    .\scripts\dev.ps1 test            # run all tests
    .\scripts\dev.ps1 app-up          # build jars + start infra AND our services in Docker (+ observability)
    .\scripts\dev.ps1 obs-up          # infra + Grafana/Prometheus/Jaeger/Loki only (run the services from the IDE)
    .\scripts\dev.ps1 obs             # print the observability URLs
    .\scripts\dev.ps1 logs keycloak   # follow logs of one container
    .\scripts\dev.ps1 token user1     # get an access token (copied to clipboard)
    .\scripts\dev.ps1 whoami admin1   # call the gateway's /api/gateway/me with that user's token
    .\scripts\dev.ps1 seed            # create a demo venue (500 seats), event and show via the gateway
    .\scripts\dev.ps1 queue <showId> [user]
                                      # join the show's waiting room and wait to be admitted (default user1)
    .\scripts\dev.ps1 book <showId> [card]
                                      # user1 queues (high-demand shows), books 2 free seats and pays
                                      #   (default card 4111111111111111)
                                      #   4000000000000002 declined, 4000000000000119 slow (5 s),
                                      #   4000000000000341 charged but the answer is lost
    .\scripts\dev.ps1 cancel <bookingId>   # cancel as user1 (a CONFIRMED booking is refunded)
    .\scripts\dev.ps1 payment <bookingId>  # payment, refund and ledger lines of a booking
    .\scripts\dev.ps1 bank            # every charge the mock bank has recorded
    .\scripts\dev.ps1 watch-seats <showId>
                                      # live seat-map events (SSE) until Ctrl+C
    .\scripts\dev.ps1 flood [n]       # n quick anonymous requests (default 60): shows the 429 rate limit
    .\scripts\dev.ps1 ui-test         # Angular unit tests + production build (Node runs in Docker)
    .\scripts\dev.ps1 ui-dev          # Angular dev server with live reload on http://localhost:4200
                                      #   (stop the "frontend" container first: it uses the same port)
    (load tests have their own script: .\scripts\load-test.ps1 help)
    .\scripts\dev.ps1 down           # stop everything (keeps data)
    .\scripts\dev.ps1 reset           # stop everything AND delete all local data

.NOTES
    If Windows blocks the script, run this once in PowerShell:
        Set-ExecutionPolicy -Scope CurrentUser RemoteSigned
#>
param(
    [Parameter(Position = 0)]
    [ValidateSet("infra-up", "app-up", "obs-up", "obs", "down", "reset", "status", "logs", "build", "test", "token", "whoami", "seed",
                 "book", "cancel", "payment", "bank", "queue", "watch-seats", "flood", "ui-test", "ui-dev", "help")]
    [string]$Command = "help",

    [Parameter(Position = 1)]
    [string]$Arg,

    [Parameter(Position = 2)]
    [string]$Arg2
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$ComposeFile = Join-Path $Root "infra\docker\docker-compose.yml"
$EnvFile = Join-Path $Root ".env"
$KeycloakTokenUrl = "http://localhost:8180/realms/flashseat/protocol/openid-connect/token"
$GatewayUrl = "http://localhost:8080"

function Invoke-Compose {
    param([string[]]$ComposeArgs)
    $base = @("compose", "-f", $ComposeFile)
    if (Test-Path $EnvFile) { $base += @("--env-file", $EnvFile) }
    & docker @($base + $ComposeArgs)
    if ($LASTEXITCODE -ne 0) { throw "docker compose failed (exit code $LASTEXITCODE)" }
}

function Invoke-Maven {
    param([string[]]$MavenArgs)
    $wrapper = Join-Path $Root "mvnw.cmd"
    Push-Location $Root
    try {
        if (Test-Path $wrapper) { & $wrapper @MavenArgs } else { & mvn @MavenArgs }
        if ($LASTEXITCODE -ne 0) { throw "Maven failed (exit code $LASTEXITCODE)" }
    }
    finally { Pop-Location }
}

# Runs a shell command in a Node container with frontend\ mounted at /work.
# Why Docker: no Node.js install needed on Windows, and everyone gets the same
# Node version as the Dockerfile. node_modules lives in a Docker volume, not in
# frontend\, so ~300 packages don't end up in your OneDrive/IDE indexing.
# (With Node installed locally you can also just run: cd frontend; npm install; npm start)
function Invoke-Node {
    param([string]$Script, [string[]]$DockerArgs = @())
    $frontend = Join-Path $Root "frontend"
    & docker run --rm @DockerArgs -v "${frontend}:/work" -v flashseat-frontend-node-modules:/work/node_modules `
        -w /work node:24-alpine sh -c "npm install --no-audit --no-fund && $Script"
    if ($LASTEXITCODE -ne 0) { throw "Frontend command failed (exit code $LASTEXITCODE)" }
}

function Get-AccessToken {
    param([string]$Username)
    if (-not $Username) { $Username = "user1" }
    $body = @{
        grant_type = "password"
        client_id  = "flashseat-dev"
        username   = $Username
        password   = "password"
    }
    $response = Invoke-RestMethod -Method Post -Uri $KeycloakTokenUrl -Body $body -ContentType "application/x-www-form-urlencoded"
    return $response.access_token
}

# POST JSON to the gateway as a given user. On an error, prints the server's
# Problem Details body (Windows PowerShell 5.1 hides it by default) and stops.
# -IdempotencyKey: sent as the Idempotency-Key header (POST /bookings and /pay need one).
# -AdmissionToken: sent as X-Admission-Token (POST /bookings for a high-demand show).
function Invoke-Api {
    param([string]$Path, [hashtable]$Body, [string]$Username, [string]$IdempotencyKey, [string]$AdmissionToken)
    $token = Get-AccessToken $Username
    $headers = @{ Authorization = "Bearer $token" }
    if ($IdempotencyKey) { $headers["Idempotency-Key"] = $IdempotencyKey }
    if ($AdmissionToken) { $headers["X-Admission-Token"] = $AdmissionToken }
    try {
        return Invoke-RestMethod -Method Post -Uri "$GatewayUrl$Path" -Headers $headers `
            -ContentType "application/json" -Body ($Body | ConvertTo-Json -Depth 6)
    }
    catch {
        Write-Host "POST $Path as $Username failed: $($_.Exception.Message)" -ForegroundColor Red
        if ($_.ErrorDetails) { Write-Host $_.ErrorDetails.Message -ForegroundColor Red }
        throw
    }
}

# Creates a 500-seat cinema hall, an event and a high-demand show, the same way
# a real admin and organizer would: through the gateway, with Keycloak tokens.
function Invoke-Seed {
    Write-Host "1/4  admin1 creates a venue (500 seats)..." -ForegroundColor Cyan
    $venue = Invoke-Api -Path "/api/venues" -Username "admin1" -Body @{
        name     = "FlashSeat Cinemas - Screen 1"
        city     = "Mumbai"
        address  = "1 Demo Road, Mumbai"
        sections = @(
            @{ name = "Silver";   rowLabels = @("A","B","C","D","E","F","G","H","I","J","K","L"); seatsPerRow = 25 },
            @{ name = "Gold";     rowLabels = @("M","N","O","P","Q","R");                         seatsPerRow = 25 },
            @{ name = "Recliner"; rowLabels = @("S","T");                                         seatsPerRow = 25 }
        )
    }
    Write-Host "     venue $($venue.id): $($venue.totalSeats) seats"

    Write-Host "2/4  organizer1 creates an event..." -ForegroundColor Cyan
    $catalogEvent = Invoke-Api -Path "/api/events" -Username "organizer1" -Body @{
        title       = "Midnight Premiere"
        description = "Demo event created by scripts\dev.ps1 seed"
        category    = "MOVIE"
    }
    Write-Host "     event $($catalogEvent.id)"

    Write-Host "3/4  organizer1 creates a show (sale open now, starts tomorrow)..." -ForegroundColor Cyan
    $startsAt = (Get-Date).ToUniversalTime().Date.AddDays(1).AddHours(15)
    $prices = @{ "Silver" = 25000; "Gold" = 40000; "Recliner" = 75000 }   # paise: Rs 250 / 400 / 750
    $show = Invoke-Api -Path "/api/events/$($catalogEvent.id)/shows" -Username "organizer1" -Body @{
        venueId      = $venue.id
        startsAt     = $startsAt.ToString("yyyy-MM-ddTHH:mm:ssZ")
        saleOpensAt  = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        saleClosesAt = $startsAt.AddMinutes(-30).ToString("yyyy-MM-ddTHH:mm:ssZ")
        highDemand   = $true
        prices       = @($venue.sections | ForEach-Object { @{ sectionId = $_.id; pricePaise = $prices[$_.name] } })
    }
    Write-Host "     show $($show.id) at $($show.startsAt)"

    Write-Host "4/4  waiting for inventory to open the seats (show.created via Kafka)..." -ForegroundColor Cyan
    for ($i = 0; $i -lt 30; $i++) {
        try {
            $map = Invoke-RestMethod -Uri "$GatewayUrl/api/shows/$($show.id)/seats"
            Write-Host "     seat map ready: $($map.available) available, $($map.held) held, $($map.booked) booked" -ForegroundColor Green
            Write-Host ""
            Write-Host "Show id: $($show.id)"
            Write-Host "Seat map: $GatewayUrl/api/shows/$($show.id)/seats"
            Write-Host "Event:    $GatewayUrl/api/events/$($catalogEvent.id)"
            return
        }
        catch { Start-Sleep -Seconds 1 }
    }
    throw "Inventory did not create the seats within 30 s. Check: .\scripts\dev.ps1 logs inventory-service"
}

# GET a booking through the gateway. admin1 can read anyone's booking.
function Get-Booking {
    param([string]$BookingId)
    $token = Get-AccessToken "admin1"
    return Invoke-RestMethod -Uri "$GatewayUrl/api/bookings/$BookingId" -Headers @{ Authorization = "Bearer $token" }
}

# Polls a booking until its status is one of $Statuses (or $Seconds pass).
function Wait-BookingStatus {
    param([string]$BookingId, [string[]]$Statuses, [int]$Seconds = 30)
    for ($i = 0; $i -lt $Seconds; $i++) {
        $booking = Get-Booking $BookingId
        if ($Statuses -contains $booking.status) { return $booking }
        Start-Sleep -Seconds 1
    }
    throw "Booking $BookingId is still $($booking.status) after $Seconds s. Check: .\scripts\dev.ps1 logs booking-service"
}

# Joins a show's waiting room and polls until the user is let in.
# Returns the admission token, or $null when the show has no queue (not high-demand).
# (A browser would use GET .../stream (SSE) instead of polling; see docs/stages/05-waiting-room.md.)
function Enter-WaitingRoom {
    param([string]$ShowId, [string]$Username)
    if (-not $Username) { $Username = "user1" }
    $status = Invoke-Api -Path "/api/waiting-room/$ShowId/join" -Username $Username -Body @{}
    $token = Get-AccessToken $Username
    for ($i = 0; $i -lt 600; $i++) {
        switch ($status.state) {
            "NOT_REQUIRED" {
                Write-Host "     no waiting room for this show" -ForegroundColor DarkGray
                return $null
            }
            "ADMITTED" {
                Write-Host "     $Username admitted; token valid until $($status.admissionExpiresAt)" -ForegroundColor Green
                return $status.admissionToken
            }
            default {
                Write-Host "     $($status.state): position $($status.position) of $($status.queueSize), about $($status.estimatedWaitSeconds) s"
            }
        }
        Start-Sleep -Seconds 1
        $status = Invoke-RestMethod -Uri "$GatewayUrl/api/waiting-room/$ShowId/status" -Headers @{ Authorization = "Bearer $token" }
    }
    throw "$Username was not admitted within 10 minutes"
}

# The whole saga, through the gateway as user1:
# waiting room (if any) -> pick 2 free seats -> POST /api/bookings -> wait for the
# hold -> POST /pay with a mock-bank test card -> follow the booking until it ends.
# Every POST gets a fresh Idempotency-Key (one key per user action).
function Invoke-Book {
    param([string]$ShowId, [string]$Card)
    if (-not $ShowId) { throw "Usage: .\scripts\dev.ps1 book <showId> [card]   (run 'seed' first to get a show id)" }
    if (-not $Card) { $Card = "4111111111111111" }

    Write-Host "0/4  user1 joins the waiting room..." -ForegroundColor Cyan
    $admission = Enter-WaitingRoom $ShowId "user1"

    $map = Invoke-RestMethod -Uri "$GatewayUrl/api/shows/$ShowId/seats"
    $seats = @($map.seats | Where-Object { $_.status -eq "AVAILABLE" } | Select-Object -First 2)
    if ($seats.Count -lt 2) { throw "Fewer than 2 available seats left in show $ShowId" }
    Write-Host "1/4  user1 books seats $($seats[0].row)$($seats[0].number) and $($seats[1].row)$($seats[1].number)..." -ForegroundColor Cyan
    $booking = Invoke-Api -Path "/api/bookings" -Username "user1" -IdempotencyKey ([guid]::NewGuid()) `
        -AdmissionToken $admission -Body @{
        showId  = $ShowId
        seatIds = @($seats | ForEach-Object { $_.seatId })
    }
    Write-Host "     booking $($booking.id): $($booking.status)"

    Write-Host "2/4  waiting for inventory to hold the seats (booking.created -> seats.held)..." -ForegroundColor Cyan
    $booking = Wait-BookingStatus $booking.id @("SEATS_HELD", "FAILED", "EXPIRED")
    if ($booking.status -ne "SEATS_HELD") { throw "Booking ended as $($booking.status): $($booking.failureReason)" }
    Write-Host "     held until $($booking.holdExpiresAt), total $($booking.totalPaise) paise"

    Write-Host "3/4  user1 pays with card $Card..." -ForegroundColor Cyan
    $booking = Invoke-Api -Path "/api/bookings/$($booking.id)/pay" -Username "user1" `
        -IdempotencyKey ([guid]::NewGuid()) -Body @{ cardToken = $Card }
    Write-Host "     $($booking.status)"

    # Up to 90 s: the "slow" and "lost response" cards are only settled by the
    # payment reconciler, which runs every 5 s and backs off between attempts
    Write-Host "4/4  waiting for payment and inventory (payment.requested -> ... -> seats.booked)..." -ForegroundColor Cyan
    $booking = Wait-BookingStatus $booking.id @("CONFIRMED", "CANCELLED", "EXPIRED", "FAILED") -Seconds 90
    $color = if ($booking.status -eq "CONFIRMED") { "Green" } else { "Yellow" }
    Write-Host "Booking $($booking.id) is $($booking.status)" -ForegroundColor $color
    if ($booking.failureReason) { Write-Host "Reason: $($booking.failureReason)" }
    Write-Host ""
    Write-Host "Payment and ledger:  .\scripts\dev.ps1 payment $($booking.id)"
    if ($booking.status -eq "CONFIRMED") { Write-Host "Cancel + refund:     .\scripts\dev.ps1 cancel $($booking.id)" }
}

# Cancels a booking as user1. A CONFIRMED booking is refunded: REFUND_PENDING,
# then REFUNDED once payment-service has the money back from the bank.
function Invoke-Cancel {
    param([string]$BookingId)
    if (-not $BookingId) { throw "Usage: .\scripts\dev.ps1 cancel <bookingId>" }
    $booking = Invoke-Api -Path "/api/bookings/$BookingId/cancel" -Username "user1" -Body @{}
    Write-Host "Booking ${BookingId}: $($booking.status)" -ForegroundColor Cyan
    if ($booking.status -eq "REFUND_PENDING") {
        Write-Host "Waiting for the refund (payment.refund-requested -> bank -> payment.refunded)..." -ForegroundColor Cyan
        $booking = Wait-BookingStatus $BookingId @("REFUNDED") -Seconds 90
        Write-Host "Booking ${BookingId}: $($booking.status)" -ForegroundColor Green
    }
}

# What payment-service knows about a booking: the payment, its refund and the
# double-entry ledger lines. admin1 may read anyone's payment.
function Show-Payment {
    param([string]$BookingId)
    if (-not $BookingId) { throw "Usage: .\scripts\dev.ps1 payment <bookingId>" }
    $token = Get-AccessToken "admin1"
    Invoke-RestMethod -Uri "$GatewayUrl/api/payments/by-booking/$BookingId" -Headers @{ Authorization = "Bearer $token" } |
        ConvertTo-Json -Depth 6
}

# Fires $Count anonymous GETs as fast as PowerShell can and counts the answers.
# The gateway allows a burst of 20, then 10 per second per client (Redis token
# bucket), so the tail end of the flood gets 429 Too Many Requests.
function Invoke-Flood {
    param([int]$Count)
    if ($Count -le 0) { $Count = 60 }
    $counts = @{}
    $watch = [Diagnostics.Stopwatch]::StartNew()
    for ($i = 0; $i -lt $Count; $i++) {
        try {
            $code = [int](Invoke-WebRequest -Uri "$GatewayUrl/api/events" -UseBasicParsing).StatusCode
        }
        catch {
            if (-not $_.Exception.Response) { throw }
            $code = [int]$_.Exception.Response.StatusCode
        }
        $counts[$code] = 1 + [int]$counts[$code]
    }
    Write-Host "$Count requests in $([math]::Round($watch.Elapsed.TotalSeconds, 1)) s:" -ForegroundColor Cyan
    $counts.GetEnumerator() | Sort-Object Name | ForEach-Object { Write-Host "  HTTP $($_.Name): $($_.Value)" }
}

# Prints the live seat-map stream (Server-Sent Events) of a show until Ctrl+C.
# curl.exe ships with Windows 10+; -N turns off buffering so events show up at once.
# Try it in one window while running "book" in another.
function Watch-Seats {
    param([string]$ShowId)
    if (-not $ShowId) { throw "Usage: .\scripts\dev.ps1 watch-seats <showId>" }
    Write-Host "Live seat changes for show $ShowId (Ctrl+C to stop)..." -ForegroundColor Cyan
    & curl.exe -N -s "$GatewayUrl/api/shows/$ShowId/seats/stream"
}

function Show-ObservabilityUrls {
    Write-Host ""
    Write-Host "  Grafana      : http://localhost:3000   (dashboards; admin / admin to edit)"
    Write-Host "  Jaeger       : http://localhost:16686  (traces)"
    Write-Host "  Prometheus   : http://localhost:9090   (metrics, Alerts tab)"
    Write-Host "  Alertmanager : http://localhost:9093   (alert emails land in Mailpit: http://localhost:8025)"
}

switch ($Command) {
    "infra-up" {
        Invoke-Compose @("up", "-d")
        Write-Host ""
        Write-Host "Infrastructure is starting. Keycloak needs about 30-60 seconds on first start." -ForegroundColor Green
        Write-Host "Check progress with:  .\scripts\dev.ps1 status"
        Write-Host ""
        Write-Host "  Keycloak admin : http://localhost:8180  (admin / admin)"
        Write-Host "  Kafka UI       : http://localhost:8089"
        Write-Host "  Mailpit        : http://localhost:8025"
    }
    "app-up" {
        Invoke-Maven @("clean", "package", "-DskipTests")
        Invoke-Compose @("--profile", "app", "up", "-d", "--build")
        Write-Host "Infrastructure + services starting. Gateway: $GatewayUrl" -ForegroundColor Green
        Show-ObservabilityUrls
    }
    "obs-up" {
        Invoke-Compose @("--profile", "obs", "up", "-d")
        Write-Host "Infrastructure + observability starting." -ForegroundColor Green
        Write-Host "Services run from the IDE send traces to Jaeger (localhost:4318); Prometheus only scrapes the Docker ones."
        Show-ObservabilityUrls
    }
    "obs" { Show-ObservabilityUrls }
    "down"   { Invoke-Compose @("--profile", "app", "down") }
    "reset" {
        $answer = Read-Host "This deletes ALL local data (databases, Redis, Keycloak users). Type 'yes' to continue"
        if ($answer -eq "yes") { Invoke-Compose @("--profile", "app", "down", "-v") } else { Write-Host "Cancelled." }
    }
    "status" { Invoke-Compose @("--profile", "app", "ps") }
    "logs" {
        if (-not $Arg) { throw "Usage: .\scripts\dev.ps1 logs <service-name>   e.g. keycloak, kafka, api-gateway" }
        Invoke-Compose @("logs", "-f", "--tail", "200", $Arg)
    }
    "build"  { Invoke-Maven @("clean", "package", "-DskipTests") }
    "test"   { Invoke-Maven @("clean", "verify") }
    "token" {
        $token = Get-AccessToken $Arg
        Set-Clipboard -Value $token
        Write-Host "Access token for '$(if ($Arg) { $Arg } else { 'user1' })' copied to clipboard (valid 15 minutes)." -ForegroundColor Green
        Write-Host "Paste it into https://jwt.io to see what's inside."
    }
    "whoami" {
        $token = Get-AccessToken $Arg
        $headers = @{ Authorization = "Bearer $token" }
        Invoke-RestMethod -Uri "$GatewayUrl/api/gateway/me" -Headers $headers | ConvertTo-Json -Depth 5
    }
    "seed"   { Invoke-Seed }
    "book"    { Invoke-Book $Arg $Arg2 }
    "cancel"  { Invoke-Cancel $Arg }
    "payment" { Show-Payment $Arg }
    # The mock bank's own view: every charge it has recorded (port 8090 is published for this)
    "bank"    { Invoke-RestMethod -Uri "http://localhost:8090/v1/charges" | ConvertTo-Json -Depth 4 }
    "queue" {
        if (-not $Arg) { throw "Usage: .\scripts\dev.ps1 queue <showId> [user]" }
        $admission = Enter-WaitingRoom $Arg $Arg2
        if ($admission) {
            Set-Clipboard -Value $admission
            Write-Host "Admission token copied to clipboard (send it as the X-Admission-Token header)."
        }
    }
    "watch-seats" { Watch-Seats $Arg }
    "flood"   { Invoke-Flood ([int]$Arg) }
    "ui-test" { Invoke-Node "npx ng test --watch=false && npx ng build" }
    # --poll: file-change events don't cross from Windows into the container, so the
    # dev server checks for changes every second instead.
    "ui-dev"  { Invoke-Node "npx ng serve --host 0.0.0.0 --poll 1000" @("-it", "-p", "4200:4200") }
    default { Get-Help $PSCommandPath -Detailed }
}
