<#
.SYNOPSIS
  CodeSentinel AI browser E2E run (Phase 1E-B1 harness): fresh disposable PostgreSQL + Redis, local fake GitHub and
  OpenAI, the real Spring Boot application (test-only launcher), Vite and Playwright with the system Chrome.

.DESCRIPTION
  Every resource is created for this run only and named after the run id:
    run directory   <temp>\cs-e2e-<run>            (ACL: current user only)
    PostgreSQL      new initdb cluster in <run>\pg\data, 127.0.0.1:15432, database e2e_<run>_migration_test
    Redis           container cs-e2e-<run>, 127.0.0.1:16379, tmpfs, no persistence, --pull never
    backend         mvnw -o spring-boot:test-run (E2eBackendApplication), 127.0.0.1:18080, management 127.0.0.1:18081
    Vite            127.0.0.1:15173 (started by Playwright, never reused)
  It refuses to start when any port is busy, the run directory exists, a crashed run left secrets behind, or a
  development credential is present. It never stops a process or container it did not create, never touches
  PostgreSQL 5432, Redis 6379/6380 or the dev server on 5173, and never runs mvnw clean.

  Secrets: the database password is generated here and passed to the backend only through the child environment;
  the JWT secret and token key are generated inside the backend. The hand-off file (tokens, inspection secret) is
  written by the backend into the restricted run directory and deleted in the finally block.

.PARAMETER Recover
  Crash recovery: deletes leftover hand-off files and stops leftover cs-e2e-* clusters and containers. Touches nothing else.

.PARAMETER PreflightOnly
  Runs the safety preconditions and exits without creating anything.
#>
param(
    [switch] $Recover,
    [switch] $PreflightOnly
)

$ErrorActionPreference = 'Continue'      # native tools write to stderr; every step checks its own result
Set-StrictMode -Version 3

$Repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$Frontend = Join-Path $Repo 'frontend'
$TempRoot = [System.IO.Path]::GetTempPath().TrimEnd('\')       # the same API Java uses for java.io.tmpdir
$PgBin = 'C:\Program Files\PostgreSQL\19\bin'
$Chrome = 'C:\Program Files\Google\Chrome\Application\chrome.exe'
$RedisImage = 'redis:7.4-alpine'
$Ports = [ordered]@{ vite = 15173; app = 18080; management = 18081; postgres = 15432; redis = 16379 }
$Refused = @(5432, 55432, 6379, 6380, 56379, 8080, 8081)
$MainClass = 'io.github.syedayan990.codesentinel.e2e.E2eBackendApplication'
$ScrubPatterns = '^(OPENAI_|SPRING_AI_|GITHUB_|GH_TOKEN$|DB_URL$|DB_USERNAME$|DB_PASSWORD$|REDIS_PASSWORD$|SPRING_DATASOURCE_|SPRING_DATA_REDIS_|JWT_SECRET$|TOKEN_ENC_KEY$|TOKEN_ENCRYPTION_KEY$|APP_GITHUB_|APP_JWT_|PGPASSWORD$)'

function Fail([string] $Message) { throw "E2E refused: $Message" }
function Write-Step([string] $Message) { Write-Host "[e2e] $Message" }

# Windows PowerShell 5.1: [string] of empty command output is $null (not ''), so never compare it with ''.
function Test-Blank($Value) { [string]::IsNullOrWhiteSpace(($Value | Out-String)) }

# .NET Framework has no RandomNumberGenerator.Fill; Create().GetBytes() works on .NET Framework and .NET.
function Get-RandomBytes([int] $Count) {
    $b = New-Object byte[] $Count
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($b) } finally { $rng.Dispose() }
    if (@($b | Where-Object { $_ -ne 0 }).Count -eq 0) { throw 'E2E refused: the random generator returned only zero bytes' }
    , $b
}

function Test-Listening([int] $Port) {
    @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue).Count -gt 0
}

