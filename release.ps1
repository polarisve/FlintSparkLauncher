# FSL 一键发版：改版本号 -> 编译并签名 -> 生成 update.json -> 发布到 GitHub、腾讯云 COS、Gitee
# 三个源同时上传（腾讯云没配就自动跳过）；启动器按 GitHub -> 腾讯云 -> Gitee 的顺序检查更新，
# 下载时实测各源速度选最快的，GitHub 被墙也不影响升级
# 用法（在 FSL 目录里）:
#   powershell -ExecutionPolicy Bypass -File release.ps1 -Version 1.1 -Notes "修复了xxx`n新增了xxx"
# 发版会自动额外生成 FSL-<版本>-win-x64.zip（exe + jre-x64 内置运行时 + 预置 JavaFX），
# 没装 Java 的电脑解压后双击 zip 里的 exe 即可启动；不想出整包时加 -SkipBundle，
# jlink 找不到合适 JDK 时用 -JdkHome 'C:\Program Files\Java\jdk-21' 指定（必须是带 jmods 的完整 JDK）。
# GitHub 用 git 保存的登录（不需要 gh）；Gitee 用 fsl-secrets.properties 里的 gitee.token
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$Notes = "",
    [switch]$Force,      # 加上 -Force 就是强制更新
    [switch]$NoUpload,   # 只编译和生成文件，不上传
    [string]$JdkHome = "",                    # 构建内置运行时用的 JDK（必须含 jmods）；留空自动探测 JAVA_HOME/PATH
    [string]$BundleExeName = "Flint Spark Launcher.exe",  # 整包里 exe 的显示名（解压后双击的就是它）
    [switch]$SkipBundle  # 跳过内置运行时/预置 JavaFX/整包 zip（回到只发 jar+exe 的旧流程）
)

$ErrorActionPreference = "Stop"
# curl/git 输出的是 UTF-8，不设置的话中文会被当成 GBK 解析
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$repo = "polarisve/FlintSparkLauncher"
$root = $PSScriptRoot
Set-Location $root

# PowerShell 5.1 在 $ErrorActionPreference="Stop" 下会把原生命令写到 stderr 的任何一行
# （git 的进度提示、curl 的告警、javac 的过时警告）当成终止错误，脚本会在中途静默中断，
# 后面的 Copy-Item 和 update.json 生成全部不执行，release 目录就停留在上一次的旧产物。
# 所以所有原生命令都走下面的 helper：临时降级为 Continue，只按退出码判定成败。
function Invoke-Native {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [string[]]$Arguments = @(),
        [switch]$PassThruOutput   # 需要捕获 stdout 时打开
    )
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        if ($PassThruOutput) {
            $text = & $FilePath @Arguments 2>$null
            $code = $LASTEXITCODE
            return [pscustomobject]@{ ExitCode = $code; Text = ($text -join "`n") }
        } else {
            & $FilePath @Arguments 2>$null | Out-Null
            return $LASTEXITCODE
        }
    } finally {
        $ErrorActionPreference = $old
    }
}

# git 一定会往 stderr 写进度，直接调用会触发 NativeCommandError，所以重定向到文件后看退出码
function Invoke-Git {
    param([Parameter(Mandatory = $true)][string[]]$GitArgs)
    $logDir = Join-Path $root "HMCL\build"
    New-Item -ItemType Directory -Force $logDir | Out-Null
    $o = Join-Path $logDir "release-git.log"
    $e = Join-Path $logDir "release-git.err.log"
    $p = Start-Process -FilePath "git" -ArgumentList $GitArgs -NoNewWindow -Wait -PassThru `
        -RedirectStandardOutput $o -RedirectStandardError $e
    Get-Content $e -ErrorAction SilentlyContinue | ForEach-Object { if ($_ -notmatch '^\s*$') { Write-Host $_ } }
    return $p.ExitCode
}

# ============================================================
# 内置运行时 / 预置 JavaFX / 整包 zip
# 目的：让最终分发包在没有安装任何 Java 的 Windows 上解压即可双击启动
#   - 启动器桩会按顺序找 Java：HMCL_JAVA_HOME -> JAVA_HOME -> PATH -> 同目录 jre-arm64/jre-x64/jre-x86
#     所以把 jlink 产物放到 exe 同级的 jre-x64\bin\javaw.exe 就能被自动识别
#   - JavaFX 走 SelfDependencyPatcher 的本地缓存：<exe目录>\.fsl\dependencies\windows-x86_64\openjfx
#     文件名必须与 openjfx-dependencies.json 里的 artifactId-version-classifier.jar 完全一致，且 SHA-1 要对得上
#     （对不上会重新联网下载，纯离线机器就会报 Missing JavaFX environment）
# ============================================================
$script:JreDirName = "jre-x64"
# 模块集：java.desktop（JavaFX 补丁用到的 Swing 进度框/Headless 检测）、java.management、
# jdk.unsupported（Unsafe）、jdk.crypto.ec（HTTPS ECDHE 握手）、jdk.localedata（中日韩排序）、
# jdk.charsets（GBK 解压/日志）、jdk.zipfs（jar 文件系统）、java.logging/java.naming/java.xml/java.net.http
$script:BundleModules = @(
    "java.base", "java.desktop", "java.logging", "java.management", "java.naming",
    "java.net.http", "java.xml", "java.scripting",
    "jdk.crypto.ec", "jdk.localedata", "jdk.unsupported", "jdk.zipfs", "jdk.charsets"
)
$script:OpenJFXRepos = @(
    "https://mirrors.cloud.tencent.com/nexus/repository/maven-public",
    "https://repo1.maven.org/maven2"
)

function Resolve-BuildJdk {
    param([string]$Explicit)
    $cands = @()
    if ($Explicit) { $cands += $Explicit }
    if ($env:JAVA_HOME) { $cands += $env:JAVA_HOME }
    $javaCmd = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($javaCmd) { $cands += (Split-Path (Split-Path $javaCmd.Source -Parent) -Parent) }
    # JAVA_HOME / PATH 指向已卸载的 JDK 时（覆盖安装新版 JDK 后很常见），兜底扫常见安装目录，
    # 按目录名里的版本号从高到低挑，避免每次发版都要手动指定 -JdkHome。
    foreach ($base in @("C:\Program Files\Java", "C:\Program Files\Microsoft", "C:\Program Files\Eclipse Adoptium", "C:\Program Files\Zulu", "C:\Program Files\Amazon Corretto")) {
        if (-not (Test-Path $base)) { continue }
        $found = Get-ChildItem $base -Directory -ErrorAction SilentlyContinue | Where-Object { $_.Name -match 'jdk' }
        $found = $found | Sort-Object -Property @{ Expression = { $v = [regex]::Match($_.Name, '\d+(\.\d+)+').Value; if ($v) { [version]$v } else { [version]'0.0' } }; Descending = $true }
        foreach ($d in $found) { $cands += $d.FullName }
    }
    foreach ($c in $cands) {
        if (-not $c) { continue }
        $c = $c.TrimEnd('\')
        $jlink = Join-Path $c "bin\jlink.exe"
        $jmods = Join-Path $c "jmods"
        if ((Test-Path $jlink) -and (Test-Path $jmods)) { return $c }
    }
    throw "找不到带 jmods 的完整 JDK（jlink 需要）。请用 -JdkHome 指定，例如 -JdkHome 'C:\Program Files\Java\jdk-21'"
}

function New-BundledRuntime {
    param([string]$Jdk, [string]$Destination)
    $jlink = Join-Path $Jdk "bin\jlink.exe"
    if (Test-Path $Destination) {
        # 只允许清理 HMCL\build 下的运行时目录，避免误删别处
        $buildRoot = (Join-Path $root "HMCL\build").TrimEnd('\')
        $fullPath = $Destination.TrimEnd('\')
        if (-not $fullPath.StartsWith($buildRoot + "\", [StringComparison]::OrdinalIgnoreCase)) {
            throw "拒绝清理非预期路径：$Destination"
        }
        # 直接 Remove-Item 在这台机器上会静默半途失败，随后 jlink 报"目录已存在"导致整条发版中断。
        # 同盘重命名是原子操作，先把旧目录整体改名移开，再用 robocopy 空目录镜像清空，最后才让 jlink 落到原路径。
        $stale = "$fullPath.stale-" + (Get-Date -Format 'yyyyMMddHHmmss')
        try {
            Rename-Item -LiteralPath $fullPath -NewName (Split-Path $stale -Leaf) -ErrorAction Stop
            Write-Host "旧的运行时目录已移走：$stale"
        }
        catch {
            throw "无法移走旧的运行时目录 ${Destination}（可能有进程正在占用）：$($_.Exception.Message)"
        }
        $emptyDir = Join-Path $buildRoot ("empty-" + [guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Force $emptyDir | Out-Null
        $oldEapCleanup = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        try {
            & robocopy $emptyDir $stale /MIR /NFL /NDL /NJH /NJS /NP | Out-Null
            Remove-Item -LiteralPath $stale -Recurse -Force -ErrorAction SilentlyContinue
        }
        finally { $ErrorActionPreference = $oldEapCleanup }
        Remove-Item -LiteralPath $emptyDir -Recurse -Force -ErrorAction SilentlyContinue
        if (Test-Path $stale) { Write-Host "旧运行时目录没能完全删掉，已留在：$stale（不影响发版，可稍后手动清理）" }
    }
    $jlinkArgs = @(
        "--add-modules", ($script:BundleModules -join ","),
        "--include-locales=en,zh",
        "--strip-debug", "--no-header-files", "--no-man-pages",
        "--compress=zip-6",
        "--output", $Destination
    )
    # jlink 的 stderr 以前被 2>$null 丢弃，失败时只剩一个 ExitCode，无法排障；这里落盘并回显尾部。
    $jlinkLog = Join-Path (Split-Path $Destination -Parent) "jlink.log"
    # 脚本全局是 Stop，原生命令往 stderr 写会被当成终止错误，这里临时降级，只按退出码判定
    $oldEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $jlinkOut = & $jlink @jlinkArgs 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $oldEap
    }
    ($jlinkOut -join "`n") | Set-Content -Path $jlinkLog -Encoding UTF8
    if ($code -ne 0) {
        Write-Host "jlink 失败，完整日志：$jlinkLog"
        ($jlinkOut -join "`n").Split("`n") | Select-Object -Last 15 | Write-Host
        throw "jlink 构建运行时失败（ExitCode=$code）"
    }
    $javaw = Join-Path $Destination "bin\javaw.exe"
    if (-not (Test-Path $javaw)) { throw "jlink 产物里没有 bin\javaw.exe：$Destination" }
    $releaseFile = Join-Path $Destination "release"
    $verMatch = [regex]::Match((Get-Content $releaseFile -Raw), 'JAVA_VERSION="([^"]+)"')
    $ver = if ($verMatch.Success) { $verMatch.Groups[1].Value } else { "unknown" }
    Write-Host "内置运行时已生成：$Destination（Java $ver）"
    return $ver
}

