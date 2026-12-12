<#
.SYNOPSIS
  Gitee 附件按配额淘汰（方案 A：空间不够就删最老的版本）

.DESCRIPTION
  Gitee 免费仓库的附件总容量只有 1024 MB。本脚本的原则是：
    1. 空间够就一个都不删，历史版本全留着；
    2. 空间不够时，从最老的版本开始，整版删掉它的 jar / exe / zip，一直删到够为止；
    3. 没有安装包的版本，其 update.json 里若还写 Gitee 直链就是死链，顺手改回 GitHub。

  发版流程里由 release.ps1 自动调用（NeedMB 传本版 jar+exe 的大小，为上传后预留空间）；
  也可以单独跑，用于手工腾空间（NeedMB 默认 0，即只保证余量不低于 ReserveMB）。

.PARAMETER NeedMB
  本次还要放进去多少 MB（发版时传本版 jar+exe 之和）。默认 0。

.PARAMETER MinKeep
  无论如何保留最新的几个版本不动，防止极端情况下删到最新版。默认 1。

.PARAMETER DryRun
  只打印会删什么、能释放多少，不动任何数据。

.EXAMPLE
  .\gitee-rotate.ps1 -NeedMB 23 -DryRun
  .\gitee-rotate.ps1 -NeedMB 23
