param(
    [string]$ServerDir = (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)),
    [string]$ManifestUrl = 'https://github.com/leacender01/2026_Starfall_Bastion_v2/releases/latest/download/manifest.json',
    [switch]$Force,
    [switch]$DryRun,
    [switch]$WipeWorld
)

$ErrorActionPreference = 'Continue'
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Get-FileHashLower {
    param(
        [string]$FilePath,
        [ValidateSet('SHA1', 'SHA256')]
        [string]$Algorithm = 'SHA1'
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

function Invoke-DownloadFile {
    param([string]$Url, [string]$OutFile, [bool]$RequireZip = $true)
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $parent = Split-Path -Parent $OutFile
    if (-not (Test-Path -LiteralPath $parent)) {
        [System.IO.Directory]::CreateDirectory($parent) | Out-Null
    }
    if (Test-Path -LiteralPath $OutFile) { Remove-Item -LiteralPath $OutFile -Force }
    $req = [System.Net.HttpWebRequest]::Create($Url)
    $req.Method = 'GET'
    $req.AllowAutoRedirect = $true
    $req.Timeout = 30000
    $req.CachePolicy = New-Object System.Net.Cache.HttpRequestCachePolicy([System.Net.Cache.HttpRequestCacheLevel]::NoCacheNoStore)
    $req.Headers.Add('Cache-Control', 'no-cache')
    $req.UserAgent = 'StarfallBastionV2ServerUpdater/1.0'
    $resp = $req.GetResponse()
    try {
        $inStream = $resp.GetResponseStream()
        $outStream = [System.IO.File]::Create($OutFile)
        try {
            $buf = New-Object byte[] 131072
            $first = $true
            while (($n = $inStream.Read($buf, 0, $buf.Length)) -gt 0) {
                if ($first) {
                    $first = $false
                    if ($RequireZip -and ($n -lt 2 -or $buf[0] -ne 0x50 -or $buf[1] -ne 0x4B)) {
                        throw "Invalid archive response from $Url"
                    }
                }
                $outStream.Write($buf, 0, $n)
            }
        } finally {
            $outStream.Dispose()
            $inStream.Dispose()
        }
    } finally {
        $resp.Dispose()
    }
}

Write-Host '[StarfallV2ServerUpdater] Checking cloud manifest...'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$ts = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$fetchManifestUrl = if ($ManifestUrl.Contains('?')) { "${ManifestUrl}&t=${ts}" } else { "${ManifestUrl}?t=${ts}" }
$req = [System.Net.HttpWebRequest]::Create($fetchManifestUrl)
$req.Method = 'GET'
$req.AllowAutoRedirect = $true
$req.CachePolicy = New-Object System.Net.Cache.HttpRequestCachePolicy([System.Net.Cache.HttpRequestCacheLevel]::NoCacheNoStore)
$req.Headers.Add('Cache-Control', 'no-cache')
$req.UserAgent = 'StarfallBastionV2ServerUpdater/1.0'
$resp = $req.GetResponse()
try {
    $sr = New-Object System.IO.StreamReader($resp.GetResponseStream(), [System.Text.Encoding]::UTF8)
    $raw = $sr.ReadToEnd()
    $sr.Dispose()
} finally {
    $resp.Dispose()
}
$manifest = $raw | ConvertFrom-Json
Write-Host "[StarfallV2ServerUpdater] Target version: v$($manifest.version) (MC $($manifest.minecraft_version))"

$modsDir = Join-Path $ServerDir 'mods'
[System.IO.Directory]::CreateDirectory($modsDir) | Out-Null

$expected = @{}
foreach ($m in $manifest.mods) {
    if ($m.side -eq 'both' -or $m.side -eq 'server') {
        $expected[[string]$m.filename] = $m
    }
}

$obsolete = @()
foreach ($f in (Get-ChildItem -LiteralPath $modsDir -Filter '*.jar' -File -ErrorAction SilentlyContinue)) {
    if (-not $expected.ContainsKey($f.Name)) {
        $obsolete += $f
    }
}

$toDownload = @()
foreach ($kv in $expected.GetEnumerator()) {
    $dst = Join-Path $modsDir $kv.Key
    $m = $kv.Value
    $need = $true
    if ((-not $Force) -and (Test-Path -LiteralPath $dst) -and (-not [string]::IsNullOrWhiteSpace([string]$m.sha1))) {
        if ((Get-FileHashLower -FilePath $dst -Algorithm 'SHA1') -eq ([string]$m.sha1).ToLowerInvariant()) {
            $need = $false
        }
    }
    if ($need) { $toDownload += $m }
}

Write-Host "[StarfallV2ServerUpdater] Server mods: total=$($expected.Count), skip=$($expected.Count - $toDownload.Count), download=$($toDownload.Count), remove=$($obsolete.Count)"
if (-not $DryRun) {
    $stagingDir = Join-Path $ServerDir '_update_staging'
    $backupDir = Join-Path $ServerDir '_update_backup'
    if (Test-Path -LiteralPath $stagingDir) { Remove-Item -LiteralPath $stagingDir -Recurse -Force }
    if (Test-Path -LiteralPath $backupDir) { Remove-Item -LiteralPath $backupDir -Recurse -Force }
    [System.IO.Directory]::CreateDirectory($stagingDir) | Out-Null
    $stagedModsDir = Join-Path $stagingDir 'mods'
    [System.IO.Directory]::CreateDirectory($stagedModsDir) | Out-Null

    try {
        foreach ($m in $toDownload) {
            $tmp = Join-Path $stagedModsDir ([string]$m.filename)
            Write-Host "  -> Staging $($m.filename)..."
            Invoke-DownloadFile -Url ([string]$m.url) -OutFile $tmp -RequireZip $true
            if (-not [string]::IsNullOrWhiteSpace([string]$m.sha1)) {
                $actual = Get-FileHashLower -FilePath $tmp -Algorithm 'SHA1'
                if ($actual -ne ([string]$m.sha1).ToLowerInvariant()) {
                    throw "SHA-1 mismatch for $($m.filename): $actual != $($m.sha1)"
                }
            }
        }

        $ovTmp = Join-Path $stagingDir '_overrides_server.zip'
        $ovUrl = [string]$manifest.overrides_server.url
        $ovSha = ([string]$manifest.overrides_server.sha256).ToLowerInvariant()
        Write-Host '[StarfallV2ServerUpdater] Staging overrides_server.zip...'
        Invoke-DownloadFile -Url $ovUrl -OutFile $ovTmp -RequireZip $true
        $actualOv = Get-FileHashLower -FilePath $ovTmp -Algorithm 'SHA256'
        if ($actualOv -ne $ovSha) {
            throw "overrides_server.zip SHA-256 mismatch: $actualOv != $ovSha"
        }

        $stagedOverrides = Join-Path $stagingDir 'overrides'
        [System.IO.Directory]::CreateDirectory($stagedOverrides) | Out-Null
        $stagedRoot = [System.IO.Path]::GetFullPath($stagedOverrides)
        if (-not $stagedRoot.EndsWith([System.IO.Path]::DirectorySeparatorChar)) {
            $stagedRoot += [System.IO.Path]::DirectorySeparatorChar
        }
        $zip = [System.IO.Compression.ZipFile]::OpenRead($ovTmp)
        $cnt = 0
        try {
            foreach ($entry in $zip.Entries) {
                if ($entry.FullName.EndsWith('/') -or $entry.FullName.EndsWith('\') -or [string]::IsNullOrEmpty($entry.Name)) { continue }
                $rel = $entry.FullName.Replace('/', [System.IO.Path]::DirectorySeparatorChar)
                $dst = [System.IO.Path]::GetFullPath((Join-Path $stagedOverrides $rel))
                if (-not $dst.StartsWith($stagedRoot, [System.StringComparison]::OrdinalIgnoreCase)) { continue }
                $par = Split-Path -Parent $dst
                if (-not (Test-Path -LiteralPath $par)) { [System.IO.Directory]::CreateDirectory($par) | Out-Null }
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $dst, $true)
                $cnt++
            }
        } finally {
            $zip.Dispose()
        }

        $managed = @('config\starfall', 'defaultconfigs', 'datapacks', 'tacz')
        [System.IO.Directory]::CreateDirectory($backupDir) | Out-Null
        $backupMods = Join-Path $backupDir 'mods'
        [System.IO.Directory]::CreateDirectory($backupMods) | Out-Null
        $overwrittenConfigRoot = Join-Path $backupDir '_overwritten_configs'
        $backedUpConfigs = @()
        $createdConfigs = @()

        try {
            foreach ($f in $obsolete) {
                Move-Item -LiteralPath $f.FullName -Destination (Join-Path $backupMods $f.Name) -Force
            }
            foreach ($m in $toDownload) {
                $fname = [string]$m.filename
                $liveJar = Join-Path $modsDir $fname
                if (Test-Path -LiteralPath $liveJar) {
                    Copy-Item -LiteralPath $liveJar -Destination (Join-Path $backupMods $fname) -Force
                }
                Move-Item -LiteralPath (Join-Path $stagedModsDir $fname) -Destination $liveJar -Force
            }
            foreach ($sub in $managed) {
                $livePath = Join-Path $ServerDir $sub
                $bakPath = Join-Path $backupDir $sub
                if (Test-Path -LiteralPath $livePath) {
                    $bakPar = Split-Path -Parent $bakPath
                    if (-not (Test-Path -LiteralPath $bakPar)) { [System.IO.Directory]::CreateDirectory($bakPar) | Out-Null }
                    Move-Item -LiteralPath $livePath -Destination $bakPath -Force
                }
            }
            $fullRoot = [System.IO.Path]::GetFullPath($ServerDir)
            if (-not $fullRoot.EndsWith([System.IO.Path]::DirectorySeparatorChar)) {
                $fullRoot += [System.IO.Path]::DirectorySeparatorChar
            }
            foreach ($srcFile in (Get-ChildItem -LiteralPath $stagedOverrides -Recurse -File)) {
                $relPath = $srcFile.FullName.Substring($stagedRoot.Length)
                $liveDest = [System.IO.Path]::GetFullPath((Join-Path $ServerDir $relPath))
                if (-not $liveDest.StartsWith($fullRoot, [System.StringComparison]::OrdinalIgnoreCase)) { continue }
                $relNorm = $relPath.Replace('/', '\').TrimStart('\')
                if ($relNorm.StartsWith('config\', [System.StringComparison]::OrdinalIgnoreCase) -and -not $relNorm.StartsWith('config\starfall\', [System.StringComparison]::OrdinalIgnoreCase)) {
                    if (Test-Path -LiteralPath $liveDest) {
                        $cfgBak = Join-Path $overwrittenConfigRoot $relNorm
                        $cfgBakPar = Split-Path -Parent $cfgBak
                        if (-not (Test-Path -LiteralPath $cfgBakPar)) { [System.IO.Directory]::CreateDirectory($cfgBakPar) | Out-Null }
                        Copy-Item -LiteralPath $liveDest -Destination $cfgBak -Force
                        $backedUpConfigs += @{ Live = $liveDest; Bak = $cfgBak }
                    } else {
                        $createdConfigs += $liveDest
                    }
                }
                $livePar = Split-Path -Parent $liveDest
                if (-not (Test-Path -LiteralPath $livePar)) { [System.IO.Directory]::CreateDirectory($livePar) | Out-Null }
                Copy-Item -LiteralPath $srcFile.FullName -Destination $liveDest -Force
            }
        } catch {
            Write-Host "[StarfallV2ServerUpdater] Swap error, rolling back: $($_.Exception.Message)"
            foreach ($sub in $managed) {
                $livePath = Join-Path $ServerDir $sub
                $bakPath = Join-Path $backupDir $sub
                if (Test-Path -LiteralPath $bakPath) {
                    if (Test-Path -LiteralPath $livePath) { Remove-Item -LiteralPath $livePath -Recurse -Force }
                    Move-Item -LiteralPath $bakPath -Destination $livePath -Force
                }
            }
            foreach ($cNew in $createdConfigs) {
                if (Test-Path -LiteralPath $cNew) { Remove-Item -LiteralPath $cNew -Force }
            }
            foreach ($cBak in $backedUpConfigs) {
                if (Test-Path -LiteralPath $cBak.Bak) {
                    $cPar = Split-Path -Parent $cBak.Live
                    if (-not (Test-Path -LiteralPath $cPar)) { [System.IO.Directory]::CreateDirectory($cPar) | Out-Null }
                    Copy-Item -LiteralPath $cBak.Bak -Destination $cBak.Live -Force
                }
            }
            foreach ($jarBak in (Get-ChildItem -LiteralPath $backupMods -Filter '*.jar' -File -ErrorAction SilentlyContinue)) {
                Move-Item -LiteralPath $jarBak.FullName -Destination (Join-Path $modsDir $jarBak.Name) -Force
            }
            throw
        }

        if ($WipeWorld) {
            $tsBak = Get-Date -Format 'yyyyMMdd_HHmmss'
            $worldBakDir = Join-Path $ServerDir "_world_backups\world_backup_$tsBak"
            foreach ($wName in @('world', 'world_nether', 'world_the_end')) {
                $worldDir = Join-Path $ServerDir $wName
                if (Test-Path -LiteralPath $worldDir) {
                    if (-not (Test-Path -LiteralPath $worldBakDir)) { [System.IO.Directory]::CreateDirectory($worldBakDir) | Out-Null }
                    Move-Item -LiteralPath $worldDir -Destination (Join-Path $worldBakDir $wName) -Force
                    Write-Host "[StarfallV2ServerUpdater] Backed up and cleared $wName -> $worldBakDir\$wName"
                }
            }
        }
        Write-Host "[StarfallV2ServerUpdater] Atomically updated $cnt server override files."
    } finally {
        if (Test-Path -LiteralPath $stagingDir) { Remove-Item -LiteralPath $stagingDir -Recurse -Force }
        if (Test-Path -LiteralPath $backupDir) { Remove-Item -LiteralPath $backupDir -Recurse -Force }
    }
}
Write-Host '[StarfallV2ServerUpdater] OK'