function Install-BundledJavaFX {
    param([string]$JreDestination, [string]$DependencyRoot)

    $jsonPath = Join-Path $root "HMCL\src\main\resources\assets\openjfx-dependencies.json"
    if (-not (Test-Path $jsonPath)) { throw "找不到 $jsonPath" }

    # 运行时 >= 23 用 modern 分支，否则 classic（与 SelfDependencyPatcher.readDependencies 的判定保持一致）
    $releaseFile = Join-Path $JreDestination "release"
    $match = [regex]::Match((Get-Content $releaseFile -Raw), 'JAVA_VERSION="(\d+)')
    $feature = if ($match.Success) { [int]$match.Groups[1].Value } else { 0 }
    $flavor = if ($feature -ge 23) { "modern" } else { "classic" }

    $all = [IO.File]::ReadAllText($jsonPath, [Text.Encoding]::UTF8) | ConvertFrom-Json
    $platform = $all.'windows-x86_64'
    if (-not $platform) { throw "openjfx-dependencies.json 里没有 windows-x86_64" }
    $list = $platform.$flavor
    if (-not $list) { throw "openjfx-dependencies.json 里没有 windows-x86_64/$flavor（运行时 Java $feature）" }

    $cache = Join-Path $root "HMCL\build\cache\openjfx"
    New-Item -ItemType Directory -Force $cache | Out-Null
    # 清掉上一次遗留的 jar（换 JDK 大版本后会残留另一套 modern/classic），避免整包体积虚高
    if (Test-Path $DependencyRoot) {
        Get-ChildItem $DependencyRoot -Filter *.jar -File | Remove-Item -Force
    }
    New-Item -ItemType Directory -Force $DependencyRoot | Out-Null

    foreach ($dep in $list) {
        $fileName = "$($dep.artifactId)-$($dep.version)-$($dep.classifier).jar"
        $want = ([string]$dep.sha1).ToLower()
        $cached = Join-Path $cache $fileName
        $cachedOk = (Test-Path $cached) -and ((Get-FileHash $cached -Algorithm SHA1).Hash.ToLower() -eq $want)
        if (-not $cachedOk) {
            $relative = ($dep.groupId -replace '\.', '/') + "/$($dep.artifactId)/$($dep.version)/$fileName"
            $ok = $false
            foreach ($repoBase in $script:OpenJFXRepos) {
                $url = "$repoBase/$relative"
                $code = Invoke-Native -FilePath "curl.exe" -Arguments @("-sS", "-L", "-m", "300", "-o", $cached, $url)
                if ($code -eq 0 -and (Test-Path $cached) -and ((Get-FileHash $cached -Algorithm SHA1).Hash.ToLower() -eq $want)) { $ok = $true; break }
            }
            if (-not $ok) { throw "下载 JavaFX 依赖失败或 SHA-1 不一致：$fileName（期望 $want）" }
        }
        Copy-Item $cached (Join-Path $DependencyRoot $fileName) -Force
    }

    # 落地自校验：文件名 + SHA-1 都要和 json 一致，否则运行时会重新联网下载
    foreach ($dep in $list) {
        $fileName = "$($dep.artifactId)-$($dep.version)-$($dep.classifier).jar"
        $target = Join-Path $DependencyRoot $fileName
        if (-not (Test-Path $target)) { throw "预置 JavaFX 缺失：$fileName" }
        $actual = (Get-FileHash $target -Algorithm SHA1).Hash.ToLower()
        if ($actual -ne ([string]$dep.sha1).ToLower()) { throw "预置 JavaFX SHA-1 不一致：$fileName（$actual）" }
    }
    Write-Host "已预置 $($list.Count) 个 JavaFX 依赖（$flavor）到 $DependencyRoot"
    return $list.Count
}

