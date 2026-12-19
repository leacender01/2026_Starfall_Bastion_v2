# deploy_live_server.ps1 - dual local deploy for Starfall Bastion v2: D:\server_v2 + local Prism v2 (NEVER touches legacy D:\server or legacy Prism v1).
#
# Examples:
#   New phase / world-schema reset (syncs server_v2 + local Prism, backs up & wipes world, NEVER auto-starts):
#     powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\deploy_live_server.ps1 -Confirm -Local -WipeWorld
#   Incremental fix / config tweak (syncs server_v2 + local Prism, keeps world, NEVER auto-starts):
#     powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\deploy_live_server.ps1 -Confirm -Local

param(
    [string]$ServerDir = '',
    [string]$PrismInstanceDir = '',
    [switch]$Confirm,
    [switch]$WipeWorld,
    [switch]$Local,
    [switch]$SyncPrism,
    [switch]$SkipPrism,
    [switch]$Start,
    [int]$StartTimeoutSec = 240
)

$ErrorActionPreference = 'Continue'

function Get-FileSha1Lower {
    param([string]$FilePath)
    $alg = [System.Security.Cryptography.SHA1]::Create()
    try {
        $fs = [System.IO.File]::OpenRead($FilePath)
        try {
            $bytes = $alg.ComputeHash($fs)
            return ([System.BitConverter]::ToString($bytes)).Replace('-', '').ToLowerInvariant()
        } finally {
            $fs.Dispose()
        }
    } finally {
        $alg.Dispose()
    }
}

