<#
.SYNOPSIS
  MANUAL exploration of CodeSentinel AI in a visible Chrome window, on the same isolated stack as the browser E2E
  harness (run-e2e.ps1): fresh disposable PostgreSQL + Redis, the real Spring Boot application through the test-only
  E2eBackendApplication launcher (egress guard armed, fake GitHub and fake OpenAI on loopback, seeded test users), and
  Vite on 127.0.0.1:15173. No Playwright, no automated scenario.

.DESCRIPTION
  This script is the session SUPERVISOR: it stays in the foreground and keeps everything running until
    - scripts\e2e\stop-manual.ps1 is run (it writes manual-stop.request into the run directory), or
    - Ctrl+C is pressed in this window, or
    - the backend or Vite exits on its own.
  It then stops exactly what it created (recorded with PID + start time in <run>\manual-session.json).

  Ports: Vite 15173, app 18080, management 18081 (never proxied by Vite), PostgreSQL 15432, Redis 16379.
  It never touches PostgreSQL 5432, Redis 6379/6380, the dev server on 5173 or the app on 8080, never runs
  mvnw clean, never pulls an image, and never prints a token or password.

  Sign-in: run scripts\e2e\manual-token.ps1 -User e2e-user (copies a test JWT to the clipboard without printing it),
  then paste it into the "access token" field on the login page.

.PARAMETER PreflightOnly
  Runs the safety preconditions and exits without creating anything.

.PARAMETER NoChrome
  Does not open Chrome; the URL is printed instead.
#>
param(
    [switch] $PreflightOnly,
    [switch] $NoChrome
)

. (Join-Path $PSScriptRoot 'manual-common.ps1')

# ---------------------------------------------------------------------------------------------- preflight
$RunId = New-RunId
if ($RunId -notmatch '^\d{8}-\d{6}-[a-f0-9]{6}$') { Fail 'could not generate a run id' }
$RunDir = Join-Path $TempRoot "cs-e2e-$RunId"
$Database = 'e2e_' + $RunId.Replace('-', '_') + '_migration_test'
$Container = "cs-e2e-$RunId"
$ViteUrl = "http://127.0.0.1:$($Ports.vite)"
$LoginUrl = "$ViteUrl/#/login"

foreach ($tool in "$PgBin\initdb.exe", "$PgBin\pg_ctl.exe", "$PgBin\psql.exe", "$Repo\mvnw.cmd", (Join-Path $Frontend 'node_modules\vite\bin\vite.js')) {
    if (-not (Test-Path $tool)) { Fail "missing $tool" }
}
if (-not $NoChrome -and -not (Test-Path $Chrome)) { Fail "missing $Chrome (use -NoChrome to open the URL yourself)" }
foreach ($cmd in 'docker', 'node', 'git') { if (-not (Get-Command $cmd -ErrorAction SilentlyContinue)) { Fail "missing $cmd" } }
if (Test-Blank (docker image inspect $RedisImage --format '{{.Id}}' 2>$null)) { Fail "the local image $RedisImage is missing (no pull is attempted)" }
foreach ($p in $Ports.GetEnumerator()) {
    if ($Refused -contains $p.Value) { Fail "port $($p.Value) is reserved for development services" }
    if (Test-Listening $p.Value) { Fail "port $($p.Value) ($($p.Key)) is in use; nothing is stopped to free it" }
}
$active = @(Get-ActiveManualSessions)
if ($active.Count) { Fail "a manual session is already recorded as active ($($active[0].runId)); run stop-manual.ps1 first" }
if (Test-Path $RunDir) { Fail "run directory $RunDir already exists" }
$leftovers = @(Get-ChildItem -Path $TempRoot -Directory -Filter 'cs-e2e-*' -ErrorAction SilentlyContinue |
    Where-Object { Test-Path (Join-Path $_.FullName 'handoff.json') })
if ($leftovers.Count) { Fail "a previous run left secrets behind ($($leftovers.Name -join ', ')); run run-e2e.ps1 -Recover or stop-manual.ps1 first" }
if (-not (Test-Blank (docker ps -a -q --filter "name=^$Container$"))) { Fail "container $Container already exists" }
$present = @(Get-ChildItem Env: | Where-Object { $_.Name -match $ScrubPatterns } | ForEach-Object Name)
Write-Step "preflight ok: run $RunId; ports 15173/18080/18081/15432/16379 free; development credentials to be removed from this process: $($present.Count)"
if ($PreflightOnly) { exit 0 }