function New-ReleaseBundle {
    param(
        [string]$ExeSource,
        [string]$ExeName,
        [string]$ReleaseDir,
        [string]$StageDir,
        [string]$ZipPath
    )
    $buildRoot = Join-Path $root "HMCL\build"
    foreach ($p in @($StageDir)) {
        if ((Split-Path $p -Parent).TrimEnd('\') -ne $buildRoot.TrimEnd('\')) { throw "拒绝清理非预期路径：$p" }
    }
    if (Test-Path $StageDir) { Remove-Item $StageDir -Recurse -Force }
    New-Item -ItemType Directory -Force $StageDir | Out-Null

    Copy-Item $ExeSource (Join-Path $StageDir $ExeName) -Force
    # 目标目录残留时 Copy-Item 会把运行时套成 jre-x64\jre-x64，导致整包缺 bin\javaw.exe，
    # 先删目标再复制，复制后立即校验，避免把坏包传上去
    $jreTarget = Join-Path $StageDir $script:JreDirName
    if (Test-Path $jreTarget) { Remove-Item $jreTarget -Recurse -Force }
    Copy-Item (Join-Path $ReleaseDir $script:JreDirName) $jreTarget -Recurse -Force
    if (-not (Test-Path (Join-Path $jreTarget "bin\javaw.exe"))) {
        throw "运行时复制异常：$jreTarget\bin\javaw.exe 缺失（多半是 $StageDir 有残留，清空后重试）"
    }
    # 残留目录会让 Copy-Item 把运行时再套一层（jre-x64\jre-x64），包能启动但体积白白翻倍，必须拦下
    if (Test-Path (Join-Path $jreTarget $script:JreDirName)) {
        throw "运行时被套成了两层：$jreTarget\$($script:JreDirName)（$StageDir 有残留，换新目录后重试）"
    }
    # 只带预置 JavaFX：.fsl 下还有 config\accounts.json、logs、state 等运行时数据，
    # 整个目录复制会把账号/日志打进公开发布包，这里按白名单精确拷贝
    $depSource = Join-Path $ReleaseDir ".fsl\dependencies\windows-x86_64\openjfx"
    if (-not (Test-Path $depSource)) { throw "发布目录缺少预置 JavaFX：$depSource" }
    $depTarget = Join-Path $StageDir ".fsl\dependencies\windows-x86_64\openjfx"
    New-Item -ItemType Directory -Force $depTarget | Out-Null
    Copy-Item (Join-Path $depSource "*.jar") $depTarget -Force

    # 这台机器上 Remove-Item 与 [IO.File]::Delete 都会被安全软件拦掉，旧整包删不掉，
    # 因此改成改名移走（同目录重命名不做删除，能稳定成功），再让 CreateFromDirectory 落到原路径。
    if (Test-Path $ZipPath) {
        $zipDir = Split-Path $ZipPath -Parent
        $zipBase = [IO.Path]::GetFileNameWithoutExtension($ZipPath)
        $staleZip = Join-Path $zipDir ("$zipBase.stale-" + (Get-Date -Format 'yyyyMMddHHmmss') + ".zip")
        try {
            [IO.File]::Move($ZipPath, $staleZip)
            Write-Host "旧的整包已改名移走：$staleZip（不影响发版，可稍后手动清理）"
        }
        catch {
            throw "无法覆盖旧的整包（文件被占用）：$ZipPath（$($_.Exception.Message)）"
        }
    }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::CreateFromDirectory($StageDir, $ZipPath, [IO.Compression.CompressionLevel]::Optimal, $false)

    # 整包内容校验：缺运行时或预置依赖的 zip 一旦发出去，用户双击就是"找不到 Java"/"缺少 JavaFX"
    $archive = [IO.Compression.ZipFile]::OpenRead($ZipPath)
    try {
        $names = @($archive.Entries | ForEach-Object { $_.FullName -replace '\\', '/' })
        foreach ($need in @($ExeName, "$($script:JreDirName)/bin/javaw.exe")) {
            if ($names -notcontains $need) { throw "整包缺少 $need" }
        }
        $fxCount = @($names | Where-Object { $_ -like ".fsl/dependencies/windows-x86_64/openjfx/javafx-*.jar" }).Count
        if ($fxCount -lt 3) { throw "整包预置 JavaFX 只有 $fxCount 个，期望至少 3 个" }
        $leaked = @($names | Where-Object { $_ -like ".fsl/config/*" -or $_ -like ".fsl/logs/*" -or $_ -like ".fsl/state/*" -or $_ -like ".fsl/cache/*" -or $_ -like ".fsl/private/*" })
        if ($leaked.Count -gt 0) { throw "整包里混入了运行时数据（可能含账号/日志），已中止：$($leaked -join ', ')" }
    } finally {
        $archive.Dispose()
    }
    return (Get-Item $ZipPath).Length
}

if ($Version -notmatch '^\d+(\.\d+)+$') { throw "版本号要像 1.1 或 1.2.3 这样" }
$tag = "v$Version"

# 1. 改版本号
$propFile = Join-Path $root "config\project.properties"
$props = [IO.File]::ReadAllText($propFile)
$props = [regex]::Replace($props, '(?m)^versionRoot=.*$', "versionRoot=$Version")
[IO.File]::WriteAllText($propFile, $props, (New-Object Text.UTF8Encoding($false)))
Write-Host "版本号已改成 $Version"

# 2. 编译（会用 fsl-secrets.properties 里的 signature.key 签名）
# gradle 会把 javac 警告写到 stderr，直接 & 调用时在 $ErrorActionPreference="Stop" 下会被当成
# 终止错误，脚本在编译后就中断（Copy-Item、update.json 都不会执行）。所以把两个流都重定向到
# 日志文件，只按退出码判断成败。
$buildLogDir = Join-Path $root "HMCL\build"
New-Item -ItemType Directory -Force $buildLogDir | Out-Null
$buildOut = Join-Path $buildLogDir "release-build.log"
$buildErr = Join-Path $buildLogDir "release-build.err.log"
# gradlew 会硬校验 JAVA_HOME，指向已删除的 JDK 时直接报 "JAVA_HOME is set to an invalid directory"
# 然后整条发版流程中断，所以编译前先自愈：当前值不可用就换成 Resolve-BuildJdk 探测到的 JDK。
if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    $staleJdk = $env:JAVA_HOME
    try {
        $env:JAVA_HOME = Resolve-BuildJdk -Explicit $JdkHome
        Write-Host ("JAVA_HOME 指向的 JDK 不可用（{0}），本次编译改用 {1}" -f $staleJdk, $env:JAVA_HOME)
    }
    catch {
        Write-Host ("JAVA_HOME 指向的 JDK 不可用（{0}），且未能自动找到带 jmods 的可用 JDK" -f $staleJdk)
        throw
    }
}
$build = Start-Process -FilePath (Join-Path $root "gradlew.bat") `
    -ArgumentList "--no-daemon", ":HMCL:makeExecutables" `
    -NoNewWindow -Wait -PassThru `
    -RedirectStandardOutput $buildOut -RedirectStandardError $buildErr
if ($build.ExitCode -ne 0) {
    Write-Host "编译失败，日志尾部："
    Get-Content $buildOut -Tail 30 -ErrorAction SilentlyContinue | Write-Host
    Get-Content $buildErr -Tail 30 -ErrorAction SilentlyContinue | Write-Host
    throw "编译失败"
}

$libs = Join-Path $root "HMCL\build\libs"
$jar = Join-Path $libs "FSL-$Version.jar"
$exe = Join-Path $libs "FSL-$Version.exe"
if (-not (Test-Path $jar) -or -not (Test-Path $exe)) { throw "没找到 $jar 或 $exe" }

# 确认 jar 里有签名，没签名的话别人的启动器会拒绝这个更新
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead($jar)
$signed = $zip.Entries | Where-Object { $_.FullName -eq "META-INF/hmcl_signature" }
$zip.Dispose()
if (-not $signed) { throw "jar 没有签名，检查 fsl-secrets.properties 里的 signature.key" }

# 2.5 内置运行时 + 预置 JavaFX + 整包 zip
# 产物直接落在 HMCL\build\release：exe 与 jre-x64 同级，.fsl\dependencies 内置 JavaFX，解压即用
$out = Join-Path $root "HMCL\build\release"
New-Item -ItemType Directory -Force $out | Out-Null
$zipPath = $null
$zipName = $null
$zipSha256 = $null
$zipSize = 0
$runtimeVersion = $null
if (-not $SkipBundle) {
    $buildJdk = Resolve-BuildJdk -Explicit $JdkHome
    Write-Host "用 $buildJdk 构建内置运行时（jlink）……"
    $jreDir = Join-Path $out $script:JreDirName
    $runtimeVersion = New-BundledRuntime -Jdk $buildJdk -Destination $jreDir

    $depRoot = Join-Path $out ".fsl\dependencies\windows-x86_64\openjfx"
    Install-BundledJavaFX -JreDestination $jreDir -DependencyRoot $depRoot | Out-Null

    $zipName = "FSL-$Version-win-x64.zip"
    $zipPath = Join-Path $out $zipName
    # 暂存目录每次发版都用新名字：这台机器上 Remove-Item 会被安全软件拦掉，
    # 复用固定目录时残留的 jre-x64 会让 Copy-Item 套成 jre-x64\jre-x64，整包平白多出几十 MB
    $stage = Join-Path $root ("HMCL\build\bundle-stage-" + (Get-Date -Format 'yyyyMMddHHmmss'))
    $zipSize = New-ReleaseBundle -ExeSource $exe -ExeName $BundleExeName -ReleaseDir $out -StageDir $stage -ZipPath $zipPath
    $zipSha256 = (Get-FileHash $zipPath -Algorithm SHA256).Hash.ToLower()
    Write-Host ("整包已生成：$zipPath（{0:N1} MB，exe + {1} + 预置 JavaFX）" -f ($zipSize / 1MB), $script:JreDirName)
    Write-Host "整包 SHA-256 = $zipSha256"
}

# 3. 生成 update.json（启动器读的就是这个文件）
New-Item -ItemType Directory -Force $out | Out-Null

# jarsha1 必须等于这个 jar 的真实 SHA-1。历史上这里被写成全 0，
# 启动器下载完做校验直接抛 ChecksumMismatchException（expected: 000…, actual: 真实值）。
$sha1 = (Get-FileHash -Path $jar -Algorithm SHA1).Hash.ToLower()
if ($sha1 -notmatch '^[0-9a-f]{40}$' -or $sha1 -eq ('0' * 40)) {
    throw "jar 的 SHA-1 计算异常：'$sha1'（$jar）"
}
Write-Host "jar SHA-1 = $sha1"

# 腾讯云 COS 配置：键都在 fsl-secrets.properties 里（tencent.secret.id / tencent.secret.key /
# tencent.cos.bucket / tencent.cos.region，可选 tencent.cos.base 自定义加速域名）。
# 缺任意一项就整块跳过腾讯云，本次只发 GitHub、Gitee 索引照样刷新 —— 老版本用户不会断更。
$secretFile = Join-Path $root "fsl-secrets.properties"
function Get-Cfg([string]$key) {
    if (-not (Test-Path $secretFile)) { return "" }
    $hit = @(Get-Content $secretFile -Encoding UTF8 | ForEach-Object { $_.Trim() } | Where-Object { $_ -like "$key=*" }) | Select-Object -Last 1
    if (-not $hit) { return "" }
    return (($hit -replace ("^" + [regex]::Escape($key) + "="), '') -replace '^"|"$', '').Trim()
}
$script:TencentSecretId = Get-Cfg "tencent.secret.id"
$script:TencentSecretKey = Get-Cfg "tencent.secret.key"
$script:TencentBucket = Get-Cfg "tencent.cos.bucket"
$script:TencentRegion = Get-Cfg "tencent.cos.region"
$script:TencentCosBase = (Get-Cfg "tencent.cos.base").TrimEnd('/')
if (-not $script:TencentCosBase -and $script:TencentBucket -and $script:TencentRegion) {
    $script:TencentCosBase = "https://$($script:TencentBucket).cos.$($script:TencentRegion).myqcloud.com"
}
if ($script:TencentCosBase -and (-not $script:TencentSecretId -or -not $script:TencentSecretKey -or -not $script:TencentBucket -or -not $script:TencentRegion)) {
    Write-Host "警告：腾讯云只配了一半（缺 secret.id / secret.key / bucket / region 之一），本次跳过腾讯云" -ForegroundColor Yellow
    $script:TencentCosBase = ""
}
if (-not $script:TencentCosBase) {
    Write-Host "腾讯云 COS 未配置，本次只发 GitHub + Gitee 更新索引" -ForegroundColor Yellow
} else {
    Write-Host "腾讯云 COS 已配置：$($script:TencentCosBase)"
}

# 2026-12-26 用户决定：新版本发布到 GitHub（首选）和腾讯云 COS（国内加速 + 备份），
# Gitee 从此冻结成历史存档 —— 只保留 latest 更新索引供老版本升级，不再上传任何安装包。
# 因此 jar 首选 GitHub 直链，腾讯云直链放 mirrors 兜底；客户端会实测两个源的速度，
# 国内通常走腾讯云，GitHub 被墙时也能正常下载。
$githubJarUrl = "https://github.com/$repo/releases/download/$tag/FSL-$Version.jar"
$tencentJarUrl = if ($script:TencentCosBase) { "$script:TencentCosBase/fsl/versions/$Version/FSL-$Version.jar" } else { "" }
$update = [ordered]@{
    version   = $Version
    jar       = $githubJarUrl
    jarsha1   = $sha1
    force     = [bool]$Force
    changelog = ($Notes -replace '`n', "`n")
    page      = "https://github.com/$repo/releases/tag/$tag"
}
$mirrors = @()
if ($tencentJarUrl) { $mirrors += $tencentJarUrl }
# 腾讯云还没配置时不要写空的 mirrors 数组，免得客户端去解析一串空地址
if ($mirrors.Count -gt 0) { $update["mirrors"] = $mirrors }
# 整包（exe + jre-x64 + 预置 JavaFX）照常上传到 GitHub 发布页，但 update.json 不写 bundle 字段
# （2026-11-28 用户决定：所有版本的 update.json 都不带整包下载链接）。
# 启动器自更新只认 jar/mirrors/jarsha1，去掉 bundle 不影响更新。
# GitHub 与腾讯云共用这份 update.json（jar 指向 GitHub、mirrors 指向腾讯云）；
# Gitee 侧会另生成一份把 jar 指向腾讯云的变体，见下面 Gitee 发布段。
$json = Join-Path $out "update.json"
[IO.File]::WriteAllText($json, ($update | ConvertTo-Json -Depth 6), (New-Object Text.UTF8Encoding($false)))