function Get-NormalizedFullPath {
    param([string]$PathValue)
    return ([System.IO.Path]::GetFullPath($PathValue)).TrimEnd('\', '/')
}

function Sync-ModDir {
    param(
        [string]$SrcMods,
        [string]$DstMods,
        [string]$Label
    )
    if (-not (Test-Path -LiteralPath $DstMods)) {
        New-Item -ItemType Directory -Path $DstMods -Force | Out-Null
    }
    $srcJars = Get-ChildItem -LiteralPath $SrcMods -Filter '*.jar' -File
    $expectedNames = @{}
    $updated = 0
    $skipped = 0
    $removed = 0
    foreach ($jf in $srcJars) {
        $expectedNames[$jf.Name] = $true
        $dstFile = Join-Path $DstMods $jf.Name
        $needCopy = $true
        if (Test-Path -LiteralPath $dstFile) {
            $dstItem = Get-Item -LiteralPath $dstFile
            if ($dstItem.Length -eq $jf.Length) {
                $srcHash = Get-FileSha1Lower -FilePath $jf.FullName
                $dstHash = Get-FileSha1Lower -FilePath $dstFile
                if ($srcHash -eq $dstHash) {
                    $needCopy = $false
                }
            }
        }
        if ($needCopy) {
            Copy-Item -LiteralPath $jf.FullName -Destination $dstFile -Force
            $updated++
        } else {
            $skipped++
        }
    }
    foreach ($existing in (Get-ChildItem -LiteralPath $DstMods -Filter '*.jar' -File)) {
        if (-not $expectedNames.ContainsKey($existing.Name)) {
            Remove-Item -LiteralPath $existing.FullName -Force
            $removed++
        }
    }
    Write-Host "[OK] [$Label] Mods synced: total=$($srcJars.Count), updated=$updated, skipped=$skipped, removed=$removed"
}

function Sync-OverrideSubtree {
    param(
        [string]$SrcRoot,
        [string]$DstRoot,
        [string[]]$SubDirs,
        [string[]]$PruneManagedDirs,
        [string[]]$PreserveRelPaths,
        [string]$Label
    )
    $preserveSet = @{}
    foreach ($pr in $PreserveRelPaths) {
        if (-not [string]::IsNullOrWhiteSpace($pr)) {
            $preserveSet[$pr.Replace('\', '/').TrimStart('/').ToLowerInvariant()] = $true
        }
    }

    $copied = 0
    $skipped = 0
    $pruned = 0

    foreach ($managed in $PruneManagedDirs) {
        if ([string]::IsNullOrWhiteSpace($managed)) { continue }
        $managedWin = $managed.Replace('/', '\').Trim('\')
        $srcManaged = Join-Path $SrcRoot $managedWin
        $dstManaged = Join-Path $DstRoot $managedWin
        if ((Test-Path -LiteralPath $srcManaged) -and (Test-Path -LiteralPath $dstManaged)) {
            $srcManagedRoot = (Get-NormalizedFullPath $srcManaged) + '\'
            $dstManagedRoot = (Get-NormalizedFullPath $dstManaged) + '\'
            $srcManagedSet = @{}
            foreach ($sf in (Get-ChildItem -LiteralPath $srcManaged -Recurse -File)) {
                $rel = $sf.FullName.Substring($srcManagedRoot.Length).Replace('\', '/').ToLowerInvariant()
                $srcManagedSet[$rel] = $true
            }
            foreach ($df in (Get-ChildItem -LiteralPath $dstManaged -Recurse -File)) {
                $rel = $df.FullName.Substring($dstManagedRoot.Length).Replace('\', '/').ToLowerInvariant()
                if (-not $srcManagedSet.ContainsKey($rel)) {
                    Remove-Item -LiteralPath $df.FullName -Force
                    $pruned++
                }
            }
        }
    }

    $srcFullRoot = (Get-NormalizedFullPath $SrcRoot) + '\'
    foreach ($sub in $SubDirs) {
        $srcSub = Join-Path $SrcRoot $sub
        if (-not (Test-Path -LiteralPath $srcSub)) { continue }
        foreach ($sf in (Get-ChildItem -LiteralPath $srcSub -Recurse -File)) {
            $relPosix = $sf.FullName.Substring($srcFullRoot.Length).Replace('\', '/')
            $relWin = $sf.FullName.Substring($srcFullRoot.Length)
            $dstFile = Join-Path $DstRoot $relWin
            if ($preserveSet.ContainsKey($relPosix.ToLowerInvariant()) -and (Test-Path -LiteralPath $dstFile)) {
                $skipped++
                continue
            }
            $needCopy = $true
            if (Test-Path -LiteralPath $dstFile) {
                $dstItem = Get-Item -LiteralPath $dstFile
                if ($dstItem.Length -eq $sf.Length) {
                    $srcHash = Get-FileSha1Lower -FilePath $sf.FullName
                    $dstHash = Get-FileSha1Lower -FilePath $dstFile
                    if ($srcHash -eq $dstHash) {
                        $needCopy = $false
                    }
                }
            }
            if ($needCopy) {
                $par = Split-Path -Parent $dstFile
                if (-not (Test-Path -LiteralPath $par)) {
                    New-Item -ItemType Directory -Path $par -Force | Out-Null
                }
                Copy-Item -LiteralPath $sf.FullName -Destination $dstFile -Force
                $copied++
            } else {
                $skipped++
            }
        }
    }
    Write-Host "[OK] [$Label] Overrides synced: updated=$copied, skipped=$skipped, pruned=$pruned"
}

if (-not $Confirm) {
    Write-Host '[REFUSED] Live deployment requires -Confirm (only on the owner''s explicit request).'
    exit 2
}

$PackRoot = Split-Path -Parent $PSScriptRoot
$TargetsPath = Join-Path $PSScriptRoot 'local_deploy_targets.json'

$cfgServerDir = 'D:\server_v2'
$cfgServerPort = 25565
$cfgPrismDir = 'C:\Users\User\AppData\Roaming\PrismLauncher\instances\2026_Starfall_Bastion_v2'
$cfgPrismSubdir = 'minecraft'
$cfgSyncPrismDefault = $true
$cfgPruneManagedDirs = @('config/starfall')
$cfgPreservePrismRelPaths = @('config/defaultoptions/keybindings.txt', 'config/defaultoptions/options.txt')

if (Test-Path -LiteralPath $TargetsPath) {
    $cfg = Get-Content -LiteralPath $TargetsPath -Raw -Encoding UTF8 | ConvertFrom-Json
    if (-not [string]::IsNullOrWhiteSpace([string]$cfg.server_dir)) { $cfgServerDir = [string]$cfg.server_dir }
    if ($null -ne $cfg.server_port) { $cfgServerPort = [int]$cfg.server_port }
    if (-not [string]::IsNullOrWhiteSpace([string]$cfg.prism_instance_dir)) { $cfgPrismDir = [string]$cfg.prism_instance_dir }
    if (-not [string]::IsNullOrWhiteSpace([string]$cfg.prism_minecraft_subdir)) { $cfgPrismSubdir = [string]$cfg.prism_minecraft_subdir }
    if ($null -ne $cfg.sync_prism_by_default) { $cfgSyncPrismDefault = [bool]$cfg.sync_prism_by_default }
    if ($null -ne $cfg.prune_managed_dirs) { $cfgPruneManagedDirs = @($cfg.prune_managed_dirs | ForEach-Object { [string]$_ }) }
    if ($null -ne $cfg.preserve_prism_relpaths) { $cfgPreservePrismRelPaths = @($cfg.preserve_prism_relpaths | ForEach-Object { [string]$_ }) }
}

if ([string]::IsNullOrWhiteSpace($ServerDir)) { $ServerDir = $cfgServerDir }
if ([string]::IsNullOrWhiteSpace($PrismInstanceDir)) { $PrismInstanceDir = $cfgPrismDir }

$doSyncPrism = (-not $SkipPrism) -and ($SyncPrism -or ($Local -and $cfgSyncPrismDefault))

# Legacy target redline guards (fail-fast exit code 5)
$normServerDir = Get-NormalizedFullPath $ServerDir
$normPrismDir = Get-NormalizedFullPath $PrismInstanceDir
if ($normServerDir.Equals('D:\server', [System.StringComparison]::OrdinalIgnoreCase)) {
    Write-Host "[REFUSED] Legacy server directory is strictly forbidden: $ServerDir"
    exit 5
}
if ($normPrismDir.EndsWith('\2026_Starfall_Bastion', [System.StringComparison]::OrdinalIgnoreCase)) {
    Write-Host "[REFUSED] Legacy Prism instance is strictly forbidden: $PrismInstanceDir"
    exit 5
}

# Pre-flight port and client process safety checks (never kills processes)
$listen = Get-NetTCPConnection -LocalPort $cfgServerPort -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
if ($listen) {
    Write-Host "[REFUSED] Port $cfgServerPort is listening (PID $($listen.OwningProcess)). Stop the server with /stop first; this script never kills processes."
    exit 3
}

if ($doSyncPrism) {
    $javaProcs = Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" -ErrorAction SilentlyContinue
    foreach ($jp in $javaProcs) {
        $cmd = [string]$jp.CommandLine
        if (-not [string]::IsNullOrWhiteSpace($cmd)) {
            if (($cmd.IndexOf($normPrismDir, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) -or
                ($cmd.IndexOf('2026_Starfall_Bastion_v2', [System.StringComparison]::OrdinalIgnoreCase) -ge 0)) {
                Write-Host "[REFUSED] Prism client instance appears to be running (PID $($jp.ProcessId)). Close Minecraft first; this script never kills processes."
                exit 4
            }
        }
    }
}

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
        $rawProps = [regex]::Replace($rawProps, '(?m)^motd=.*$', 'motd=Starfall Bastion v2')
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
    Sync-ModDir -SrcMods $LocalModsSrc -DstMods $dstMods -Label 'server_v2'
    Sync-OverrideSubtree -SrcRoot $LocalServerSrc -DstRoot $ServerDir -SubDirs @('config', 'defaultconfigs', 'tacz') -PruneManagedDirs $cfgPruneManagedDirs -PreserveRelPaths @() -Label 'server_v2'

    $srvCoreJar = Join-Path $dstMods 'starfall_bastion-0.1.0.jar'
    if (Test-Path -LiteralPath $srvCoreJar) {
        Write-Host "[OK] [server_v2] starfall_bastion-0.1.0.jar SHA1=$(Get-FileSha1Lower -FilePath $srvCoreJar)"
    }
    Write-Host "[OK] Synced local server files -> $ServerDir"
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

if ($doSyncPrism) {
    $LocalClientSrc = Join-Path $PackRoot '03_instance\client'
    $LocalClientModsSrc = Join-Path $LocalClientSrc 'mods'
    if (-not (Test-Path -LiteralPath $LocalClientModsSrc)) {
        Write-Host "[FAIL] Local built client missing at $LocalClientSrc (run tools/build_pack.py --with-3p-mods first)"
        exit 1
    }
    if (-not (Test-Path -LiteralPath $PrismInstanceDir)) {
        Write-Host "[FAIL] Prism instance directory not found: $PrismInstanceDir"
        exit 1
    }
    $PrismMcDir = Join-Path $PrismInstanceDir $cfgPrismSubdir
    if (-not (Test-Path -LiteralPath $PrismMcDir)) {
        Write-Host "[FAIL] Prism minecraft subdir not found: $PrismMcDir"
        exit 1
    }

    $prismModsDir = Join-Path $PrismMcDir 'mods'
    Sync-ModDir -SrcMods $LocalClientModsSrc -DstMods $prismModsDir -Label 'prism_v2'
    Sync-OverrideSubtree -SrcRoot $LocalClientSrc -DstRoot $PrismMcDir -SubDirs @('config', 'defaultconfigs', 'tacz', 'resourcepacks', 'shaderpacks') -PruneManagedDirs $cfgPruneManagedDirs -PreserveRelPaths $cfgPreservePrismRelPaths -Label 'prism_v2'

    $cliCoreJar = Join-Path $prismModsDir 'starfall_bastion-0.1.0.jar'
    if (Test-Path -LiteralPath $cliCoreJar) {
        Write-Host "[OK] [prism_v2] starfall_bastion-0.1.0.jar SHA1=$(Get-FileSha1Lower -FilePath $cliCoreJar)"
    }
    Write-Host "[OK] Synced local Prism client -> $PrismMcDir"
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
Write-Host "[INFO] Launched $launcher (cmd.exe PID $($proc.Id)); waiting for Done + port $cfgServerPort..."
$deadline = (Get-Date).AddSeconds($StartTimeoutSec)
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 3
    $l = Get-NetTCPConnection -LocalPort $cfgServerPort -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    $done = $false
    if (Test-Path -LiteralPath $logPath) {
        $item = Get-Item -LiteralPath $logPath
        if ($item.LastWriteTime -ge $startedAt) {
            $done = [bool](Select-String -LiteralPath $logPath -Pattern 'Done \([0-9.]+s\)! For help' -Quiet)
        }
    }
    if ($l -and $done) {
        Write-Host "[ONLINE] v$newVer listening on $cfgServerPort (java PID $($l.OwningProcess))"
        exit 0
    }
}
Write-Host "[FAIL] Server did not come online within $StartTimeoutSec s; check $logPath"
exit 1
