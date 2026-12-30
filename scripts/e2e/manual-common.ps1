<#
  Shared helpers for the MANUAL exploration session (start-manual.ps1, stop-manual.ps1, manual-token.ps1).
  Dot-sourced only. It reuses the naming, ports and refusals of run-e2e.ps1 (the automated orchestrator) and never
  touches anything that is not recorded in this session's own manual-session.json.
#>

$ErrorActionPreference = 'Continue'
Set-StrictMode -Version 3

$Repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$Frontend = Join-Path $Repo 'frontend'
$TempRoot = [System.IO.Path]::GetTempPath().TrimEnd('\')
$PgBin = 'C:\Program Files\PostgreSQL\19\bin'
$Chrome = 'C:\Program Files\Google\Chrome\Application\chrome.exe'
$RedisImage = 'redis:7.4-alpine'
$Ports = [ordered]@{ vite = 15173; app = 18080; management = 18081; postgres = 15432; redis = 16379 }
$Refused = @(5432, 55432, 6379, 6380, 56379, 8080, 8081)
$MainClass = 'io.github.syedayan990.codesentinel.e2e.E2eBackendApplication'
$ScrubPatterns = '^(OPENAI_|SPRING_AI_|GITHUB_|GH_TOKEN$|DB_URL$|DB_USERNAME$|DB_PASSWORD$|REDIS_PASSWORD$|SPRING_DATASOURCE_|SPRING_DATA_REDIS_|JWT_SECRET$|TOKEN_ENC_KEY$|TOKEN_ENCRYPTION_KEY$|APP_GITHUB_|APP_JWT_|PGPASSWORD$)'
$RunDirPattern = '^cs-e2e-\d{8}-\d{6}-[a-f0-9]{6}$'
$SessionFile = 'manual-session.json'
$StopRequest = 'manual-stop.request'
$SecretFiles = @('handoff.json', 'short-token.json', 'handoff.json.tmp', 'short-token.json.tmp', 'pg.pw')
$JwtPattern = 'eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.'

function Fail([string] $Message) { throw "manual session refused: $Message" }
function Write-Step([string] $Message) { Write-Host "[manual] $Message" }
function Test-Blank($Value) { [string]::IsNullOrWhiteSpace(($Value | Out-String)) }

function Get-RandomBytes([int] $Count) {
    $b = New-Object byte[] $Count
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($b) } finally { $rng.Dispose() }
    if (@($b | Where-Object { $_ -ne 0 }).Count -eq 0) { Fail 'the random generator returned only zero bytes' }
    , $b
}