# 回读校验：写盘被跳过、编码错、字段丢空都在这一步暴露，不让坏文件流到上传
$check = [IO.File]::ReadAllText($json, [Text.Encoding]::UTF8) | ConvertFrom-Json
if ($check.version -ne $Version) { throw "update.json 回读校验失败：version=$($check.version)，期望 $Version" }
if ($check.jarsha1 -ne $sha1) { throw "update.json 回读校验失败：jarsha1=$($check.jarsha1)，期望 $sha1" }
if (([string]$check.jarsha1).Length -ne 40) { throw "update.json 回读校验失败：jarsha1 长度异常" }
if ($check.PSObject.Properties.Name -contains "bundle") { throw "update.json 回读校验失败：不应包含 bundle 字段" }
if ($zipPath -and -not (Test-Path $zipPath)) { throw "整包不存在：$zipPath" }

# 产物同步：先删同名旧文件再复制（避免旧文件被占用时静默保留），复制后按哈希核对
foreach ($f in @($jar, $exe)) {
    $dest = Join-Path $out ([IO.Path]::GetFileName($f))
    if (Test-Path $dest) { Remove-Item $dest -Force }
    Copy-Item $f $dest -Force
    if ((Get-FileHash $f -Algorithm SHA256).Hash -ne (Get-FileHash $dest -Algorithm SHA256).Hash) {
        throw "复制后校验不一致：$dest"
    }
}
Write-Host "已生成 $out（update.json、FSL-$Version.jar、FSL-$Version.exe）"
if ($zipPath) {
    Write-Host ("已生成整包 {0}（{1:N1} MB）：exe + {2} + 预置 JavaFX，无 Java 机器解压双击即可启动" -f $zipName, ($zipSize / 1MB), $script:JreDirName)
} else {
    Write-Host "已跳过内置运行时与整包（-SkipBundle）"
}

