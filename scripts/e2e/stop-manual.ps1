<#
.SYNOPSIS
  Stops the MANUAL exploration session started by start-manual.ps1, and nothing else.

.DESCRIPTION
  Finds the session recorded as active in <temp>\cs-e2e-<run>\manual-session.json.
    - If its supervisor (start-manual.ps1) is still running, it writes manual-stop.request and waits for the
      supervisor to shut everything down itself.
    - If the supervisor is gone (window closed, crash), it performs the same cleanup directly.
  Only resources recorded for that session are touched, each verified first (process PID + start time, the
  cs-e2e-<run> container name, the cluster inside the run directory). Development PostgreSQL 5432, Redis 6380,
  Vite 5173 and the app on 8080 are never touched. Nothing in the repository is changed.

.PARAMETER PreflightOnly
  Shows what would be stopped and exits without stopping anything.
#>
param([switch] $PreflightOnly)

. (Join-Path $PSScriptRoot 'manual-common.ps1')

$sessions = @(Get-ActiveManualSessions)
if (-not $sessions.Count) {
    Write-Step 'no active manual session recorded; nothing to stop'
    exit 0
}
$exitCode = 0
foreach ($s in $sessions) {
    $supervisor = Get-OwnedProcess $s.supervisorPid $s.supervisorStart
    $live = @(
        $(if (Get-OwnedProcess $s.backendPid $s.backendStart) { 'backend' }),
        $(if (Get-OwnedProcess $s.vitePid $s.viteStart) { 'vite' }),
        $(if (Get-OwnedProcess $s.chromePid $s.chromeStart) { 'chrome' }),
        $(if ($supervisor) { 'supervisor' })) | Where-Object { $_ }
    Write-Step "session $($s.runId) [$($s.status)]: live processes: $(if ($live) { $live -join ', ' } else { 'none' })"
    if ($PreflightOnly) { continue }

    if ($supervisor) {
        New-Item -ItemType File -Path (Join-Path $s.runDir $StopRequest) -Force | Out-Null
        Write-Step 'stop requested; waiting for start-manual.ps1 to shut the session down'
        if (-not $supervisor.WaitForExit(180000)) { Write-Step 'the supervisor did not finish in time; cleaning up directly' }
    }
    $after = Read-Session $s.runDir
    if ($after.status -ne 'stopped') {
        Write-Step 'cleaning up directly'
        Stop-ManualResources $after
    }
    Remove-Item -LiteralPath (Join-Path $s.runDir $StopRequest) -Force -ErrorAction SilentlyContinue
    $final = Read-Session $s.runDir
    Write-Step "session $($s.runId): $($final.status)"
    if ($final.status -ne 'stopped') { $exitCode = 1 }
    $busy = @($Ports.GetEnumerator() | Where-Object { Test-Listening $_.Value } | ForEach-Object { "$($_.Key)=$($_.Value)" })
    if ($busy.Count) { Write-Step "WARNING: still listening: $($busy -join ', ')"; $exitCode = 1 }
    if (@(Get-ChildItem $s.runDir -File -ErrorAction SilentlyContinue | Where-Object { $SecretFiles -contains $_.Name }).Count) {
        Write-Step 'WARNING: a secret hand-off file is still present'; $exitCode = 1
    }
}
exit $exitCode