# ---------------------------------------------------------------------------------------------- start
$Session = [pscustomobject]@{
    version = 1; runId = $RunId; runDir = $RunDir; status = 'starting'; startedAt = (Get-Date).ToString('o')
    supervisorPid = $PID; supervisorStart = (Get-StartTicks (Get-Process -Id $PID))
    container = $Container; database = $Database; url = $LoginUrl
    backendPid = $null; backendStart = $null; vitePid = $null; viteStart = $null; chromePid = $null; chromeStart = $null
    devBefore = $null
}
$exitCode = 0
try {
    foreach ($name in $present) { Remove-Item "Env:$name" -ErrorAction SilentlyContinue }

    New-Item -ItemType Directory -Path $RunDir | Out-Null
    icacls $RunDir /inheritance:r /grant:r "$($env:USERNAME):(OI)(CI)F" | Out-Null
    if ($LASTEXITCODE -ne 0) { Fail 'could not restrict the run directory ACL' }
    $Evidence = Join-Path $RunDir 'evidence'
    New-Item -ItemType Directory -Path $Evidence | Out-Null
    $Session.devBefore = Get-DevState
    $Session.devBefore | ConvertTo-Json | Set-Content -Encoding utf8 (Join-Path $Evidence 'dev-state-before.json')
    Write-Session $RunDir $Session

    # PostgreSQL: a fresh cluster, scram auth, loopback only (same as run-e2e.ps1)
    $DbPassword = New-Secret 32
    $pw = Join-Path $RunDir 'pg.pw'
    Set-Content -LiteralPath $pw -Value $DbPassword -NoNewline -Encoding ascii
    & "$PgBin\initdb.exe" -D (Join-Path $RunDir 'pg\data') -U cs_e2e --pwfile=$pw -A scram-sha-256 -E UTF8 --no-locale *> (Join-Path $Evidence 'initdb.log')
    $initExit = $LASTEXITCODE
    Remove-Item -LiteralPath $pw -Force
    if ($initExit -ne 0) { Fail 'initdb failed' }
    # Not piped: the postmaster inherits pg_ctl's stdout, so a pipe would never close and this call would hang.
    # Wait for pg_ctl itself only (Start-Process -Wait would also wait for the postmaster).
    $pgCtl = Start-Process -FilePath "$PgBin\pg_ctl.exe" -PassThru -NoNewWindow `
        -RedirectStandardOutput (Join-Path $Evidence 'pg_ctl.log') -RedirectStandardError (Join-Path $Evidence 'pg_ctl.err.log') `
        -ArgumentList @('start', '-D', "`"$(Join-Path $RunDir 'pg\data')`"", '-w', '-t', '60', '-l', "`"$(Join-Path $Evidence 'postgres.log')`"",
                        '-o', "`"-p $($Ports.postgres) -c listen_addresses=127.0.0.1`"")
    $null = $pgCtl.Handle                                   # PS 5.1: needed for ExitCode to be populated
    if (-not $pgCtl.WaitForExit(90000) -or $pgCtl.ExitCode -ne 0) { Fail 'the disposable cluster did not start' }
    $env:PGPASSWORD = $DbPassword
    $psql = @("$PgBin\psql.exe", '-h', '127.0.0.1', '-p', "$($Ports.postgres)", '-U', 'cs_e2e', '-X', '-t', '-A', '-v', 'ON_ERROR_STOP=1')
    $dataDir = [string](& $psql[0] $psql[1..($psql.Length - 1)] -d postgres -c 'SHOW data_directory')
    if ((Resolve-Path $dataDir.Trim()).Path -ne (Resolve-Path (Join-Path $RunDir 'pg\data')).Path) { Fail 'port 15432 is not this session''s cluster' }
    if ([string](& $psql[0] $psql[1..($psql.Length - 1)] -d postgres -c "SELECT count(*) FROM pg_available_extensions WHERE name = 'vector'") -ne '1') {
        Fail 'pgvector is not available to the disposable cluster'
    }
    & $psql[0] $psql[1..($psql.Length - 1)] -d postgres -c "CREATE DATABASE $Database" | Out-Null
    if ($LASTEXITCODE -ne 0) { Fail 'could not create the session database' }
    Remove-Item Env:PGPASSWORD
    Write-Step "PostgreSQL ready: 127.0.0.1:$($Ports.postgres)/$Database (fresh cluster in the run directory)"

    # Redis: a fresh container, strictly identified (same checks as run-e2e.ps1)
    $id = [string](docker run -d --pull never --name $Container -p "127.0.0.1:$($Ports.redis):6379" `
            --mount type=tmpfs,destination=/data $RedisImage redis-server --save '""' --appendonly no)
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

    # backend: the real application through the test-only launcher (egress guard, fakes, seed, safety checks)
    $env:CODESENTINEL_E2E_RUN_ID = $RunId
    $env:CODESENTINEL_E2E_RUN_DIR = $RunDir
    $env:CODESENTINEL_E2E_DB_PASSWORD = $DbPassword
    $env:CODESENTINEL_E2E_MANUAL = '1'                     # enables only the file-based token re-issue
    $backend = Start-Process -FilePath (Join-Path $Repo 'mvnw.cmd') -WorkingDirectory $Repo -PassThru -NoNewWindow `
        -RedirectStandardOutput (Join-Path $Evidence 'backend.log') -RedirectStandardError (Join-Path $Evidence 'backend.err.log') `
        -ArgumentList @('-o', 'spring-boot:test-run', "-Dspring-boot.run.main-class=$MainClass",
                        '-Dspring-boot.run.jvmArguments=-XX:+EnableDynamicAgentLoading')
    foreach ($v in 'CODESENTINEL_E2E_DB_PASSWORD', 'CODESENTINEL_E2E_MANUAL', 'CODESENTINEL_E2E_RUN_ID', 'CODESENTINEL_E2E_RUN_DIR') { Remove-Item "Env:$v" -ErrorAction SilentlyContinue }
    $DbPassword = $null
    $Session.backendPid = $backend.Id; $Session.backendStart = Get-StartTicks $backend
    Write-Session $RunDir $Session
    Write-Step 'backend starting (compiles test classes offline, then runs the egress self-test; this takes a minute or two)'
    $handoff = Join-Path $RunDir 'handoff.json'
    $deadline = (Get-Date).AddMinutes(8)
    while (-not (Test-Path $handoff)) {
        if ($backend.HasExited) { Fail "the backend exited during startup (see $Evidence\backend.log)" }
        # the JVM can stay alive after a refused start (non-daemon threads), so watch the log as well
        $startErr = Select-String -LiteralPath (Join-Path $Evidence 'backend.log') -Pattern 'Application run failed|E2E safety guard refused|E2E harness refused|BUILD FAILURE' -List -ErrorAction SilentlyContinue
        if ($startErr) { Fail "the backend failed during startup (see $Evidence\backend.log)" }
        if ((Get-Date) -gt $deadline) { Fail 'the backend did not become ready in time' }
        Start-Sleep -Seconds 2
    }
    Write-Step 'backend ready: 127.0.0.1:18080 (seeded users, egress guard armed, fake GitHub/OpenAI)'

    # Vite: same command and environment as playwright.config.js webServer; proxies only /api to 18080
    # --bypass-lock: Vite 8 allows one dev server per project and a developer's own may be on 5173 (never touched);
    # the wrapper config moves this server's dependency cache into the run directory so the two never share it.
    $env:CODESENTINEL_E2E_RUN_DIR = $RunDir                # read by vite.manual.config.mjs; not a secret
    $env:VITE_BACKEND_ORIGIN = "http://127.0.0.1:$($Ports.app)"
    $env:VITE_OAUTH_START_URL = "http://127.0.0.1:$($Ports.app)/oauth2/authorization/github"
    $env:VITE_E2E_TOKEN_LOGIN = 'true'   # test harness only: shows the token sign-in form (normal builds never do)
    $vite = Start-Process -FilePath (Get-Command node).Source -WorkingDirectory $Frontend -PassThru -NoNewWindow `
        -RedirectStandardOutput (Join-Path $Evidence 'vite.log') -RedirectStandardError (Join-Path $Evidence 'vite.err.log') `
        -ArgumentList @('./node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', "$($Ports.vite)", '--strictPort',
                        '--config', "`"$(Join-Path $PSScriptRoot 'vite.manual.config.mjs')`"", '--bypass-lock')
    Remove-Item Env:VITE_BACKEND_ORIGIN, Env:VITE_OAUTH_START_URL, Env:VITE_E2E_TOKEN_LOGIN, Env:CODESENTINEL_E2E_RUN_DIR -ErrorAction SilentlyContinue
    $Session.vitePid = $vite.Id; $Session.viteStart = Get-StartTicks $vite
    Write-Session $RunDir $Session
    $deadline = (Get-Date).AddSeconds(60)
    $up = $false
    while (-not $up) {
        if ($vite.HasExited) { Fail "Vite exited during startup (see $Evidence\vite.err.log)" }
        if ((Get-Date) -gt $deadline) { Fail 'Vite did not become ready in time' }
        try { $up = (Invoke-WebRequest -UseBasicParsing -Uri "$ViteUrl/" -TimeoutSec 3).StatusCode -eq 200 } catch { Start-Sleep -Seconds 1 }
    }

    # wiring checks: /api reaches the backend (401 without a token); the management port is NOT reachable through Vite
    $apiStatus = 0
    try { $apiStatus = (Invoke-WebRequest -UseBasicParsing -Uri "$ViteUrl/api/repos" -TimeoutSec 10).StatusCode } catch { $apiStatus = [int]$_.Exception.Response.StatusCode }
    if ($apiStatus -ne 401) { Fail "Vite /api proxy check expected 401 without a token, got $apiStatus" }
    $mgmt = ''
    try { $mgmt = (Invoke-WebRequest -UseBasicParsing -Uri "$ViteUrl/actuator/health" -TimeoutSec 5).Content } catch { }
    if ($mgmt -match '"status"\s*:') { Fail 'actuator content is reachable through Vite' }
    Write-Step "Vite ready: $ViteUrl (proxies /api -> 18080 only; /api without token = 401; actuator not proxied)"

    # Chrome: visible window with a throw-away profile inside the run directory (no extensions, no saved data)
    if (-not $NoChrome) {
        $chromeProfile = Join-Path $RunDir 'chrome-profile'
        $chromeProc = Start-Process -FilePath $Chrome -PassThru -ArgumentList @("--user-data-dir=`"$chromeProfile`"", '--no-first-run',
            '--no-default-browser-check', '--disable-sync', '--new-window', $LoginUrl)
        $Session.chromePid = $chromeProc.Id; $Session.chromeStart = Get-StartTicks $chromeProc
    }
    $Session.status = 'running'
    Write-Session $RunDir $Session

    Write-Host ''
    Write-Step '================ MANUAL SESSION READY ================'
    Write-Step "URL:       $LoginUrl"
    Write-Step 'Sign in:   scripts\e2e\manual-token.ps1 -User e2e-user   (copies the token to the clipboard; never printed)'
    Write-Step '           then paste it into "Paste the access token" and press Continue'
    Write-Step 'Stop:      scripts\e2e\stop-manual.ps1   (or Ctrl+C in this window)'
    Write-Step "Run dir:   $RunDir"
    Write-Step '======================================================'

    # supervise until asked to stop
    $stopFile = Join-Path $RunDir $StopRequest
    while ($true) {
        if (Test-Path $stopFile) { Write-Step 'stop requested'; break }
        if ($backend.HasExited) { Write-Step "the backend exited on its own (see $Evidence\backend.log)"; $exitCode = 2; break }
        if ($vite.HasExited) { Write-Step "Vite exited on its own (see $Evidence\vite.err.log)"; $exitCode = 2; break }
        Start-Sleep -Seconds 2
    }
}
catch {
    Write-Step $_.Exception.Message
    $exitCode = 2
}
finally {
    foreach ($v in 'CODESENTINEL_E2E_RUN_ID', 'CODESENTINEL_E2E_RUN_DIR', 'CODESENTINEL_E2E_DB_PASSWORD', 'CODESENTINEL_E2E_MANUAL', 'PGPASSWORD',
                   'VITE_BACKEND_ORIGIN', 'VITE_OAUTH_START_URL', 'VITE_E2E_TOKEN_LOGIN') {
        Remove-Item "Env:$v" -ErrorAction SilentlyContinue
    }
    if (Test-Path $RunDir) {
        Write-Step 'shutting down this session''s resources'
        Stop-ManualResources $Session
        Remove-Item -LiteralPath (Join-Path $RunDir $StopRequest) -Force -ErrorAction SilentlyContinue
    }
}
exit $exitCode