function New-RunId {
    $bytes = Get-RandomBytes 3
    (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + (($bytes | ForEach-Object { $_.ToString('x2') }) -join '')
}

function New-Secret([int] $Bytes) {
    $b = Get-RandomBytes $Bytes
    [Convert]::ToBase64String($b).Replace('+', 'A').Replace('/', 'B').Replace('=', '')
}

function Get-DevState {
    [pscustomobject]@{
        postgres5432 = @(Get-NetTCPConnection -State Listen -LocalPort 5432 -ErrorAction SilentlyContinue | ForEach-Object OwningProcess | Sort-Object -Unique) -join ','
        redis6380    = [string](docker ps --filter 'name=^codesentinel-redis$' --format '{{.ID}} {{.Status}}' 2>$null)
        vite5173     = @(Get-NetTCPConnection -State Listen -LocalPort 5173 -ErrorAction SilentlyContinue | ForEach-Object OwningProcess | Sort-Object -Unique) -join ','
        gitHead      = [string](git -C $Repo rev-parse HEAD)
        gitStatus    = (git -C $Repo status --porcelain --untracked-files=all) -join "`n"
    }
}

# ---------------------------------------------------------------------------------------------- crash recovery
if ($Recover) {
    Get-ChildItem -Path $TempRoot -Directory -Filter 'cs-e2e-*' -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^cs-e2e-\d{8}-\d{6}-[a-f0-9]{6}$' } | ForEach-Object {
            $dir = $_.FullName
            foreach ($f in 'handoff.json', 'short-token.json', 'handoff.json.tmp', 'short-token.json.tmp', 'pg.pw') {
                Remove-Item -LiteralPath (Join-Path $dir $f) -Force -ErrorAction SilentlyContinue
            }
            $data = Join-Path $dir 'pg\data'
            if (Test-Path (Join-Path $data 'postmaster.pid')) {
                Write-Step "stopping leftover cluster $data"
                & "$PgBin\pg_ctl.exe" stop -D $data -m fast -w | Out-Null
            }
            $name = $_.Name
            if (-not (Test-Blank (docker ps -q --filter "name=^$name$"))) {
                Write-Step "stopping leftover container $name"
                docker stop $name | Out-Null
            }
        }
    Write-Step 'recovery done (secret files deleted, leftover cs-e2e clusters and containers stopped; nothing else touched)'
    exit 0
}

# ---------------------------------------------------------------------------------------------- preflight
$RunId = New-RunId
if ($RunId -notmatch '^\d{8}-\d{6}-[a-f0-9]{6}$') { Fail 'could not generate a run id' }
$RunDir = Join-Path $TempRoot "cs-e2e-$RunId"
$Database = 'e2e_' + $RunId.Replace('-', '_') + '_migration_test'
$Container = "cs-e2e-$RunId"

foreach ($tool in "$PgBin\initdb.exe", "$PgBin\pg_ctl.exe", "$PgBin\psql.exe", "$Repo\mvnw.cmd", $Chrome) {
    if (-not (Test-Path $tool)) { Fail "missing $tool" }
}
foreach ($cmd in 'docker', 'node', 'npx', 'git') { if (-not (Get-Command $cmd -ErrorAction SilentlyContinue)) { Fail "missing $cmd" } }
if (-not (Test-Path (Join-Path $Frontend 'node_modules\@playwright\test'))) { Fail '@playwright/test is not installed in frontend' }
if (Test-Blank (docker image inspect $RedisImage --format '{{.Id}}' 2>$null)) { Fail "the local image $RedisImage is missing (no pull is attempted)" }
foreach ($p in $Ports.GetEnumerator()) {
    if ($Refused -contains $p.Value) { Fail "port $($p.Value) is reserved for development services" }
    if (Test-Listening $p.Value) { Fail "port $($p.Value) ($($p.Key)) is in use; nothing is stopped to free it" }
}
if (Test-Path $RunDir) { Fail "run directory $RunDir already exists" }
$leftovers = @(Get-ChildItem -Path $TempRoot -Directory -Filter 'cs-e2e-*' -ErrorAction SilentlyContinue |
    Where-Object { Test-Path (Join-Path $_.FullName 'handoff.json') })
if ($leftovers.Count) { Fail "a previous run left secrets behind ($($leftovers.Name -join ', ')); run with -Recover first" }
if (-not (Test-Blank (docker ps -a -q --filter "name=^$Container$"))) { Fail "container $Container already exists" }
$present = @(Get-ChildItem Env: | Where-Object { $_.Name -match $ScrubPatterns } | ForEach-Object Name)
Write-Step "preflight ok: run $RunId; ports free; development credentials to be removed from this process: $($present.Count)"
if ($PreflightOnly) { exit 0 }