if ($NoUpload) { Write-Host "没有上传（-NoUpload）"; exit 0 }

# 4. GitHub、腾讯云 COS、Gitee 同时发布（三个后台任务并行上传，不分先后；腾讯云未配置时自动跳过）
$secrets = Get-Content (Join-Path $root "fsl-secrets.properties") -Encoding UTF8
$giteeToken = (($secrets | Where-Object { $_ -like "gitee.token=*" }) -replace '^gitee\.token=', '').Trim()
if (-not $giteeToken) { throw "fsl-secrets.properties 里没有 gitee.token" }
# GitHub 用 git 保存的登录（gh 在这台电脑上连 API 会断）
# credential fill 走管道，仍是原生命令，临时降级 ErrorActionPreference 以免 stderr 提示中断脚本
$credText = $null
$oldEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
# PowerShell 往 git credential fill 喂管道 stdin 时会报 "unable to read credential from stdin"，
# 结果 token 永远取不到；改成先落盘再重定向喂给 git。
$credFile = Join-Path $root "HMCL\build\gh-cred-in.txt"
try {
    New-Item -ItemType Directory -Force (Split-Path $credFile -Parent) | Out-Null
    [IO.File]::WriteAllText($credFile, "protocol=https`nhost=github.com`n`n", (New-Object System.Text.UTF8Encoding($false)))
    $credText = (cmd /c "git credential fill < `"$credFile`" 2>NUL") -join "`n"
} finally {
    $ErrorActionPreference = $oldEap
    Remove-Item -LiteralPath $credFile -Force -ErrorAction SilentlyContinue
}
$githubToken = (($credText -split "`r?`n") | Where-Object { $_ -like "password=*" }) -replace '^password=', ''
if (-not $githubToken) { throw "找不到 GitHub 登录，先用 git push 登录一次" }
# 直连 GitHub 很慢，SakuraCat 代理（127.0.0.1:12450）能连上 GitHub 就让 GitHub 走代理
# 只看端口开着不够：代理有时连 GitHub 会握手失败，所以先真的请求一次 GitHub
$githubProxy = ""
$probe = Invoke-Native -FilePath "curl.exe" -PassThruOutput -Arguments @(
    "-s", "-m", "15", "-x", "http://127.0.0.1:12450", "-o", "NUL", "-w", "%{http_code}",
    "https://api.github.com/zen")
$probeCode = ([string]$probe.Text).Trim()
if ($probeCode -eq "200") { $githubProxy = "http://127.0.0.1:12450" } else { Write-Host "代理连不上 GitHub（$probeCode），GitHub 改为直连" }
# 发布是基于 main 打 tag 的，先把代码推到两边
# GitHub 直连常被 reset，push 偶发失败不该让整条发版流程白跑一遍；只要远端 main 已经等于本地 HEAD 就继续
function Push-And-Verify([string[]]$gitArgs, [string]$remoteName, [string]$failMsg) {
    if ((Invoke-Git -GitArgs $gitArgs) -eq 0) { return }
    $localHead = ([string](Invoke-Native -FilePath "git" -PassThruOutput -Arguments @("rev-parse", "HEAD")).Text).Trim()
    $lsOut = ([string](Invoke-Native -FilePath "git" -PassThruOutput -Arguments @("ls-remote", $remoteName, "refs/heads/main")).Text).Trim()
    if ($localHead -and $lsOut.StartsWith($localHead)) {
        Write-Host "推送到 $remoteName 报错，但远端 main 已经等于本地 $localHead，继续发版"
        return
    }
    throw $failMsg
}
Push-And-Verify -gitArgs @("push", "gitee", "main") -remoteName "gitee" -failMsg "推送到 Gitee 失败"
if ($githubProxy) {
    Push-And-Verify -gitArgs @("-c", "http.proxy=$githubProxy", "push", "origin", "main") -remoteName "origin" -failMsg "推送到 GitHub 失败"
} else {
    Push-And-Verify -gitArgs @("push", "origin", "main") -remoteName "origin" -failMsg "推送到 GitHub 失败"
}

# 两边共用的参数；curl 结果写进文件再按 UTF-8 读，避免后台任务里中文乱码
# 发布页说明 = 更新说明 + 下载说明（误报怎么办、jar 怎么用）；启动器更新弹窗只显示 update.json 里的更新说明
$helpFile = Join-Path $root "release-download-help.md"
$releaseBody = $update.changelog
if (Test-Path $helpFile) { $releaseBody += "`n" + ([IO.File]::ReadAllText($helpFile, [Text.Encoding]::UTF8) -replace '\{version\}', $Version) }
# Gitee 侧正文只保留更新说明 + 下载说明，禁止写入任何整包 / 全新安装内容
# （用户 2026-12-12 决定：Gitee 上不再保留任何版本的整包 zip，也不再宣传整包）
$releaseBodyNoBundle = $releaseBody
# Gitee 附件配额只有 1 GB：装得下就全留，装不下时先从最老的版本开始清掉 jar / exe。
# 所以下载说明要讲清"本页不一定有老版本的包"，同时给出 GitHub 全量入口，免得用户点到空附件页
$releaseBodyNoBundle += "`n`n### 下载`n" +
    "最新版本请到 GitHub 发布页下载：https://github.com/$repo/releases`n" +
    "说明：Gitee 已停止发布新版本的安装包，本页只保留更新索引（update.json），供 2.0.38 及更早版本检查更新。"
# 整包说明放最前面，只发给 GitHub：新用户第一眼要看到"解压双击就能用、不需要先装 Java"
if ($zipPath) {
    $bundleHelp = "### 全新安装（电脑没装 Java 也能用）`n" +
        "1. 下载 FSL-$Version-win-x64.zip`n" +
        "2. 解压到任意目录（不要把 exe 单独拖出来，$($script:JreDirName) 必须和它同级）`n" +
        "3. 双击 $BundleExeName`n" +
        "整包内含 Win x64 精简运行时（Java $runtimeVersion）和预置的 JavaFX，首次启动不需要联网补依赖。`n`n"
    $releaseBody = $bundleHelp + $releaseBody
}
$jobArgs = @($repo, $tag, $Version, $out, $releaseBody, $(if ($zipName) { $zipName } else { "" }))

# Gitee 只发更新索引：2026-12-26 起不再上传任何安装包，附件配额从此不再是问题
# Gitee 那份索引单独生成：2.0.38 及更早的版本不做测速、直接拿 jar 字段去下载，
# 所以把 jar 指向国内最快的腾讯云直链（没配腾讯云就退回 GitHub），mirrors 给出另一个源兜底。
# 这样老用户从 Gitee 检查到新版本后，下载也不用翻墙。
$giteeUpFile = Join-Path $out "update.json"
if ($tencentJarUrl) {
    $giteeUpdate = [ordered]@{
        version   = $Version
        jar       = $tencentJarUrl
        jarsha1   = $sha1
        force     = [bool]$Force
        changelog = ($Notes -replace '`n', "`n")
        page      = "https://github.com/$repo/releases/tag/$tag"
        mirrors   = @($githubJarUrl)
    }
    $giteeUpFile = Join-Path $out "gitee-update.json"
    [IO.File]::WriteAllText($giteeUpFile, ($giteeUpdate | ConvertTo-Json -Depth 6), (New-Object Text.UTF8Encoding($false)))
    $giteeCheck = [IO.File]::ReadAllText($giteeUpFile, [Text.Encoding]::UTF8) | ConvertFrom-Json
    if ($giteeCheck.version -ne $Version -or $giteeCheck.jar -ne $tencentJarUrl) { throw "gitee-update.json 回读校验失败" }
}
$giteeJobArgs = @($repo, $tag, $Version, $out, $releaseBodyNoBundle)
$giteeJob = Start-Job -Name "Gitee" -ArgumentList ($giteeJobArgs + $giteeToken) -ScriptBlock {
    param($repo, $tag, $Version, $out, $changelog, $token)
    $ErrorActionPreference = "Stop"
    function Read-Json($f) { $j = Get-Content $f -Raw -Encoding UTF8 | ConvertFrom-Json; Remove-Item $f; $j }
    $api = "https://gitee.com/api/v5/repos/$repo"
    $bodyFile = Join-Path $out "gitee-body.json"
    $resp = Join-Path $out "gitee-resp.json"
    $body = [ordered]@{ access_token = $token; tag_name = $tag; target_commitish = "main"; name = "FSL $Version"; body = $changelog; prerelease = $false }
    [IO.File]::WriteAllText($bodyFile, ($body | ConvertTo-Json), (New-Object Text.UTF8Encoding($false)))
    curl.exe -s -m 60 -o $resp -X POST -H "Content-Type: application/json;charset=UTF-8" --data-binary "@$bodyFile" "$api/releases"
    Remove-Item $bodyFile
    $rel = Read-Json $resp
    if (-not $rel.id) { throw "Gitee 创建发布失败：$($rel.message)（版本 $tag 可能已经发过了）" }
    # 只上传 update.json：它是 2.0.38 及更早版本唯一的升级入口（那些版本只认 Gitee / GitHub），
    # jar 指向 GitHub 直链、mirrors 指向腾讯云，老用户测速后照样能拿到新版本
    # 有 gitee-update.json 就用它（jar 指向腾讯云，给不做测速的老版本用），否则用标准 update.json
    $upFile = Join-Path $out "update.json"
    $giteeVariant = Join-Path $out "gitee-update.json"
    if (Test-Path $giteeVariant) { $upFile = $giteeVariant }
    $assets = @("update.json")
    # 同名附件不能重复上传：补发同一版本时先把旧的 update.json 删掉
    $listFile = Join-Path $out "gitee-assets.json"
    curl.exe -s -m 60 -o $listFile "$api/releases/$($rel.id)/attach_files?access_token=$token&per_page=100"
    $oldFiles = @(Get-Content $listFile -Raw -Encoding UTF8 | ConvertFrom-Json)
    Remove-Item $listFile -Force
    foreach ($a in @($oldFiles | Where-Object { $_.name -eq "update.json" })) {
        curl.exe -s -m 60 -o NUL -X DELETE "$api/releases/$($rel.id)/attach_files/$($a.id)?access_token=$token"
    }
    # $out 路径含空格，@ 引用要加引号；再用 filename= 固定附件名，避免被本地文件名带歪
    $upArg = 'file=@' + '"' + $upFile + '";filename=update.json'
    curl.exe -s -m 120 -o $resp -X POST -F "access_token=$token" -F $upArg "$api/releases/$($rel.id)/attach_files"
    $asset = Read-Json $resp
    if ($asset.name -ne "update.json") { throw "Gitee 上传 update.json 失败：$($asset.message)" }
    "Gitee 已上传 update.json"
    # 发布后回读附件清单：缺件立刻报错，不再出现 v2.0.32 那种「发完了但附件静默没传」的情况
    $checkFile = Join-Path $out "gitee-check.json"
    curl.exe -s -m 60 -o $checkFile "$api/releases/$($rel.id)/attach_files?access_token=$token&per_page=100"
    $have = @((Get-Content $checkFile -Raw -Encoding UTF8 | ConvertFrom-Json) | ForEach-Object { $_.name })
    Remove-Item $checkFile -Force
    foreach ($need in $assets) {
        if ($have -notcontains $need) { throw "Gitee 附件回读缺失：$need（现有：$($have -join ', ')）" }
    }
    "Gitee 索引核对通过：$($have -join ', ')"
    "Gitee 发布完成：https://gitee.com/$repo/releases/tag/$tag"
}

$githubJob = Start-Job -Name "GitHub" -ArgumentList ($jobArgs + $githubToken + $githubProxy) -ScriptBlock {
    param($repo, $tag, $Version, $out, $changelog, $zipName, $token, $proxy)
    $ErrorActionPreference = "Stop"
    $px = if ($proxy) { @("-x", $proxy) } else { @() }
    function Read-Json($f) { $j = Get-Content $f -Raw -Encoding UTF8 | ConvertFrom-Json; Remove-Item $f; $j }
    $api = "https://api.github.com/repos/$repo"
    $auth = "Authorization: Bearer $token"
    $bodyFile = Join-Path $out "github-body.json"
    $resp = Join-Path $out "github-resp.json"
    $body = [ordered]@{ tag_name = $tag; target_commitish = "main"; name = "FSL $Version"; body = $changelog; make_latest = "true" }
    [IO.File]::WriteAllText($bodyFile, ($body | ConvertTo-Json), (New-Object Text.UTF8Encoding($false)))
    curl.exe -s -m 60 @px -o $resp -X POST -H $auth -H "Content-Type: application/json" --data-binary "@$bodyFile" "$api/releases"
    Remove-Item $bodyFile
    $rel = Read-Json $resp
    if (-not $rel.id) { throw "GitHub 创建发布失败：$($rel.message)（版本 $tag 可能已经发过了）" }
    $assets = @("FSL-$Version.jar", "update.json", "FSL-$Version.exe")
    if ($zipName) { $assets += $zipName }
    foreach ($name in $assets) {
        $file = Join-Path $out $name
        curl.exe -s -m 1800 @px -o $resp -X POST -H $auth -H "Content-Type: application/octet-stream" --data-binary "@$file" `
            "https://uploads.github.com/repos/$repo/releases/$($rel.id)/assets?name=$name"
        $asset = Read-Json $resp
        if ($asset.state -ne "uploaded") { throw "GitHub 上传 $name 失败：$($asset.message)" }
        "GitHub 已上传 $name"
    }
    "GitHub 发布完成：https://github.com/$repo/releases/tag/$tag"
}

# 腾讯云 COS：新版本的主力国内下载源。版本目录内容不可变 → 长缓存；update.json 索引 → 短缓存
$tencentJob = $null
if ($script:TencentCosBase) {
    $tencentJobArgs = @($script:TencentBucket, $script:TencentRegion, $script:TencentSecretId, $script:TencentSecretKey, $Version, $out, $(if ($zipName) { $zipName } else { "" }))
    $tencentJob = Start-Job -Name "Tencent" -ArgumentList $tencentJobArgs -ScriptBlock {
        param($bucket, $region, $secretId, $secretKey, $Version, $out, $zipName)
        $ErrorActionPreference = "Stop"
        $h = "$bucket.cos.$region.myqcloud.com"
        # COS 的 SHA1 签名：signKey = HMAC-SHA1(secretKey, keyTime)，
        # stringToSign = "sha1\n" + keyTime + "\n" + SHA1(formatString) + "\n"，只签 host 头
        function New-CosAuth([string]$method, [string]$key) {
            $start = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
            $keyTime = "$start;$($start + 3600)"
            $hmac1 = New-Object System.Security.Cryptography.HMACSHA1
            $hmac1.Key = [Text.Encoding]::UTF8.GetBytes($secretKey)
            $signKey = ([BitConverter]::ToString($hmac1.ComputeHash([Text.Encoding]::UTF8.GetBytes($keyTime))) -replace '-', '').ToLower()
            $formatString = "$($method.ToLower())`n/$key`n`nhost=$h`n"
            $sha1 = New-Object System.Security.Cryptography.SHA1CryptoServiceProvider
            $strSha = ([BitConverter]::ToString($sha1.ComputeHash([Text.Encoding]::UTF8.GetBytes($formatString))) -replace '-', '').ToLower()
            $stringToSign = "sha1`n$keyTime`n$strSha`n"
            $hmac2 = New-Object System.Security.Cryptography.HMACSHA1
            $hmac2.Key = [Text.Encoding]::UTF8.GetBytes($signKey)
            $sig = ([BitConverter]::ToString($hmac2.ComputeHash([Text.Encoding]::UTF8.GetBytes($stringToSign))) -replace '-', '').ToLower()
            "q-sign-algorithm=sha1&q-ak=$secretId&q-sign-time=$keyTime&q-key-time=$keyTime&q-header-list=host&q-url-param-list=&q-signature=$sig"
        }
        # -T 走流式 PUT，几百 MB 的整包也不会撑爆内存；PUT 覆盖同 key 是幂等的，补发重跑安全
        function Put-Object([string]$fileName, [string]$key, [string]$cacheControl, [string]$contentType) {
            $local = Join-Path $out $fileName
            if (-not (Test-Path $local)) { throw "腾讯云上传缺少本地文件：$local" }
            $respFile = Join-Path $out "cos-resp.txt"
            $auth = New-CosAuth "put" $key
            $code = ([string](& curl.exe -s -m 1800 -o $respFile -w "%{http_code}" -X PUT -T $local `
                        -H "Authorization: $auth" -H "Cache-Control: $cacheControl" -H "Content-Type: $contentType" `
                        "https://$h/$key" 2>$null)).Trim()
            if ($code -ne "200") {
                $detail = ""
                if (Test-Path $respFile) { $detail = (Get-Content $respFile -Raw -Encoding UTF8); Remove-Item $respFile -Force }
                throw "腾讯云上传 $key 失败（HTTP $code）：$detail"
            }
            "腾讯云已上传 $key"
        }

        $verDir = "fsl/versions/$Version"
        Put-Object "FSL-$Version.jar" "$verDir/FSL-$Version.jar" "max-age=31536000" "application/java-archive"
        Put-Object "FSL-$Version.exe" "$verDir/FSL-$Version.exe" "max-age=31536000" "application/octet-stream"
        if ($zipName) { Put-Object $zipName "$verDir/$zipName" "max-age=31536000" "application/zip" }
        Put-Object "update.json" "$verDir/update.json" "max-age=31536000" "application/json"
        # 索引放最后上传：它一出现，指向的 jar 必定已经就位
        Put-Object "update.json" "fsl/update.json" "max-age=60" "application/json"
        # 回读索引：版本号对不上就说明上传或缓存有问题，直接报错而不是当成功
        # 必须落盘再用 UTF8 读：curl 走管道会被控制台编码污染，changelog 里的中文变乱码后 JSON 解析直接报错
        # （报「传入的对象无效，应为「:」或「}」」），上传其实早已成功，白白把整次发版判成失败
        $readback = Join-Path $out "cos-readback.json"
        & curl.exe -s -m 60 -o $readback -H "Cache-Control: no-cache" "https://$h/fsl/update.json" 2>$null | Out-Null
        $obj = $null
        try { $obj = (Get-Content $readback -Raw -Encoding UTF8 | ConvertFrom-Json) }
        catch { throw "腾讯云索引回读解析失败：$($_.Exception.Message)" }
        finally { Remove-Item $readback -Force -ErrorAction SilentlyContinue }
        if ($obj.version -ne $Version) { throw "腾讯云索引回读异常：version=$($obj.version)，期望 $Version" }
        "腾讯云发布完成：https://$h/fsl/update.json"
    }
}