function New-RunId {
    $bytes = Get-RandomBytes 3
    (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + (($bytes | ForEach-Object { $_.ToString('x2') }) -join '')
}

function New-Secret([int] $Bytes) {
    $b = Get-RandomBytes $Bytes
    [Convert]::ToBase64String($b).Replace('+', 'A').Replace('/', 'B').Replace('=', '')
}

function Test-Listening([int] $Port) {
    @(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue).Count -gt 0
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

# A recorded process is "ours" only if the PID is alive AND its start time matches what we recorded (no PID reuse).
function Get-OwnedProcess($Pid_, $StartTicks) {
    if (-not $Pid_) { return $null }
    $p = Get-Process -Id $Pid_ -ErrorAction SilentlyContinue
    if ($null -eq $p) { return $null }
    try { if ($p.StartTime.ToUniversalTime().Ticks -ne [long]$StartTicks) { return $null } } catch { return $null }
    $p
}

function Get-StartTicks($Process) { $Process.StartTime.ToUniversalTime().Ticks }

function Read-Session([string] $RunDir) {
    $f = Join-Path $RunDir $SessionFile
    if (-not (Test-Path $f)) { return $null }
    Get-Content -Raw -LiteralPath $f | ConvertFrom-Json
}

function Write-Session([string] $RunDir, $Session) {
    $Session | ConvertTo-Json -Depth 5 | Set-Content -Encoding utf8 -LiteralPath (Join-Path $RunDir $SessionFile)
}

# Manual sessions not yet marked stopped (newest first).
function Get-ActiveManualSessions {
    @(Get-ChildItem -Path $TempRoot -Directory -Filter 'cs-e2e-*' -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match $RunDirPattern -and (Test-Path (Join-Path $_.FullName $SessionFile)) } |
        Sort-Object Name -Descending |
        ForEach-Object { $s = Read-Session $_.FullName; if ($s -and $s.status -ne 'stopped') { $s } })
}

<#
  Stops exactly the resources recorded in this session, each verified before it is touched, then deletes the secret
  files, scans the logs for JWT-shaped text and compares the development state. Safe to call more than once.
#>
function Stop-ManualResources($Session) {
    $runDir = $Session.runDir
    if ((Split-Path $runDir -Leaf) -notmatch $RunDirPattern -or (Split-Path $runDir -Parent) -ne $TempRoot) { Fail 'recorded run directory is not a cs-e2e directory under the temp folder' }
    $ev = Join-Path $runDir 'evidence'

    # 1. Chrome (only the instance launched with this session's own profile)
    $chrome = Get-OwnedProcess $Session.chromePid $Session.chromeStart
    if ($chrome) { Write-Step 'closing the session Chrome window'; taskkill /PID $chrome.Id /T /F 2>$null | Out-Null }

    # 2. Vite
    $vite = Get-OwnedProcess $Session.vitePid $Session.viteStart
    if ($vite) { Write-Step 'stopping Vite (15173)'; taskkill /PID $vite.Id /T /F 2>$null | Out-Null }

    # 3. backend: graceful stop through the harness stop file, then this session's own process tree only
    $backend = Get-OwnedProcess $Session.backendPid $Session.backendStart
    New-Item -ItemType File -Path (Join-Path $runDir 'stop.request') -Force | Out-Null
    if ($backend) {
        Write-Step 'stopping the backend (18080/18081)'
        if (-not $backend.WaitForExit(60000)) { taskkill /PID $backend.Id /T /F 2>$null | Out-Null }
    }
    $deadline = (Get-Date).AddSeconds(30)
    while (((Test-Listening $Ports.app) -or (Test-Listening $Ports.management)) -and (Get-Date) -lt $deadline) { Start-Sleep -Milliseconds 500 }

    # 4. secrets
    foreach ($f in $SecretFiles + @('reissue.request')) { Remove-Item -LiteralPath (Join-Path $runDir $f) -Force -ErrorAction SilentlyContinue }

    # 5. Redis container (name must match this run; removed: tmpfs, nothing to keep)
    $name = $Session.container
    if ($name -eq ('cs-e2e-' + $Session.runId) -and -not (Test-Blank (docker ps -a -q --filter "name=^$name$"))) {
        Write-Step "removing Redis container $name"
        docker logs $name *> (Join-Path $ev 'redis.log')
        docker stop $name 2>$null | Out-Null
        docker rm $name 2>$null | Out-Null
    }

    # 6. PostgreSQL cluster in the run directory
    $data = Join-Path $runDir 'pg\data'
    if (Test-Path (Join-Path $data 'postmaster.pid')) {
        Write-Step 'stopping the disposable PostgreSQL cluster (15432)'
        & "$PgBin\pg_ctl.exe" stop -D $data -m fast -w 2>$null | Out-Null
    }

    # 7. clipboard: clear it only if it still holds a JWT copied by manual-token.ps1
    try { if ((Get-Clipboard -Raw -ErrorAction Stop) -match "^$JwtPattern") { Set-Clipboard -Value ' '; Write-Step 'cleared a test token from the clipboard' } } catch { }

    # 8. evidence checks
    $leaks = @(Get-ChildItem $ev -File -ErrorAction SilentlyContinue | Select-String -Pattern $JwtPattern -List | ForEach-Object Filename)
    if ($leaks.Count) { Write-Step "WARNING: JWT-shaped text found in: $($leaks -join ', ')" } else { Write-Step 'logs scanned: no JWT-shaped text' }
    $before = $Session.devBefore
    $after = Get-DevState
    $after | ConvertTo-Json | Set-Content -Encoding utf8 (Join-Path $ev 'dev-state-after.json')
    $same = ($null -ne $before) -and ($before.postgres5432 -eq $after.postgres5432) -and ($before.redis6380.Split(' ')[0] -eq $after.redis6380.Split(' ')[0]) `
        -and ($before.vite5173 -eq $after.vite5173) -and ($before.gitHead -eq $after.gitHead) -and ($before.gitStatus -eq $after.gitStatus)
    Write-Step "development PostgreSQL 5432 / Redis 6380 / Vite 5173 / git HEAD+status unchanged: $same"

    $busy = @($Ports.GetEnumerator() | Where-Object { Test-Listening $_.Value } | ForEach-Object { "$($_.Key)=$($_.Value)" })
    if ($busy.Count) { Write-Step "WARNING: still listening: $($busy -join ', ')" } else { Write-Step 'all session ports are free (15173, 18080, 18081, 15432, 16379)' }

    $Session.status = 'stopped'
    $Session | Add-Member -NotePropertyName stoppedAt -NotePropertyValue (Get-Date).ToString('o') -Force
    Write-Session $runDir $Session
    Write-Step "evidence kept in $ev"
}
