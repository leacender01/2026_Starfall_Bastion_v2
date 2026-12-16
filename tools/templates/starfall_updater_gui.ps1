param(
    [string]$TargetMcDir = (Join-Path $env:APPDATA '.minecraft'),
    [string]$StateDir = (Join-Path $env:LOCALAPPDATA 'StarfallBastionV2'),
    [string]$ManifestUrl = 'https://github.com/__GITHUB_REPO__/releases/latest/download/manifest.json',
    [string]$CustomGameDir = '',
    [switch]$HeadlessTest,
    [switch]$ForceReinstall,
    [switch]$SkipLauncherCheck,
    [switch]$NoDesktopShortcut
)

$ErrorActionPreference = 'Continue'
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$rootDir = Split-Path -Parent $scriptDir

function Get-FileHashLower {
    param(
        [string]$FilePath,
        [ValidateSet('SHA1', 'SHA256', 'SHA512')]
        [string]$Algorithm = 'SHA256'
    )
    $alg = [System.Security.Cryptography.HashAlgorithm]::Create($Algorithm)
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

function Invoke-StreamDownload {
    param(
        [string]$Url,
        [string]$OutFile,
        [int64]$ExpectedSize = 0,
        [bool]$RequireZipMagic = $false,
        [scriptblock]$ProgressCallback = $null
    )
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $parent = Split-Path -Parent $OutFile
    if (-not (Test-Path -LiteralPath $parent)) {
        [System.IO.Directory]::CreateDirectory($parent) | Out-Null
    }
    if (Test-Path -LiteralPath $OutFile) {
        Remove-Item -LiteralPath $OutFile -Force
    }

    $req = [System.Net.HttpWebRequest]::Create($Url)
    $req.Method = 'GET'
    $req.AllowAutoRedirect = $true
    $req.Timeout = 30000
    $req.ReadWriteTimeout = 60000
    $req.UserAgent = 'StarfallBastionUpdater/2.0'

    $resp = $req.GetResponse()
    try {
        [int64]$totalBytes = if ($resp.ContentLength -gt 0) { [int64]$resp.ContentLength } else { [int64]$ExpectedSize }
        $inStream = $resp.GetResponseStream()
        $outStream = [System.IO.File]::Create($OutFile)
        $closedOut = $false
        try {
            $buffer = New-Object byte[] 131072
            [int64]$downloaded = 0
            $firstChunk = $true
            $startTick = [Environment]::TickCount
            $lastTick = $startTick

            while (($read = $inStream.Read($buffer, 0, $buffer.Length)) -gt 0) {
                if ($firstChunk) {
                    $firstChunk = $false
                    if ($RequireZipMagic -and ($read -lt 2 -or $buffer[0] -ne 0x50 -or $buffer[1] -ne 0x4B)) {
                        $outStream.Dispose()
                        $closedOut = $true
                        if (Test-Path -LiteralPath $OutFile) {
                            Remove-Item -LiteralPath $OutFile -Force
                        }
                        throw "Downloaded file from $Url is not a valid ZIP/JAR archive."
                    }
                }
                $outStream.Write($buffer, 0, $read)
                $downloaded += $read

                $nowTick = [Environment]::TickCount
                if ($null -ne $ProgressCallback -and (($nowTick - $lastTick) -ge 150)) {
                    $lastTick = $nowTick
                    $elapsedSec = [math]::Max(0.1, ($nowTick - $startTick) / 1000.0)
                    $mbps = ($downloaded / 1MB) / $elapsedSec
                    $pct = if ($totalBytes -gt 0) { [math]::Min(100, [int](($downloaded * 100.0) / $totalBytes)) } else { 0 }
                    & $ProgressCallback $downloaded $totalBytes $pct $mbps
                }
            }
            if ($null -ne $ProgressCallback) {
                $elapsedSec = [math]::Max(0.1, ([Environment]::TickCount - $startTick) / 1000.0)
                $mbps = ($downloaded / 1MB) / $elapsedSec
                & $ProgressCallback $downloaded $downloaded 100 $mbps
            }
        } finally {
            if (-not $closedOut) {
                $outStream.Dispose()
            }
            $inStream.Dispose()
        }
    } finally {
        $resp.Dispose()
    }
}

function Get-CloudManifest {
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $req = [System.Net.HttpWebRequest]::Create($ManifestUrl)
    $req.Method = 'GET'
    $req.AllowAutoRedirect = $true
    $req.Timeout = 20000
    $req.ReadWriteTimeout = 20000
    $req.UserAgent = 'StarfallBastionUpdater/2.0'
    $resp = $req.GetResponse()
    try {
        $sr = New-Object System.IO.StreamReader($resp.GetResponseStream(), [System.Text.Encoding]::UTF8)
        try {
            $raw = $sr.ReadToEnd()
        } finally {
            $sr.Dispose()
        }
    } finally {
        $resp.Dispose()
    }
    if ([string]::IsNullOrWhiteSpace($raw) -or -not $raw.TrimStart().StartsWith('{')) {
        throw '無法解析雲端版本資訊 (manifest.json)。'
    }
    return ($raw | ConvertFrom-Json)
}

function Get-EffectiveGameDir {
    param([string]$PackId = '2026_Starfall_Bastion_v2')
    if (-not [string]::IsNullOrWhiteSpace($CustomGameDir)) {
        return $CustomGameDir
    }
    return (Join-Path $TargetMcDir "modpacks\$PackId")
}

function Get-LocalState {
    param([string]$PackId = '2026_Starfall_Bastion_v2')
    $stateFile = Join-Path $StateDir 'installed_state.json'
    $gameDir = Get-EffectiveGameDir -PackId $PackId
    $modsDir = Join-Path $gameDir 'mods'
    if (-not (Test-Path -LiteralPath $modsDir) -or -not (Test-Path -LiteralPath $stateFile)) {
        return [PSCustomObject]@{
            installed = $false
            version = $null
            overrides_sha256 = $null
            mods_digest = $null
            game_dir = $gameDir
        }
    }
    try {
        $obj = ([System.IO.File]::ReadAllText($stateFile, [System.Text.Encoding]::UTF8)) | ConvertFrom-Json
        return [PSCustomObject]@{
            installed = $true
            version = [string]$obj.version
            overrides_sha256 = [string]$obj.overrides_sha256
            mods_digest = [string]$obj.mods_digest
            game_dir = if ($obj.game_dir) { [string]$obj.game_dir } else { $gameDir }
        }
    } catch {
        return [PSCustomObject]@{
            installed = $false
            version = $null
            overrides_sha256 = $null
            mods_digest = $null
            game_dir = $gameDir
        }
    }
}

function Get-ManifestModsDigest {
    param([pscustomobject]$Manifest)
    $parts = @()
    foreach ($m in $Manifest.mods) {
        if ($m.side -eq 'both' -or $m.side -eq 'client') {
            $parts += "$($m.filename):$($m.sha1)"
        }
    }
    $joined = ($parts | Sort-Object) -join "`n"
    $alg = [System.Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($joined)
        return ([System.BitConverter]::ToString($alg.ComputeHash($bytes))).Replace('-', '').ToLowerInvariant()
    } finally {
        $alg.Dispose()
    }
}

function Test-IsJava21 {
    param([string]$ExePath)
    if ([string]::IsNullOrWhiteSpace($ExePath)) { return $false }
    if (-not (Test-Path -LiteralPath $ExePath)) { return $false }
    try {
        $verOut = & $ExePath -version 2>&1
        $verText = ($verOut | Out-String)
        return ($verText -match 'version "21\.')
    } catch {
        return $false
    }
}

function Expand-ZipOverwrite {
    param(
        [string]$ZipPath,
        [string]$DestDir
    )
    if (-not (Test-Path -LiteralPath $DestDir)) {
        [System.IO.Directory]::CreateDirectory($DestDir) | Out-Null
    }
    $fullDestRoot = [System.IO.Path]::GetFullPath($DestDir)
    if (-not $fullDestRoot.EndsWith([System.IO.Path]::DirectorySeparatorChar)) {
        $fullDestRoot += [System.IO.Path]::DirectorySeparatorChar
    }
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ZipPath)
    try {
        $count = 0
        foreach ($entry in $zip.Entries) {
            if ($entry.FullName.EndsWith('/') -or $entry.FullName.EndsWith('\') -or [string]::IsNullOrEmpty($entry.Name)) {
                continue
            }
            $relPath = $entry.FullName.Replace('/', [System.IO.Path]::DirectorySeparatorChar)
            $destPath = [System.IO.Path]::GetFullPath((Join-Path $DestDir $relPath))
            if (-not $destPath.StartsWith($fullDestRoot, [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "Unsafe zip entry path: $($entry.FullName)"
            }
            $parentDir = Split-Path -Parent $destPath
            if (-not (Test-Path -LiteralPath $parentDir)) {
                [System.IO.Directory]::CreateDirectory($parentDir) | Out-Null
            }
            [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $destPath, $true)
            $count++
        }
        return $count
    } finally {
        $zip.Dispose()
    }
}

function Resolve-Java21 {
    param([scriptblock]$LogFn)

    $patternCandidates = @(
        (Join-Path $env:LOCALAPPDATA 'Programs\EclipseAdoptium\jdk-21*\bin\java.exe'),
        'C:\Program Files\Eclipse Adoptium\jdk-21*\bin\java.exe',
        'C:\Program Files\Eclipse Adoptium\jre-21*\bin\java.exe',
        'C:\Program Files\Java\jdk-21*\bin\java.exe',
        'C:\Program Files\Microsoft\jdk-21*\bin\java.exe',
        'C:\Program Files\Zulu\zulu-21*\bin\java.exe'
    )
    foreach ($pat in $patternCandidates) {
        $matched = Get-Item -Path $pat -ErrorAction SilentlyContinue | Sort-Object FullName -Descending
        foreach ($m in $matched) {
            if (Test-IsJava21 $m.FullName) { return $m.FullName }
        }
    }

    $launcherJavaCandidates = @(
        (Join-Path $env:LOCALAPPDATA 'Packages\Microsoft.4297127D64EC6_8wekyb3d8bbwe\LocalCache\Local\runtime\java-runtime-delta\windows-x64\java-runtime-delta\bin\java.exe'),
        'C:\Program Files (x86)\Minecraft Launcher\runtime\java-runtime-delta\windows-x64\java-runtime-delta\bin\java.exe',
        (Join-Path $env:APPDATA '.minecraft\runtime\java-runtime-delta\windows-x64\java-runtime-delta\bin\java.exe'),
        (Join-Path $TargetMcDir 'runtime\java-runtime-delta\windows-x64\java-runtime-delta\bin\java.exe')
    )
    foreach ($cand in $launcherJavaCandidates) {
        if (Test-IsJava21 $cand) { return $cand }
    }

    $cmdJava = Get-Command 'java' -ErrorAction SilentlyContinue
    if ($cmdJava -and (Test-IsJava21 $cmdJava.Source)) {
        return $cmdJava.Source
    }

    $cachedPattern = Join-Path $StateDir 'jre21\*\bin\java.exe'
    $cachedHits = Get-Item -Path $cachedPattern -ErrorAction SilentlyContinue | Sort-Object FullName -Descending
    foreach ($hit in $cachedHits) {
        if (Test-IsJava21 $hit.FullName) { return $hit.FullName }
    }

    & $LogFn '本機未偵測到 Java 21，正在自動下載免安裝版 Eclipse Temurin JRE 21...'
    $jreZip = Join-Path $StateDir 'cache\jre21_download.zip'
    $jreExtractDir = Join-Path $StateDir 'jre21'
    $url = 'https://api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jre/hotspot/normal/eclipse?project=jdk'
    Invoke-StreamDownload -Url $url -OutFile $jreZip -RequireZipMagic $true
    if (Test-Path -LiteralPath $jreExtractDir) {
        Remove-Item -LiteralPath $jreExtractDir -Recurse -Force
    }
    Expand-ZipOverwrite -ZipPath $jreZip -DestDir $jreExtractDir | Out-Null
    if (Test-Path -LiteralPath $jreZip) {
        Remove-Item -LiteralPath $jreZip -Force
    }
    $found = Get-ChildItem -LiteralPath $jreExtractDir -Filter 'java.exe' -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($found -and (Test-IsJava21 $found.FullName)) {
        return $found.FullName
    }
    throw '無法取得可用的 Java 21，請確認網路連線後再試。'
}

function Install-SelfAndShortcut {
    param(
        [bool]$CreateShortcut,
        [scriptblock]$LogFn
    )
    $updaterRoot = Join-Path $StateDir 'updater'
    $updaterSub = Join-Path $updaterRoot '_updater'
    [System.IO.Directory]::CreateDirectory($updaterRoot) | Out-Null
    [System.IO.Directory]::CreateDirectory($updaterSub) | Out-Null

    $srcBat = Join-Path $rootDir 'Starfall_Bastion_v2_Updater.bat'
    $srcPs1 = Join-Path $scriptDir 'starfall_updater_gui.ps1'
    $dstBat = Join-Path $updaterRoot 'Starfall_Bastion_v2_Updater.bat'
    $dstPs1 = Join-Path $updaterSub 'starfall_updater_gui.ps1'

    $normSrcSub = [System.IO.Path]::GetFullPath($scriptDir).TrimEnd('\')
    $normDstSub = [System.IO.Path]::GetFullPath($updaterSub).TrimEnd('\')
    if (-not $normSrcSub.Equals($normDstSub, [System.StringComparison]::OrdinalIgnoreCase)) {
        if (Test-Path -LiteralPath $srcBat) {
            Copy-Item -LiteralPath $srcBat -Destination $dstBat -Force
        }
        if (Test-Path -LiteralPath $srcPs1) {
            Copy-Item -LiteralPath $srcPs1 -Destination $dstPs1 -Force
        }
        & $LogFn "已將更新器安裝至：$updaterRoot"
    }

    if ($CreateShortcut -and (Test-Path -LiteralPath $dstBat)) {
        try {
            $desktopDir = [Environment]::GetFolderPath('Desktop')
            $lnkPath = Join-Path $desktopDir '星殞堡壘 更新與啟動.lnk'
            $ws = New-Object -ComObject WScript.Shell
            $sc = $ws.CreateShortcut($lnkPath)
            $sc.TargetPath = $dstBat
            $sc.WorkingDirectory = $updaterRoot
            $sc.Description = '檢查並更新《星殞堡壘 Starfall Bastion》模組包'
            $sc.Save()
            & $LogFn '已在桌面建立捷徑「星殞堡壘 更新與啟動」。'
        } catch {
            & $LogFn "[提醒] 建立桌面捷徑失敗：$($_.Exception.Message)"
        }
    }
}

function Invoke-DifferentialModSync {
    param(
        [pscustomobject]$Manifest,
        [string]$GameDir,
        [bool]$Force,
        [scriptblock]$LogFn,
        [scriptblock]$ProgressFn
    )
    $modsDir = Join-Path $GameDir 'mods'
    [System.IO.Directory]::CreateDirectory($modsDir) | Out-Null

    $expectedMods = @{}
    foreach ($m in $Manifest.mods) {
        if ($m.side -eq 'both' -or $m.side -eq 'client') {
            $expectedMods[[string]$m.filename] = $m
        }
    }

    # Remove obsolete jars not in current manifest
    $removedCount = 0
    foreach ($existing in (Get-ChildItem -LiteralPath $modsDir -Filter '*.jar' -File -ErrorAction SilentlyContinue)) {
        if (-not $expectedMods.ContainsKey($existing.Name)) {
            Remove-Item -LiteralPath $existing.FullName -Force
            $removedCount++
            & $LogFn "  - 移除舊版模組：$($existing.Name)"
        }
    }

    $toDownload = New-Object System.Collections.Generic.List[object]
    foreach ($kv in $expectedMods.GetEnumerator()) {
        $fname = $kv.Key
        $m = $kv.Value
        $dstPath = Join-Path $modsDir $fname
        $need = $true
        if ((-not $Force) -and (Test-Path -LiteralPath $dstPath)) {
            if (-not [string]::IsNullOrWhiteSpace([string]$m.sha1)) {
                $actualSha1 = Get-FileHashLower -FilePath $dstPath -Algorithm 'SHA1'
                if ($actualSha1 -eq ([string]$m.sha1).ToLowerInvariant()) {
                    $need = $false
                }
            } elseif (-not [string]::IsNullOrWhiteSpace([string]$m.sha512)) {
                $actualSha512 = Get-FileHashLower -FilePath $dstPath -Algorithm 'SHA512'
                if ($actualSha512 -eq ([string]$m.sha512).ToLowerInvariant()) {
                    $need = $false
                }
            }
        }
        if ($need) {
            $toDownload.Add($m)
        }
    }

    $totalMods = $expectedMods.Count
    $dlCount = $toDownload.Count
    $skippedCount = $totalMods - $dlCount
    & $LogFn "模組差分掃描完成：共 $totalMods 個，略過相同 $skippedCount 個，需下載 $dlCount 個，移除舊檔 $removedCount 個。"

    $idx = 0
    foreach ($m in $toDownload) {
        $idx++
        $pct = 20 + [int](($idx * 45.0) / [math]::Max(1, $dlCount))
        & $ProgressFn $pct "下載模組 ($idx/$dlCount)：$($m.filename)"
        $dstPath = Join-Path $modsDir ([string]$m.filename)
        $tmpPath = "$dstPath.part"
        Invoke-StreamDownload -Url ([string]$m.url) -OutFile $tmpPath -RequireZipMagic $true
        if (-not [string]::IsNullOrWhiteSpace([string]$m.sha1)) {
            $actual1 = Get-FileHashLower -FilePath $tmpPath -Algorithm 'SHA1'
            if ($actual1 -ne ([string]$m.sha1).ToLowerInvariant()) {
                Remove-Item -LiteralPath $tmpPath -Force
                throw "模組 $($m.filename) SHA-1 校驗失敗 ($actual1 != $($m.sha1))"
            }
        }
        if (Test-Path -LiteralPath $dstPath) {
            Remove-Item -LiteralPath $dstPath -Force
        }
        Move-Item -LiteralPath $tmpPath -Destination $dstPath -Force
    }

    # Extras (resourcepacks & shaderpacks)
    if ($Manifest.extras) {
        foreach ($ex in $Manifest.extras) {
            $relTarget = ([string]$ex.target).Replace('/', [System.IO.Path]::DirectorySeparatorChar)
            $exPath = Join-Path $GameDir $relTarget
            $needEx = $true
            if ((-not $Force) -and (Test-Path -LiteralPath $exPath)) {
                if (-not [string]::IsNullOrWhiteSpace([string]$ex.sha512)) {
                    if ((Get-FileHashLower -FilePath $exPath -Algorithm 'SHA512') -eq ([string]$ex.sha512).ToLowerInvariant()) {
                        $needEx = $false
                    }
                } elseif (-not [string]::IsNullOrWhiteSpace([string]$ex.sha1)) {
                    if ((Get-FileHashLower -FilePath $exPath -Algorithm 'SHA1') -eq ([string]$ex.sha1).ToLowerInvariant()) {
                        $needEx = $false
                    }
                }
            }
            if ($needEx) {
                & $LogFn "下載視覺資源：$($ex.filename)"
                $tmpEx = "$exPath.part"
                Invoke-StreamDownload -Url ([string]$ex.url) -OutFile $tmpEx -RequireZipMagic $true
                if (Test-Path -LiteralPath $exPath) {
                    Remove-Item -LiteralPath $exPath -Force
                }
                Move-Item -LiteralPath $tmpEx -Destination $exPath -Force
            }
        }
    }
}

function Invoke-InstallOrUpdate {
    param(
        [pscustomobject]$Manifest,
        [pscustomobject]$LocalState,
        [bool]$Force,
        [bool]$CreateShortcut,
        [scriptblock]$LogFn,
        [scriptblock]$ProgressFn
    )

    $isCustomDir = (-not [string]::IsNullOrWhiteSpace($CustomGameDir))
    if (-not $SkipLauncherCheck -and -not $isCustomDir) {
        while ($true) {
            $running = Get-Process -Name 'Minecraft', 'MinecraftLauncher' -ErrorAction SilentlyContinue
            if (-not $running) { break }
            if ($HeadlessTest) {
                throw '偵測到官方 Minecraft 啟動器正在執行，請先關閉。'
            }
            $ans = [System.Windows.Forms.MessageBox]::Show(
                '偵測到官方 Minecraft 啟動器正在執行中！' + "`r`n`r`n" + '請先關閉啟動器（以免設定檔被覆寫），關好後按「重試」繼續。',
                '請先關閉 Minecraft 啟動器',
                [System.Windows.Forms.MessageBoxButtons]::RetryCancel,
                [System.Windows.Forms.MessageBoxIcon]::Warning
            )
            if ($ans -ne [System.Windows.Forms.DialogResult]::Retry) {
                throw '使用者取消安裝（請先關閉 Minecraft 啟動器）。'
            }
        }
    }

    $profilesPath = Join-Path $TargetMcDir 'launcher_profiles.json'
    if (-not $isCustomDir) {
        if (-not (Test-Path -LiteralPath $TargetMcDir) -or -not (Test-Path -LiteralPath $profilesPath)) {
            throw "找不到官方 Minecraft 資料夾：$profilesPath`r`n請先開一次「官方 Minecraft 啟動器」登入微軟帳號後關掉，再執行本程式。"
        }
        $origProfilesText = [System.IO.File]::ReadAllText($profilesPath, [System.Text.Encoding]::UTF8)
        $origProfilesObj = $origProfilesText | ConvertFrom-Json
        if ($null -eq $origProfilesObj.profiles) {
            throw 'launcher_profiles.json 格式異常（缺少 profiles 欄位）。'
        }
        $hadNeoForgeProfile = ($null -ne $origProfilesObj.profiles.PSObject.Properties['neoforge'])
    }

    $targetVersion = [string]$Manifest.version
    $targetOverridesSha = ([string]$Manifest.overrides_client.sha256).ToLowerInvariant()
    $targetModsDigest = Get-ManifestModsDigest -Manifest $Manifest
    $gameDir = Get-EffectiveGameDir -PackId ([string]$Manifest.pack_id)

    if ($LocalState.installed -and (-not $Force) -and ($LocalState.version -eq $targetVersion) -and ($LocalState.overrides_sha256 -eq $targetOverridesSha) -and ($LocalState.mods_digest -eq $targetModsDigest)) {
        & $LogFn "本機已是最新版本 v$targetVersion（SHA 差分校驗完全相符），無需下載！"
        Install-SelfAndShortcut -CreateShortcut $CreateShortcut -LogFn $LogFn
        & $ProgressFn 100 "已是最新版本 v$targetVersion"
        return 'UP_TO_DATE'
    }

    if ($LocalState.installed -and $LocalState.version) {
        & $LogFn "正在從 v$($LocalState.version) 升級到 v$targetVersion..."
        & $ProgressFn 5 "正在從 v$($LocalState.version) 升級到 v$targetVersion..."
    } else {
        & $LogFn "開始全新安裝《星殞堡壘》v$targetVersion..."
        & $ProgressFn 5 "開始安裝《星殞堡壘》v$targetVersion..."
    }

    $cacheDir = Join-Path $StateDir 'cache'
    [System.IO.Directory]::CreateDirectory($cacheDir) | Out-Null
    [System.IO.Directory]::CreateDirectory($gameDir) | Out-Null

    # 1. NeoForge check & install (Official Launcher mode only)
    $nfVerId = [string]$Manifest.neoforge_version_id
    if (-not $isCustomDir) {
        $versionsDir = Join-Path $TargetMcDir 'versions'
        if (-not (Test-Path -LiteralPath $versionsDir)) {
            [System.IO.Directory]::CreateDirectory($versionsDir) | Out-Null
        }
        $nfJson = Join-Path $versionsDir "$nfVerId\$nfVerId.json"
        if (Test-Path -LiteralPath $nfJson) {
            & $LogFn "NeoForge $nfVerId 已安裝，略過核心安裝。"
        } else {
            $javaExe = Resolve-Java21 -LogFn $LogFn
            & $LogFn "使用 Java 21：$javaExe"
            $nfJarPath = Join-Path $cacheDir ([string]$Manifest.neoforge_installer.filename)
            $nfExpectedSha = ([string]$Manifest.neoforge_installer.sha256).ToLowerInvariant()
            $needNfDownload = $true
            if (Test-Path -LiteralPath $nfJarPath) {
                if ((Get-FileHashLower -FilePath $nfJarPath -Algorithm 'SHA256') -eq $nfExpectedSha) {
                    $needNfDownload = $false
                }
            }
            if ($needNfDownload) {
                & $LogFn '正在下載 NeoForge 21.1.268 安裝器...'
                Invoke-StreamDownload -Url ([string]$Manifest.neoforge_installer.url) -OutFile $nfJarPath -ExpectedSize ([int64]$Manifest.neoforge_installer.size_bytes) -RequireZipMagic $true
                $actualNfSha = Get-FileHashLower -FilePath $nfJarPath -Algorithm 'SHA256'
                if ($actualNfSha -ne $nfExpectedSha) {
                    Remove-Item -LiteralPath $nfJarPath -Force
                    throw "NeoForge 安裝器 SHA-256 校驗失敗 ($actualNfSha != $nfExpectedSha)"
                }
            }
            & $LogFn '正在執行 NeoForge 21.1.268 用戶端安裝（約 30~90 秒，請稍候）...'
            & $ProgressFn 15 '正在安裝 NeoForge 21.1.268...'
            Push-Location -LiteralPath $env:TEMP
            try {
                & $javaExe -jar "$nfJarPath" --installClient "$TargetMcDir" | Out-Null
                $nfExit = $LASTEXITCODE
            } finally {
                Pop-Location
            }
            if ($nfExit -ne 0 -or -not (Test-Path -LiteralPath $nfJson)) {
                throw "NeoForge 安裝失敗 (ExitCode=$nfExit)，請檢查網路連線後重試。"
            }
            if (Test-Path -LiteralPath $nfJarPath) {
                Remove-Item -LiteralPath $nfJarPath -Force
            }
            & $LogFn "NeoForge $nfVerId 安裝完成。"
        }
    }

    # 2. Differential mods + extras sync
    Invoke-DifferentialModSync -Manifest $Manifest -GameDir $gameDir -Force $Force -LogFn $LogFn -ProgressFn $ProgressFn

    # 3. Differential overrides_client.zip sync
    $needOverrides = $Force -or (-not $LocalState.installed) -or ($LocalState.overrides_sha256 -ne $targetOverridesSha) -or (-not (Test-Path -LiteralPath (Join-Path $gameDir 'config\starfall')))
    if ($needOverrides) {
        $ovZipPath = Join-Path $cacheDir 'overrides_client.zip'
        $ovMb = [math]::Round(([int64]$Manifest.overrides_client.size_bytes) / 1MB, 2)
        & $ProgressFn 70 "正在下載設定與腳本差分包 (${ovMb} MB)..."
        & $LogFn "正在下載設定與腳本差分包 overrides_client.zip (${ovMb} MB)..."
        Invoke-StreamDownload -Url ([string]$Manifest.overrides_client.url) -OutFile $ovZipPath -ExpectedSize ([int64]$Manifest.overrides_client.size_bytes) -RequireZipMagic $true
        $actualOvSha = Get-FileHashLower -FilePath $ovZipPath -Algorithm 'SHA256'
        if ($actualOvSha -ne $targetOverridesSha) {
            Remove-Item -LiteralPath $ovZipPath -Force
            throw "overrides_client.zip SHA-256 校驗失敗 ($actualOvSha != $targetOverridesSha)"
        }

        & $ProgressFn 82 '正在更新受控腳本與設定（完整保留存檔與 options.txt）...'
        $managedOverrideDirs = @('config\starfall', 'defaultconfigs', 'datapacks', 'tacz', 'resourcepacks\Factory_TW_Lang')
        foreach ($mDir in $managedOverrideDirs) {
            $mPath = Join-Path $gameDir $mDir
            if (Test-Path -LiteralPath $mPath) {
                Remove-Item -LiteralPath $mPath -Recurse -Force
            }
        }
        $extractedCount = Expand-ZipOverwrite -ZipPath $ovZipPath -DestDir $gameDir
        & $LogFn "已更新 $extractedCount 個受控設定／藍圖／腳本檔（你的 saves/、options.txt、xaero/ 完整保留）。"
        if (Test-Path -LiteralPath $ovZipPath) {
            Remove-Item -LiteralPath $ovZipPath -Force
        }
    } else {
        & $LogFn '腳本與設定差分包 SHA-256 相符，略過下載。'
    }

    # 4. Seed options.txt ONLY on brand new install (never overwrite existing options.txt!)
    $optionsPath = Join-Path $gameDir 'options.txt'
    if (-not (Test-Path -LiteralPath $optionsPath)) {
        $defaultOpts = @(
            'lang:zh_tw',
            'renderDistance:8',
            'simulationDistance:6',
            'resourcePacks:["vanilla","mod_resources","file/Factory_TW_Lang","file/FreshAnimations_v1.11.2_1.20+.zip"]'
        )
        [System.IO.File]::WriteAllText($optionsPath, (($defaultOpts -join "`r`n") + "`r`n"), (New-Object System.Text.UTF8Encoding($false)))
        & $LogFn '已建立初始繁體中文與 FreshAnimations 預設選項（進入遊戲會自動完成其餘不衝突鍵位設定）。'
    }

    $nowUtc = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ss.fffZ')

    # 5. Update Official Launcher profile
    if (-not $isCustomDir) {
        & $ProgressFn 95 '正在更新官方啟動器設定檔與記憶體配置...'
        $totalRamGb = 16.0
        try {
            $cs = Get-CimInstance -ClassName Win32_ComputerSystem
            if ($cs -and $cs.TotalPhysicalMemory) {
                $totalRamGb = [math]::Round(($cs.TotalPhysicalMemory / 1GB), 1)
            }
        } catch {
            $totalRamGb = 16.0
        }
        if ($totalRamGb -ge 30) { $maxG = 10; $minG = 4 }
        elseif ($totalRamGb -ge 15) { $maxG = 8; $minG = 4 }
        elseif ($totalRamGb -ge 11) { $maxG = 6; $minG = 3 }
        else { $maxG = 5; $minG = 2 }

        $backupPath = Join-Path $TargetMcDir 'launcher_profiles.json.starfall.bak'
        Copy-Item -LiteralPath $profilesPath -Destination $backupPath -Force

        $profilesObj = ([System.IO.File]::ReadAllText($profilesPath, [System.Text.Encoding]::UTF8)) | ConvertFrom-Json
        if (-not $hadNeoForgeProfile -and ($null -ne $profilesObj.profiles.PSObject.Properties['neoforge'])) {
            $profilesObj.profiles.PSObject.Properties.Remove('neoforge')
        }

        $existingProp = $profilesObj.profiles.PSObject.Properties['starfall_bastion_v2']
        $createdUtc = $nowUtc
        if ($existingProp -and $existingProp.Value -and $existingProp.Value.created) {
            $createdUtc = $existingProp.Value.created
        }

        $javaArgsStr = "-Xmx${maxG}G -Xms${minG}G -XX:+UnlockExperimentalVMOptions -XX:+UseG1GC -XX:G1NewSizePercent=20 -XX:G1ReservePercent=20 -XX:MaxGCPauseMillis=50 -XX:G1HeapRegionSize=32M"
        $profileObj = [PSCustomObject]@{
            created       = $createdUtc
            gameDir       = $gameDir
            icon          = 'Beacon'
            javaArgs      = $javaArgsStr
            lastUsed      = $nowUtc
            lastVersionId = $nfVerId
            name          = "星殞堡壘 Starfall Bastion v2 v$targetVersion"
            type          = 'custom'
        }
        $profilesObj.profiles | Add-Member -MemberType NoteProperty -Name 'starfall_bastion_v2' -Value $profileObj -Force
        [System.IO.File]::WriteAllText($profilesPath, ($profilesObj | ConvertTo-Json -Depth 20), (New-Object System.Text.UTF8Encoding($false)))
        & $LogFn "已更新官方啟動器設定檔（-Xmx${maxG}G -Xms${minG}G）。"
    }

    # 6. Save local state anchor in %LOCALAPPDATA%\StarfallBastion
    [System.IO.Directory]::CreateDirectory($StateDir) | Out-Null
    $stateObj = [ordered]@{
        pack_id = [string]$Manifest.pack_id
        version = $targetVersion
        overrides_sha256 = $targetOverridesSha
        mods_digest = $targetModsDigest
        neoforge_version_id = $nfVerId
        game_dir = $gameDir
        updated_at = $nowUtc
    }
    [System.IO.File]::WriteAllText((Join-Path $StateDir 'installed_state.json'), ($stateObj | ConvertTo-Json -Depth 10), (New-Object System.Text.UTF8Encoding($false)))

    Install-SelfAndShortcut -CreateShortcut $CreateShortcut -LogFn $LogFn
    & $ProgressFn 100 "安裝 / 更新完成！目前版本：v$targetVersion"
    return 'UPDATED'
}

function Start-OfficialLauncher {
    $storeAppShell = 'shell:AppsFolder\Microsoft.4297127D64EC6_8wekyb3d8bbwe!Minecraft'
    $pkgDir = Join-Path $env:LOCALAPPDATA 'Packages\Microsoft.4297127D64EC6_8wekyb3d8bbwe'
    $legacyExe = 'C:\Program Files (x86)\Minecraft Launcher\MinecraftLauncher.exe'
    $progExe = 'C:\Program Files\Minecraft Launcher\MinecraftLauncher.exe'
    if (Test-Path -LiteralPath $pkgDir) {
        Start-Process 'explorer.exe' -ArgumentList $storeAppShell
    } elseif (Test-Path -LiteralPath $legacyExe) {
        Start-Process $legacyExe
    } elseif (Test-Path -LiteralPath $progExe) {
        Start-Process $progExe
    } else {
        [System.Windows.Forms.MessageBox]::Show('找不到官方 Minecraft 啟動器執行檔，請自行從開始選單開啟！', '提示') | Out-Null
    }
}

if ($HeadlessTest) {
    $log = { param($msg) Write-Host "[StarfallUpdater] $msg" }
    $prog = { param($pct, $txt) Write-Host "  [$pct%] $txt" }
    $manifest = Get-CloudManifest
    $local = Get-LocalState -PackId ([string]$manifest.pack_id)
    Write-Host "[StarfallUpdater] Local=$($local.version) Cloud=$($manifest.version)"
    $res = Invoke-InstallOrUpdate -Manifest $manifest -LocalState $local -Force ([bool]$ForceReinstall) -CreateShortcut (-not [bool]$NoDesktopShortcut) -LogFn $log -ProgressFn $prog
    Write-Host "[StarfallUpdater] RESULT=$res"
    exit 0
}

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
[System.Windows.Forms.Application]::EnableVisualStyles()

$fontBase = New-Object System.Drawing.Font('Microsoft JhengHei', 9.5)
$fontTitle = New-Object System.Drawing.Font('Microsoft JhengHei', 14, [System.Drawing.FontStyle]::Bold)
$fontBold = New-Object System.Drawing.Font('Microsoft JhengHei', 10, [System.Drawing.FontStyle]::Bold)

$form = New-Object System.Windows.Forms.Form
$form.Text = '星殞堡壘 Starfall Bastion - GitHub 差分安裝 & 更新器'
$form.Size = New-Object System.Drawing.Size(640, 520)
$form.FormBorderStyle = [System.Windows.Forms.FormBorderStyle]::FixedDialog
$form.MaximizeBox = $false
$form.StartPosition = [System.Windows.Forms.FormStartPosition]::CenterScreen
$form.BackColor = [System.Drawing.Color]::FromArgb(245, 247, 250)
$form.Font = $fontBase

$lblTitle = New-Object System.Windows.Forms.Label
$lblTitle.Text = '星殞堡壘 Starfall Bastion（雲端差分安裝與更新器）'
$lblTitle.Font = $fontTitle
$lblTitle.Location = New-Object System.Drawing.Point(20, 16)
$lblTitle.Size = New-Object System.Drawing.Size(585, 32)
$form.Controls.Add($lblTitle)

$grpInfo = New-Object System.Windows.Forms.GroupBox
$grpInfo.Text = '版本狀態'
$grpInfo.Location = New-Object System.Drawing.Point(20, 56)
$grpInfo.Size = New-Object System.Drawing.Size(584, 102)
$form.Controls.Add($grpInfo)

$lblLocalVer = New-Object System.Windows.Forms.Label
$lblLocalVer.Text = '本機版本：檢查中...'
$lblLocalVer.Location = New-Object System.Drawing.Point(16, 26)
$lblLocalVer.Size = New-Object System.Drawing.Size(260, 22)
$grpInfo.Controls.Add($lblLocalVer)

$lblCloudVer = New-Object System.Windows.Forms.Label
$lblCloudVer.Text = '雲端最新：檢查中...'
$lblCloudVer.Location = New-Object System.Drawing.Point(300, 26)
$lblCloudVer.Size = New-Object System.Drawing.Size(260, 22)
$grpInfo.Controls.Add($lblCloudVer)

$lblBanner = New-Object System.Windows.Forms.Label
$lblBanner.Text = '正在連線 GitHub 檢查最新版本...'
$lblBanner.Font = $fontBold
$lblBanner.ForeColor = [System.Drawing.Color]::FromArgb(0, 95, 184)
$lblBanner.Location = New-Object System.Drawing.Point(16, 60)
$lblBanner.Size = New-Object System.Drawing.Size(550, 26)
$grpInfo.Controls.Add($lblBanner)

$progressBar = New-Object System.Windows.Forms.ProgressBar
$progressBar.Location = New-Object System.Drawing.Point(20, 170)
$progressBar.Size = New-Object System.Drawing.Size(584, 24)
$progressBar.Minimum = 0
$progressBar.Maximum = 100
$form.Controls.Add($progressBar)

$lblProgress = New-Object System.Windows.Forms.Label
$lblProgress.Text = '準備就緒'
$lblProgress.Location = New-Object System.Drawing.Point(20, 198)
$lblProgress.Size = New-Object System.Drawing.Size(584, 22)
$form.Controls.Add($lblProgress)

$txtLog = New-Object System.Windows.Forms.TextBox
$txtLog.Multiline = $true
$txtLog.ScrollBars = [System.Windows.Forms.ScrollBars]::Vertical
$txtLog.ReadOnly = $true
$txtLog.BackColor = [System.Drawing.Color]::White
$txtLog.Location = New-Object System.Drawing.Point(20, 226)
$txtLog.Size = New-Object System.Drawing.Size(584, 155)
$form.Controls.Add($txtLog)

$chkShortcut = New-Object System.Windows.Forms.CheckBox
$chkShortcut.Text = '在桌面建立「星殞堡壘 更新與啟動」捷徑'
$chkShortcut.Checked = $true
$chkShortcut.Location = New-Object System.Drawing.Point(20, 390)
$chkShortcut.Size = New-Object System.Drawing.Size(320, 24)
$form.Controls.Add($chkShortcut)

$chkForce = New-Object System.Windows.Forms.CheckBox
$chkForce.Text = '強制重新校驗並覆蓋檔案'
$chkForce.Checked = $false
$chkForce.Location = New-Object System.Drawing.Point(360, 390)
$chkForce.Size = New-Object System.Drawing.Size(244, 24)
$form.Controls.Add($chkForce)

$btnAction = New-Object System.Windows.Forms.Button
$btnAction.Text = '一鍵安裝 / 差分更新'
$btnAction.Font = $fontBold
$btnAction.BackColor = [System.Drawing.Color]::FromArgb(16, 124, 16)
$btnAction.ForeColor = [System.Drawing.Color]::White
$btnAction.FlatStyle = [System.Windows.Forms.FlatStyle]::Flat
$btnAction.Location = New-Object System.Drawing.Point(20, 424)
$btnAction.Size = New-Object System.Drawing.Size(190, 38)
$form.Controls.Add($btnAction)

$btnLaunch = New-Object System.Windows.Forms.Button
$btnLaunch.Text = '開啟官方 Minecraft 啟動器'
$btnLaunch.Location = New-Object System.Drawing.Point(224, 424)
$btnLaunch.Size = New-Object System.Drawing.Size(220, 38)
$form.Controls.Add($btnLaunch)

$btnCheck = New-Object System.Windows.Forms.Button
$btnCheck.Text = '重新檢查更新'
$btnCheck.Location = New-Object System.Drawing.Point(458, 424)
$btnCheck.Size = New-Object System.Drawing.Size(146, 38)
$form.Controls.Add($btnCheck)

$guiLog = {
    param([string]$msg)
    $ts = (Get-Date).ToString('HH:mm:ss')
    $txtLog.AppendText("[$ts] $msg`r`n")
    [System.Windows.Forms.Application]::DoEvents()
}

$guiProg = {
    param([int]$pct, [string]$statusText)
    $clamped = [math]::Max(0, [math]::Min(100, $pct))
    $progressBar.Value = $clamped
    $lblProgress.Text = $statusText
    [System.Windows.Forms.Application]::DoEvents()
}

$refreshCloudStatus = {
    $txtLog.Clear()
    $lblBanner.Text = '正在連線 GitHub 檢查最新版本...'
    $lblBanner.ForeColor = [System.Drawing.Color]::FromArgb(0, 95, 184)
    [System.Windows.Forms.Application]::DoEvents()
    try {
        $m = Get-CloudManifest
        $loc = Get-LocalState -PackId ([string]$m.pack_id)
        $targetOvSha = ([string]$m.overrides_client.sha256).ToLowerInvariant()
        $targetDigest = Get-ManifestModsDigest -Manifest $m

        $lblLocalVer.Text = if ($loc.installed) { "本機版本：v$($loc.version)" } else { '本機版本：尚未安裝' }
        $lblCloudVer.Text = "雲端最新：v$($m.version) (MC $($m.minecraft_version))"

        if ($m.changelog) {
            $txtLog.AppendText("=== 雲端最新版本 v$($m.version) 更新內容 ===`r`n")
            foreach ($line in $m.changelog) {
                $txtLog.AppendText("• $line`r`n")
            }
            $txtLog.AppendText("`r`n")
        }

        if (-not $loc.installed) {
            $lblBanner.Text = "偵測到尚未安裝《星殞堡壘》，請點擊「立即安裝 v$($m.version)」！"
            $lblBanner.ForeColor = [System.Drawing.Color]::FromArgb(0, 95, 184)
            $btnAction.Text = "立即安裝 v$($m.version)"
            $btnAction.BackColor = [System.Drawing.Color]::FromArgb(16, 124, 16)
        } elseif (($loc.version -eq $m.version) -and ($loc.overrides_sha256 -eq $targetOvSha) -and ($loc.mods_digest -eq $targetDigest)) {
            $lblBanner.Text = "已是最新版本 v$($m.version)，可直接開啟官方啟動器遊玩！"
            $lblBanner.ForeColor = [System.Drawing.Color]::FromArgb(16, 124, 16)
            $btnAction.Text = "已是最新 (v$($m.version))"
            $btnAction.BackColor = [System.Drawing.Color]::FromArgb(90, 100, 110)
        } else {
            $lblBanner.Text = "發現新版！可從 v$($loc.version) 差分升級到 v$($m.version)"
            $lblBanner.ForeColor = [System.Drawing.Color]::FromArgb(180, 83, 9)
            $btnAction.Text = "立即更新至 v$($m.version)"
            $btnAction.BackColor = [System.Drawing.Color]::FromArgb(197, 90, 17)
        }
    } catch {
        $lblBanner.Text = '檢查雲端版本失敗，請檢查網路連線'
        $lblBanner.ForeColor = [System.Drawing.Color]::Red
        & $guiLog "[錯誤] $($_.Exception.Message)"
    }
}

$btnCheck.Add_Click({ & $refreshCloudStatus })
$btnLaunch.Add_Click({ Start-OfficialLauncher })

$btnAction.Add_Click({
    $btnAction.Enabled = $false
    $btnCheck.Enabled = $false
    $btnLaunch.Enabled = $false
    try {
        $m = Get-CloudManifest
        $loc = Get-LocalState -PackId ([string]$m.pack_id)
        $res = Invoke-InstallOrUpdate -Manifest $m -LocalState $loc -Force $chkForce.Checked -CreateShortcut $chkShortcut.Checked -LogFn $guiLog -ProgressFn $guiProg
        & $refreshCloudStatus
        if ($res -eq 'UPDATED') {
            [System.Windows.Forms.MessageBox]::Show(
                "《星殞堡壘 Starfall Bastion v2 v$($m.version)》差分安裝 / 更新完成！`r`n`r`n請按「開啟官方 Minecraft 啟動器」，左下角選擇「星殞堡壘」即可開始遊玩！",
                '更新完成',
                [System.Windows.Forms.MessageBoxButtons]::OK,
                [System.Windows.Forms.MessageBoxIcon]::Information
            ) | Out-Null
        } elseif ($res -eq 'UP_TO_DATE') {
            [System.Windows.Forms.MessageBox]::Show(
                "你目前已經是最新版本 v$($m.version)，直接開啟官方啟動器遊玩即可！",
                '檢查完成',
                [System.Windows.Forms.MessageBoxButtons]::OK,
                [System.Windows.Forms.MessageBoxIcon]::Information
            ) | Out-Null
        }
    } catch {
        $lblProgress.Text = '發生錯誤'
        $lblBanner.Text = '安裝 / 更新失敗'
        $lblBanner.ForeColor = [System.Drawing.Color]::Red
        & $guiLog "[錯誤] $($_.Exception.Message)"
        [System.Windows.Forms.MessageBox]::Show($_.Exception.Message, '錯誤', [System.Windows.Forms.MessageBoxButtons]::OK, [System.Windows.Forms.MessageBoxIcon]::Error) | Out-Null
    } finally {
        $btnAction.Enabled = $true
        $btnCheck.Enabled = $true
        $btnLaunch.Enabled = $true
    }
})

$form.Add_Shown({ & $refreshCloudStatus })
[void]$form.ShowDialog()