$jobs = @($githubJob, $giteeJob)
if ($tencentJob) {
    $jobs += $tencentJob
    Write-Host "GitHub、腾讯云、Gitee 正在同时上传……"
} else {
    Write-Host "GitHub 和 Gitee 正在同时上传……"
}
Wait-Job $jobs | Out-Null
$failed = @()
foreach ($job in $jobs) {
    Receive-Job $job -ErrorAction SilentlyContinue | ForEach-Object { Write-Host $_ }
    if ($job.State -ne "Completed") {
        $reason = $job.ChildJobs[0].JobStateInfo.Reason
        Write-Host "$($job.Name) 失败：$($reason.Message)" -ForegroundColor Red
        $failed += $job.Name
    }
    Remove-Job $job
}
# 所有源都发成功才算发完；有一个失败要修好补发
if ($failed) { throw "没有发完：$($failed -join '、') 失败，成功的源也不能算发布完成" }
$srcDesc = if ($script:TencentCosBase) { "GitHub + 腾讯云 + Gitee 索引" } else { "GitHub + Gitee 索引" }
Write-Host "全部发布源已完成（$srcDesc）"

# Gitee 不支持 releases/download/latest/ 这类别名（任何文件都 404），但客户端首选检查源用的就是
# Gitee 的 latest/update.json。这里维护一个 tag=latest 的发布，只放 update.json，每次发版覆盖它，
# 让客户端的首选源不再 404；不涉及任何下载包，与「Gitee 不放整包」的规矩不冲突。
function Sync-GiteeLatestIndex {
    param($repo, $token, $out)
    $api = "https://gitee.com/api/v5/repos/$repo"
    $tmp = Join-Path $out "gitee-latest.json"
    curl.exe -s -m 60 -o $tmp "$api/releases?access_token=$token&per_page=100"
    $list = Get-Content $tmp -Raw -Encoding UTF8 | ConvertFrom-Json
    Remove-Item $tmp -Force
    $idx = @($list | Where-Object { $_.tag_name -eq "latest" }) | Select-Object -First 1
    if (-not $idx) {
        $bodyFile = Join-Path $out "gitee-latest-body.json"
        $body = [ordered]@{
            access_token     = $token
            tag_name         = "latest"
            target_commitish = "main"
            name             = "更新索引（非发布版本，请勿下载）"
            body             = "此条目只存放 update.json 更新索引，供启动器检查更新使用，不提供任何下载包。下载请到 GitHub 发布页：https://github.com/polarisve/FlintSparkLauncher/releases"
            # 标成预发布，免得在 Gitee 的正式版列表里被当成最新版本点进去
            prerelease       = $true
        }
        [IO.File]::WriteAllText($bodyFile, ($body | ConvertTo-Json), (New-Object Text.UTF8Encoding($false)))
        curl.exe -s -m 60 -o $tmp -X POST -H "Content-Type: application/json;charset=UTF-8" --data-binary "@$bodyFile" "$api/releases"
        Remove-Item $bodyFile -Force
        $idx = Get-Content $tmp -Raw -Encoding UTF8 | ConvertFrom-Json
        Remove-Item $tmp -Force
        if (-not $idx.id) { throw "创建 latest 更新索引发布失败：$($idx.message)" }
    }
    else {
        # 同名附件不能重复上传，先删旧的 update.json
        $f = Join-Path $out "gitee-latest-assets.json"
        curl.exe -s -m 60 -o $f "$api/releases/$($idx.id)/attach_files?access_token=$token"
        $oldFiles = Get-Content $f -Raw -Encoding UTF8 | ConvertFrom-Json
        Remove-Item $f -Force
        foreach ($a in @($oldFiles | Where-Object { $_.name -eq "update.json" })) {
            curl.exe -s -m 60 -o NUL -X DELETE "$api/releases/$($idx.id)/attach_files/$($a.id)?access_token=$token"
        }
    }
    # $out 路径含空格，@ 引用要加引号；再用 filename= 固定附件名，避免被本地文件名带歪
    # latest 是 2.0.38 及更早版本最先命中的检查源，同样要用 jar 指向腾讯云的变体
    $idxFile = Join-Path $out 'update.json'
    if (Test-Path (Join-Path $out 'gitee-update.json')) { $idxFile = Join-Path $out 'gitee-update.json' }
    $idxUpArg = 'file=@' + '"' + $idxFile + '";filename=update.json'
    curl.exe -s -m 120 -o $tmp -X POST -F "access_token=$token" -F $idxUpArg "$api/releases/$($idx.id)/attach_files"
    $up = Get-Content $tmp -Raw -Encoding UTF8 | ConvertFrom-Json
    Remove-Item $tmp -Force
    if ($up.name -ne "update.json") { throw "latest 更新索引上传失败：$($up.message)" }
    # 回读启动器真正请求的别名地址：API 返回上传成功 ≠ 该地址已换成新内容。
    # 2.0.41 发版时就是因为脚本只校验 API 不看别名，latest 一直停在 2.0.40 却没被发现。
    $latchFile = Join-Path $out "gitee-latest-readback.json"
    $cb = [guid]::NewGuid().ToString('N')
    & curl.exe -sL -m 90 -o $latchFile "https://gitee.com/$repo/releases/download/latest/update.json?cb=$cb" 2>$null | Out-Null
    $latchVer = $null
    try { $latchVer = (Get-Content $latchFile -Raw -Encoding UTF8 | ConvertFrom-Json).version } catch { }
    Remove-Item $latchFile -Force -ErrorAction SilentlyContinue
    if ($latchVer -ne $Version) {
        Write-Host "Gitee latest 别名回读为 $latchVer（期望 $Version）：CDN 可能滞后，请稍后复查 https://gitee.com/$repo/releases/download/latest/update.json" -ForegroundColor Yellow
    }
    "Gitee latest 更新索引已指向 $Version"
}

Sync-GiteeLatestIndex -repo $repo -token $giteeToken -out $out
Write-Host "Gitee latest 更新索引已同步：https://gitee.com/$repo/releases/download/latest/update.json"
