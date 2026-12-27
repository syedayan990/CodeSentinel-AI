<#
.SYNOPSIS
  Copies a seeded test user's CodeSentinel JWT for the active MANUAL session to the clipboard. The token is never
  printed, logged, put in a URL, an environment variable or a command line.

.DESCRIPTION
  Reads the owner-only hand-off file the test backend wrote into the restricted run directory. Test tokens expire
  after 30 minutes (the session's normal JWT expiry, unchanged). With -Reissue the backend issues fresh tokens for
  every seeded user (file request in the run directory, no HTTP endpoint) before the copy.
  Paste the token into the "Paste the access token" field of the login page, then press Continue.
  stop-manual.ps1 clears the clipboard if it still holds a test token.

.PARAMETER User
  Seeded login. e2e-user (full scopes) is the main exploration account; e2e-limited has only read:user (shows the
  scope-upgrade path); e2e-other is a second user for ownership/isolation checks.

.PARAMETER Reissue
  Ask the backend for fresh tokens first (use when the previous one expired).
#>
param(
    [ValidatePattern('^e2e-[a-z]+$')] [string] $User = 'e2e-user',
    [switch] $Reissue
)

. (Join-Path $PSScriptRoot 'manual-common.ps1')

$s = @(Get-ActiveManualSessions | Where-Object { $_.status -eq 'running' })
if ($s.Count -ne 1) { Fail 'exactly one running manual session is required (start-manual.ps1)' }
$s = $s[0]
if (-not (Get-OwnedProcess $s.backendPid $s.backendStart)) { Fail 'the session backend is not running' }
$handoff = Join-Path $s.runDir 'handoff.json'
if (-not (Test-Path $handoff)) { Fail 'the hand-off file is missing' }

if ($Reissue) {
    $before = (Get-Item $handoff).LastWriteTimeUtc
    New-Item -ItemType File -Path (Join-Path $s.runDir 'reissue.request') -Force | Out-Null
    $deadline = (Get-Date).AddSeconds(20)
    while ((Test-Path (Join-Path $s.runDir 'reissue.request')) -or ((Get-Item $handoff -ErrorAction SilentlyContinue).LastWriteTimeUtc -le $before)) {
        if ((Get-Date) -gt $deadline) { Fail 'the backend did not re-issue the tokens' }
        Start-Sleep -Milliseconds 300
    }
    Write-Step 'fresh tokens issued'
}

try { $data = Get-Content -Raw -LiteralPath $handoff | ConvertFrom-Json } catch { Fail 'could not read the hand-off file' }
$entry = $data.users.PSObject.Properties[$User]
if ($null -eq $entry) { Fail "no seeded user $User (seeded: $(($data.users.PSObject.Properties.Name) -join ', '))" }
$token = [string]$entry.Value.token
if ($token -notmatch "^$JwtPattern") { Fail 'the hand-off entry is not a JWT' }

# expiry for display only (the backend verifies the token on every request)
$expires = 'unknown'
try {
    $p = $token.Split('.')[1].Replace('-', '+').Replace('_', '/')
    $p = $p.PadRight($p.Length + (4 - $p.Length % 4) % 4, '=')
    $exp = ([System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($p)) | ConvertFrom-Json).exp
    $expires = [DateTimeOffset]::FromUnixTimeSeconds([long]$exp).LocalDateTime.ToString('HH:mm:ss')
} catch { }

Set-Clipboard -Value $token
$token = $null; $data = $null; $entry = $null
Write-Step "token for $User copied to the clipboard (not shown); expires at $expires local time"
Write-Step "paste it into 'Paste the access token' at $($s.url) and press Continue"
