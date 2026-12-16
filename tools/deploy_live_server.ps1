# deploy_live_server.ps1 - update standalone v2 live server D:\server_v2 (NEVER touches legacy D:\server).
#
# RUN ONLY WHEN THE OWNER EXPLICITLY ASKS FOR A LIVE DEPLOYMENT.
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\deploy_live_server.ps1 -Confirm -WipeWorld

param(
    [string]$ServerDir = 'D:\server_v2',
    [switch]$Confirm,
    [switch]$WipeWorld,
    [switch]$Start,
    [int]$StartTimeoutSec = 240
)

$ErrorActionPreference = 'Continue'

if (-not $Confirm) {
    Write-Host '[REFUSED] Live deployment requires -Confirm (only on the owner''s explicit request).'
    exit 2
}
if (-not (Test-Path -LiteralPath $ServerDir)) {
    Write-Host "[FAIL] Server directory not found: $ServerDir"
    exit 1
}

$listen = Get-NetTCPConnection -LocalPort 25565 -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
if ($listen) {
    Write-Host "[REFUSED] Port 25565 is listening (PID $($listen.OwningProcess)). Stop the server with /stop first; this script never kills processes."
    exit 3
}

$metaPath = Join-Path $ServerDir 'config\starfall_build_meta.json'
$oldVer = 'unknown'
if (Test-Path -LiteralPath $metaPath) {
    try { $oldVer = (Get-Content -LiteralPath $metaPath -Raw -Encoding UTF8 | ConvertFrom-Json).version } catch { $oldVer = 'unknown' }
}
Write-Host "[INFO] Current live v2 version: $oldVer"

if ($WipeWorld) {
    $ts = Get-Date -Format 'yyyyMMdd_HHmmss'
    $safeVer = ($oldVer -replace '[^0-9A-Za-z]', '')
    $bakRoot = Join-Path $ServerDir "_world_backups\world_v$($safeVer)_$ts"
    New-Item -ItemType Directory -Path $bakRoot -Force | Out-Null
    foreach ($w in @('world', 'world_nether', 'world_the_end')) {
        $wp = Join-Path $ServerDir $w
        if (Test-Path -LiteralPath $wp) {
            Move-Item -LiteralPath $wp -Destination (Join-Path $bakRoot $w) -Force
            Write-Host "[OK] Backed up $wp -> $bakRoot\$w"
        }
    }
}

$updater = Join-Path $ServerDir 'tools\update_server.ps1'
if (-not (Test-Path -LiteralPath $updater)) { $updater = Join-Path $ServerDir 'update_server.ps1' }
if (-not (Test-Path -LiteralPath $updater)) {
    Write-Host "[FAIL] update_server.ps1 not found under $ServerDir"
    exit 1
}
& powershell.exe -NoProfile -ExecutionPolicy Bypass -File $updater -ServerDir $ServerDir
if ($LASTEXITCODE -ne 0) {
    Write-Host "[FAIL] update_server.ps1 exited with $LASTEXITCODE"
    exit 1
}

$newVer = 'unknown'
if (Test-Path -LiteralPath $metaPath) {
    try { $newVer = (Get-Content -LiteralPath $metaPath -Raw -Encoding UTF8 | ConvertFrom-Json).version } catch { $newVer = 'unknown' }
}
Write-Host "[OK] Live v2 server files updated: $oldVer -> $newVer"

if (-not $Start) {
    Write-Host '[INFO] Not starting the server (-Start not given). Launch serverstart.bat / run.bat manually when ready.'
    exit 0
}

$launcher = Join-Path $ServerDir 'serverstart.bat'
if (-not (Test-Path -LiteralPath $launcher)) { $launcher = Join-Path $ServerDir 'run.bat' }
$logPath = Join-Path $ServerDir 'logs\latest.log'
$startedAt = Get-Date
$proc = Start-Process -FilePath 'cmd.exe' -ArgumentList '/c', (Split-Path -Leaf $launcher) -WorkingDirectory $ServerDir -PassThru
Write-Host "[INFO] Launched $launcher (cmd.exe PID $($proc.Id)); waiting for Done + port 25565..."
$deadline = (Get-Date).AddSeconds($StartTimeoutSec)
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 3
    $l = Get-NetTCPConnection -LocalPort 25565 -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    $done = $false
    if (Test-Path -LiteralPath $logPath) {
        $item = Get-Item -LiteralPath $logPath
        if ($item.LastWriteTime -ge $startedAt) {
            $done = [bool](Select-String -LiteralPath $logPath -Pattern 'Done \([0-9.]+s\)! For help' -Quiet)
        }
    }
    if ($l -and $done) {
        Write-Host "[ONLINE] v$newVer listening on 25565 (java PID $($l.OwningProcess))"
        exit 0
    }
}
Write-Host "[FAIL] Server did not come online within $StartTimeoutSec s; check $logPath"
exit 1