#>
[CmdletBinding()]
param(
    [string]$Repo = "polarisve/FlintSparkLauncher",
    [double]$NeedMB = 0,
    [int]$MinKeep = 1,
    [int]$QuotaMB = 1024,
    [int]$ReserveMB = 8,
    [string]$WorkDir = "",
    [string]$Token = "",
    [switch]$DryRun,
    [switch]$SkipRewrite
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
if (-not $WorkDir) { $WorkDir = Join-Path $env:TEMP ("gitee-rotate-" + [guid]::NewGuid().ToString("N").Substring(0, 8)) }
if (-not (Test-Path $WorkDir)) { New-Item -ItemType Directory -Path $WorkDir -Force | Out-Null }

if (-not $Token) {
    $secFile = Join-Path $root "fsl-secrets.properties"
    if (-not (Test-Path $secFile)) { throw "找不到 $secFile，无法读取 gitee.token" }
    $secrets = Get-Content $secFile -Encoding UTF8
    $Token = (($secrets | Where-Object { $_ -like "gitee.token=*" }) -replace '^gitee\.token=', '').Trim()
}
if (-not $Token) { throw "没有 gitee.token，无法调用 Gitee API" }

$api = "https://gitee.com/api/v5/repos/$Repo"
$tmp = Join-Path $WorkDir "rotate.json"

function Get-ReleaseList {
    $acc = @()
    for ($p = 1; $p -le 10; $p++) {
        curl.exe -s -m 60 -o $tmp "$api/releases?access_token=$Token&per_page=100&page=$p"
        $raw = Get-Content $tmp -Raw -Encoding UTF8
        if (-not $raw) { break }
        $parsed = $raw | ConvertFrom-Json
        $chunk = @($parsed)
        if ($chunk.Count -eq 0) { break }
        $acc += $chunk
        if ($chunk.Count -lt 100) { break }
    }
    return $acc
}

function Get-Attachments($releaseId) {
    curl.exe -s -m 60 -o $tmp "$api/releases/$releaseId/attach_files?access_token=$Token&per_page=100"
    $raw = Get-Content $tmp -Raw -Encoding UTF8
    if (-not $raw) { return @() }
    $parsed = $raw | ConvertFrom-Json
    return @($parsed)
}

function Get-VersionKey($tagName) {
    if ($tagName -match '(\d+(?:\.\d+)+)') { return [version]$Matches[1] }
    return [version]'0.0.0'
}

function Measure-Usage($releases) {
    $used = [int64]0
    foreach ($r in $releases) {
        foreach ($a in (Get-Attachments $r.id)) { $used += [int64]$a.size }
    }
    return $used
}

# ---- 1. 盘点 ----
$releases = @(Get-ReleaseList)
if ($releases.Count -eq 0) { throw "Gitee releases 列表为空，检查 token 或网络" }

$usedBytes = [int64]0
$versions = @()
foreach ($r in $releases) {
    $atts = @(Get-Attachments $r.id)
    foreach ($a in $atts) { $usedBytes += [int64]$a.size }
    if ([string]$r.tag_name -eq "latest") { continue }
    $versions += [pscustomobject]@{
        Tag     = [string]$r.tag_name
        Id      = [int64]$r.id
        Key     = (Get-VersionKey ([string]$r.tag_name))
        Attachs = $atts
    }
}

$ordered = @($versions | Sort-Object Key -Descending)   # 最新在前
$budgetBytes = [int64](($QuotaMB - $ReserveMB) * 1MB)   # 允许占用的上限（留出缓冲）
$needBytes = [int64]($NeedMB * 1MB)

Write-Host ("Gitee：{0} 个版本 + latest 索引，附件 {1:N2} MB / {2} MB（留 {3} MB 缓冲，上限 {4} MB）" -f `
        $ordered.Count, ($usedBytes / 1MB), $QuotaMB, $ReserveMB, ($QuotaMB - $ReserveMB))
if ($needBytes -gt 0) {
    Write-Host ("本次还要放进去 {0:N2} MB，需要把占用压到 {1:N2} MB 以内" -f ($needBytes / 1MB), (($budgetBytes - $needBytes) / 1MB))
}

# ---- 2. 需要腾空间吗 ----
$removedBytes = [int64]0
$removedCount = 0
$rewrittenCount = 0
$touchedTags = @()
$finalBytes = $usedBytes

if (($usedBytes + $needBytes) -le $budgetBytes) {
    Write-Host "配额充足，本次不删除任何老版本。"
}
else {
    # 从最老的版本开始，整版淘汰安装包，直到装得下为止
    $candidates = @()
    for ($i = $ordered.Count - 1; $i -ge $MinKeep; $i--) { $candidates += $ordered[$i] }
    Write-Host ("需要清理，候选 {0} 个老版本（保护最新 {1} 个）" -f $candidates.Count, $MinKeep)

    foreach ($v in $candidates) {
        if (($finalBytes + $needBytes) -le $budgetBytes) { break }
        $pkgs = @($v.Attachs | Where-Object { $_.name -match '\.(jar|exe|zip)$' })
        if ($pkgs.Count -eq 0) { continue }

        $touchedTags += $v.Tag
        foreach ($a in $pkgs) {
            if ($DryRun) {
                Write-Host ("[DryRun] 将删除 {0} / {1}（{2:N2} MB）" -f $v.Tag, $a.name, ($a.size / 1MB))
                $removedBytes += [int64]$a.size
                $removedCount++
                $finalBytes -= [int64]$a.size
                continue
            }
            $code = (curl.exe -s -m 300 -o NUL -w "%{http_code}" -X DELETE "$api/releases/$($v.Id)/attach_files/$($a.id)?access_token=$Token").Trim()
            if ($code -eq "204") {
                $removedBytes += [int64]$a.size
                $removedCount++
                $finalBytes -= [int64]$a.size
                Write-Host ("已删除 {0} / {1}（释放 {2:N2} MB）" -f $v.Tag, $a.name, ($a.size / 1MB))
            }
            else {
                Write-Host ("删除失败 {0} / {1}：HTTP {2}" -f $v.Tag, $a.name, $code)
            }
        }

        # 安装包没了，这个版本的 update.json 若仍写 Gitee 直链就是死链，改回 GitHub
        if ($DryRun -or $SkipRewrite) { continue }
        $uj = @($v.Attachs | Where-Object { $_.name -eq "update.json" }) | Select-Object -First 1
        if (-not $uj -or -not $uj.browser_download_url) { continue }
        $dl = Join-Path $WorkDir "old-update.json"
        $rw = Join-Path $WorkDir "new-update.json"
        try {
            curl.exe -s -m 60 -o $dl $uj.browser_download_url
            $old = Get-Content $dl -Raw -Encoding UTF8 | ConvertFrom-Json
            $ov = [string]$old.version
            if (-not $ov) { continue }
            $ghJar = "https://github.com/$Repo/releases/download/v$ov/FSL-$ov.jar"
            $old.jar = $ghJar
            $old.mirrors = @($ghJar)
            $old.page = "https://gitee.com/$Repo/releases/tag/v$ov"
            [IO.File]::WriteAllText($rw, ($old | ConvertTo-Json -Depth 6), (New-Object Text.UTF8Encoding($false)))
            $delCode = (curl.exe -s -m 60 -o NUL -w "%{http_code}" -X DELETE "$api/releases/$($v.Id)/attach_files/$($uj.id)?access_token=$Token").Trim()
            $upCode = (curl.exe -s -m 120 -o NUL -w "%{http_code}" -X POST -F "access_token=$Token" -F "file=@$rw" "$api/releases/$($v.Id)/attach_files").Trim()
            if ($delCode -eq "204" -and $upCode -match '^(200|201)$') {
                $rewrittenCount++
                Write-Host ("已把 {0} 的 update.json 改回 GitHub 直链" -f $v.Tag)
            }
            else {
                Write-Host ("警告：{0} 的 update.json 改写失败（删 {1} / 传 {2}），客户端会先试失效的 Gitee 链接再切 mirrors" -f $v.Tag, $delCode, $upCode)
            }
        }
        catch {
            Write-Host ("警告：{0} 的 update.json 改写异常：{1}" -f $v.Tag, $_.Exception.Message)
        }
        finally {
            Remove-Item $dl, $rw -Force -ErrorAction SilentlyContinue
        }
    }

    if (($finalBytes + $needBytes) -gt $budgetBytes) {
        Write-Host "警告：已淘汰到保护线（最新 $MinKeep 个）仍然装不下，发版时本版安装包会被降级到只发索引。"
    }
}

# ---- 3. 复核真实占用 ----
if (-not $DryRun) { $finalBytes = Measure-Usage @(Get-ReleaseList) }
Remove-Item $tmp -Force -ErrorAction SilentlyContinue
$finalMB = [math]::Round($finalBytes / 1MB, 2)
$freeMB = [math]::Round($QuotaMB - $finalMB, 2)

Write-Host ""
if ($removedCount -gt 0) {
    Write-Host ("清理完成：淘汰 {0} 个老版本、共 {1} 个安装包，释放 {2:N2} MB；改写 {3} 个 update.json" -f $touchedTags.Count, $removedCount, ($removedBytes / 1MB), $rewrittenCount)
    if ($touchedTags.Count -gt 0) { Write-Host ("本次淘汰的版本：{0}" -f (($touchedTags | Sort-Object) -join ', ')) }
}
else {
    Write-Host "本次没有删除任何附件。"
}
Write-Host ("Gitee 现占用 {0:N2} MB / {1} MB，余量 {2:N2} MB" -f $finalMB, $QuotaMB, $freeMB)
if ($freeMB -lt $ReserveMB) { Write-Host "警告：余量已低于缓冲线，下次发版可能装不下安装包。" }
if ($DryRun) { Write-Host "这是 DryRun，没有删除任何数据。" }

Write-Output ("GITEE_USED_MB=" + $finalMB.ToString("F2", [Globalization.CultureInfo]::InvariantCulture))