# ---------------------------------------------------------------------------------------------- run
$DevBefore = Get-DevState
$backend = $null
$pgStarted = $false
$redisStarted = $false
$exitCode = 1
try {
    foreach ($name in $present) { Remove-Item "Env:$name" -ErrorAction SilentlyContinue }

    New-Item -ItemType Directory -Path $RunDir | Out-Null
    icacls $RunDir /inheritance:r /grant:r "$($env:USERNAME):(OI)(CI)F" | Out-Null
    if ($LASTEXITCODE -ne 0) { Fail 'could not restrict the run directory ACL' }
    $Evidence = Join-Path $RunDir 'evidence'
    New-Item -ItemType Directory -Path $Evidence | Out-Null
    $DevBefore | ConvertTo-Json | Set-Content -Encoding utf8 (Join-Path $Evidence 'dev-state-before.json')

    # PostgreSQL: a fresh cluster, scram auth, loopback only
    $DbPassword = New-Secret 32
    $pw = Join-Path $RunDir 'pg.pw'
    Set-Content -LiteralPath $pw -Value $DbPassword -NoNewline -Encoding ascii
    & "$PgBin\initdb.exe" -D (Join-Path $RunDir 'pg\data') -U cs_e2e --pwfile=$pw -A scram-sha-256 -E UTF8 --no-locale *> (Join-Path $Evidence 'initdb.log')
    $initExit = $LASTEXITCODE
    Remove-Item -LiteralPath $pw -Force
    if ($initExit -ne 0) { Fail 'initdb failed' }
    & "$PgBin\pg_ctl.exe" start -D (Join-Path $RunDir 'pg\data') -w -t 60 -l (Join-Path $Evidence 'postgres.log') `
        -o "-p $($Ports.postgres) -c listen_addresses=127.0.0.1" | Out-Null
    if ($LASTEXITCODE -ne 0) { Fail 'the E2E cluster did not start' }
    $pgStarted = $true
    $env:PGPASSWORD = $DbPassword
    $psql = @("$PgBin\psql.exe", '-h', '127.0.0.1', '-p', "$($Ports.postgres)", '-U', 'cs_e2e', '-X', '-t', '-A', '-v', 'ON_ERROR_STOP=1')
    $dataDir = [string](& $psql[0] $psql[1..($psql.Length - 1)] -d postgres -c 'SHOW data_directory')
    if ((Resolve-Path $dataDir.Trim()).Path -ne (Resolve-Path (Join-Path $RunDir 'pg\data')).Path) { Fail 'port 15432 is not this run''s cluster' }
    if ([string](& $psql[0] $psql[1..($psql.Length - 1)] -d postgres -c "SELECT count(*) FROM pg_available_extensions WHERE name = 'vector'") -ne '1') {
        Fail 'pgvector is not available to the E2E cluster'
    }
    & $psql[0] $psql[1..($psql.Length - 1)] -d postgres -c "CREATE DATABASE $Database" | Out-Null
    if ($LASTEXITCODE -ne 0) { Fail 'could not create the E2E database' }
    Remove-Item Env:PGPASSWORD
    Write-Step "PostgreSQL ready: 127.0.0.1:$($Ports.postgres)/$Database (fresh cluster in the run directory)"

    # Redis: a fresh container, strictly identified
    $id = [string](docker run -d --pull never --name $Container -p "127.0.0.1:$($Ports.redis):6379" `
            --mount type=tmpfs,destination=/data $RedisImage redis-server --save '""' --appendonly no)
    $redisStarted = $true
    $id = $id.Trim()
    Start-Sleep -Seconds 2
    $inspect = [string](docker inspect $id --format '{{.Name}}|{{.Config.Image}}|{{json .HostConfig.PortBindings}}|{{json .HostConfig.Mounts}}')
    $app = [string](docker ps -q --filter 'name=^codesentinel-redis$')
    $ok = (-not [string]::IsNullOrWhiteSpace($inspect)) -and $inspect.StartsWith("/$Container|$RedisImage|") `
        -and $inspect.Contains('{"6379/tcp":[{"HostIp":"127.0.0.1","HostPort":"' + $Ports.redis + '"}]}') -and $inspect.Contains('"Type":"tmpfs"') `
        -and -not ($app -and $id.StartsWith($app))
    $ping = ([string](docker exec $Container redis-cli PING)).Trim()
    $size = ([string](docker exec $Container redis-cli DBSIZE)).Trim()
    $redisRunId = ((docker exec $Container redis-cli INFO server) | Select-String '^run_id:' | ForEach-Object { $_.Line.Split(':')[1].Trim() })
    if (-not $ok -or $ping -ne 'PONG' -or $size -ne '0' -or $redisRunId -notmatch '^[0-9a-f]{40}$') { Fail 'the Redis container failed its identity checks' }
    Set-Content -LiteralPath (Join-Path $RunDir 'redis-run-id.txt') -Value $redisRunId -NoNewline -Encoding ascii
    Write-Step "Redis ready: $Container on 127.0.0.1:$($Ports.redis) (tmpfs, empty)"

    # backend: the real application through the test-only launcher
    $env:CODESENTINEL_E2E_RUN_ID = $RunId
    $env:CODESENTINEL_E2E_RUN_DIR = $RunDir
    $env:CODESENTINEL_E2E_DB_PASSWORD = $DbPassword
    $backend = Start-Process -FilePath (Join-Path $Repo 'mvnw.cmd') -WorkingDirectory $Repo -PassThru -NoNewWindow `
        -RedirectStandardOutput (Join-Path $Evidence 'backend.log') -RedirectStandardError (Join-Path $Evidence 'backend.err.log') `
        -ArgumentList @('-o', 'spring-boot:test-run', "-Dspring-boot.run.main-class=$MainClass",
                        '-Dspring-boot.run.jvmArguments=-XX:+EnableDynamicAgentLoading')
    Remove-Item Env:CODESENTINEL_E2E_DB_PASSWORD
    $DbPassword = $null
    $handoff = Join-Path $RunDir 'handoff.json'
    $deadline = (Get-Date).AddMinutes(6)
    while (-not (Test-Path $handoff)) {
        if ($backend.HasExited) { Fail "the backend exited during startup (see $Evidence\backend.log)" }
        if ((Get-Date) -gt $deadline) { Fail 'the backend did not become ready in time' }
        Start-Sleep -Seconds 2
    }
    Write-Step 'backend ready (hand-off written)'

    # Playwright (it starts Vite on 127.0.0.1:15173 itself)
    $env:CODESENTINEL_E2E_HANDOFF = $handoff
    Push-Location $Frontend
    try {
        & npx playwright test *> (Join-Path $Evidence 'playwright.log')
        $exitCode = $LASTEXITCODE
    } finally {
        Pop-Location
    }
    Write-Step "Playwright finished with exit code $exitCode"
}
catch {
    Write-Step $_.Exception.Message
    $exitCode = 2
}
finally {
    # stop only what this run created
    if ($backend -and -not $backend.HasExited) {
        New-Item -ItemType File -Path (Join-Path $RunDir 'stop.request') -Force | Out-Null
        if (-not $backend.WaitForExit(60000)) { taskkill /PID $backend.Id /T /F | Out-Null }   # this run's own process tree
    }
    foreach ($f in 'handoff.json', 'short-token.json', 'handoff.json.tmp', 'short-token.json.tmp', 'pg.pw') {
        if (Test-Path $RunDir) { Remove-Item -LiteralPath (Join-Path $RunDir $f) -Force -ErrorAction SilentlyContinue }
    }
    foreach ($v in 'CODESENTINEL_E2E_RUN_ID', 'CODESENTINEL_E2E_RUN_DIR', 'CODESENTINEL_E2E_DB_PASSWORD', 'CODESENTINEL_E2E_HANDOFF', 'PGPASSWORD') {
        Remove-Item "Env:$v" -ErrorAction SilentlyContinue
    }
    if ($redisStarted) {
        docker logs $Container *> (Join-Path $RunDir 'evidence\redis.log')
        docker stop $Container | Out-Null                    # kept (stopped) for evidence, like earlier phases
    }
    if ($pgStarted) { & "$PgBin\pg_ctl.exe" stop -D (Join-Path $RunDir 'pg\data') -m fast -w | Out-Null }

    if (Test-Path $RunDir) {
        $ev = Join-Path $RunDir 'evidence'
        $leaks = @(Get-ChildItem $ev -File -ErrorAction SilentlyContinue | Select-String -Pattern 'eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.' -List | ForEach-Object Filename)
        if ($leaks.Count) { Write-Step "WARNING: JWT-shaped text found in: $($leaks -join ', ')"; $exitCode = 3 }
        $DevAfter = Get-DevState
        $DevAfter | ConvertTo-Json | Set-Content -Encoding utf8 (Join-Path $ev 'dev-state-after.json')
        $same = ($DevBefore.postgres5432 -eq $DevAfter.postgres5432) -and ($DevBefore.redis6380.Split(' ')[0] -eq $DevAfter.redis6380.Split(' ')[0]) `
            -and ($DevBefore.vite5173 -eq $DevAfter.vite5173) -and ($DevBefore.gitHead -eq $DevAfter.gitHead) -and ($DevBefore.gitStatus -eq $DevAfter.gitStatus)
        Write-Step "development services and repository unchanged: $same"
        if (-not $same) { $exitCode = 4 }
        Write-Step "evidence: $ev"
    }
}
exit $exitCode
