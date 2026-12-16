# deploy_live_server.ps1 - update standalone v2 live server D:\server_v2 (NEVER touches legacy D:\server).
#
# RUN ONLY WHEN THE OWNER EXPLICITLY ASKS FOR A LIVE DEPLOYMENT.
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\deploy_live_server.ps1 -Confirm -WipeWorld

param(
    [string]$ServerDir = 'D:\server_v2',
    [switch]$Confirm,
    [switch]$WipeWorld,
    [switch]$Local,
    [switch]$Start,
    [int]$StartTimeoutSec = 240
)

$ErrorActionPreference = 'Continue'

if (-not $Confirm) {
    Write-Host '[REFUSED] Live deployment requires -Confirm (only on the owner''s explicit request).'
    exit 2
}

$listen = Get-NetTCPConnection -LocalPort 25565 -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
if ($listen) {
    Write-Host "[REFUSED] Port 25565 is listening (PID $($listen.OwningProcess)). Stop the server with /stop first; this script never kills processes."
    exit 3
}

$PackRoot = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path -LiteralPath $ServerDir)) {
    if (-not $Local) {
        Write-Host "[FAIL] Server directory not found: $ServerDir"
        exit 1
    }
    $BootstrapSrc = 'D:\server'
    if (-not (Test-Path -LiteralPath (Join-Path $BootstrapSrc 'libraries'))) {
        Write-Host "[FAIL] NeoForge runtime source missing at $BootstrapSrc\libraries"
        exit 1
    }
    Write-Host "[INFO] Bootstrapping standalone v2 server runtime at $ServerDir (read-only from $BootstrapSrc)..."
    New-Item -ItemType Directory -Path $ServerDir -Force | Out-Null
    Copy-Item -LiteralPath (Join-Path $BootstrapSrc 'libraries') -Destination (Join-Path $ServerDir 'libraries') -Recurse -Force
    foreach ($rf in @('run.bat', 'run.sh', 'user_jvm_args.txt', 'eula.txt', 'ops.json', 'whitelist.json', 'server.properties')) {
        $sp = Join-Path $BootstrapSrc $rf
        if (Test-Path -LiteralPath $sp) {
            Copy-Item -LiteralPath $sp -Destination (Join-Path $ServerDir $rf) -Force
        }
    }
    $propsPath = Join-Path $ServerDir 'server.properties'
    if (Test-Path -LiteralPath $propsPath) {
        $rawProps = Get-Content -LiteralPath $propsPath -Raw -Encoding UTF8
        $rawProps = [regex]::Replace($rawProps, '(?m)^motd=.*$', 'motd=Starfall Bastion v2 (Phase 0)')
        [System.IO.File]::WriteAllText($propsPath, $rawProps, [System.Text.UTF8Encoding]::new($false))
    }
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
    $createdBak = $false
    foreach ($w in @('world', 'world_nether', 'world_the_end')) {
        $wp = Join-Path $ServerDir $w
        if (Test-Path -LiteralPath $wp) {
            if (-not $createdBak) {
                New-Item -ItemType Directory -Path $bakRoot -Force | Out-Null
                $createdBak = $true
            }
            Move-Item -LiteralPath $wp -Destination (Join-Path $bakRoot $w) -Force
            Write-Host "[OK] Backed up $wp -> $bakRoot\$w"
        }
    }
}

if ($Local) {
    $LocalServerSrc = Join-Path $PackRoot '03_instance\server'
    $LocalModsSrc = Join-Path $LocalServerSrc 'mods'
    if (-not (Test-Path -LiteralPath $LocalModsSrc)) {
        Write-Host "[FAIL] Local built server missing at $LocalServerSrc (run tools/build_pack.py --with-3p-mods first)"
        exit 1
    }
    $toolsDst = Join-Path $ServerDir 'tools'
    New-Item -ItemType Directory -Path $toolsDst -Force | Out-Null
    $updSrc = Join-Path $PSScriptRoot 'update_server.ps1'
    if (Test-Path -LiteralPath $updSrc) {
        Copy-Item -LiteralPath $updSrc -Destination (Join-Path $toolsDst 'update_server.ps1') -Force
    }

    $dstMods = Join-Path $ServerDir 'mods'
    New-Item -ItemType Directory -Path $dstMods -Force | Out-Null
    $srcJars = Get-ChildItem -LiteralPath $LocalModsSrc -Filter '*.jar' -File
    $expectedNames = @{}
    foreach ($jf in $srcJars) {
        $expectedNames[$jf.Name] = $true
        Copy-Item -LiteralPath $jf.FullName -Destination (Join-Path $dstMods $jf.Name) -Force
    }
    foreach ($existing in (Get-ChildItem -LiteralPath $dstMods -Filter '*.jar' -File)) {
        if (-not $expectedNames.ContainsKey($existing.Name)) {
            Remove-Item -LiteralPath $existing.FullName -Force
        }
    }
    foreach ($sub in @('config', 'defaultconfigs', 'tacz')) {
        $srcSub = Join-Path $LocalServerSrc $sub
        if (Test-Path -LiteralPath $srcSub) {
            $dstSub = Join-Path $ServerDir $sub
            New-Item -ItemType Directory -Path $dstSub -Force | Out-Null
            Copy-Item -Path (Join-Path $srcSub '*') -Destination $dstSub -Recurse -Force
        }
    }
    Write-Host "[OK] Synced local pre-release server files ($($srcJars.Count) mods) -> $ServerDir"
} else {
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
