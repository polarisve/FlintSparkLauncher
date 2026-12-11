/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2020  huangyuhui <huanghongxun2008@126.com> and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl;

import org.jackhuang.hmcl.util.io.JarUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// FSL: 「重新下载启动器资源」。
///
/// 它删的不是启动器本体，而是启动器自己安装、随时能重新下回来的运行资源：自带的 Java
/// 运行时、依赖缓存、下载缓存。删完重启启动器，得到的正是「把配置资源全删了」之后的那条
/// 首次启动路径——由 [`JavaRuntimeBootstrap`] 自己挑当前网络最快的那几个国内镜像、分段
/// 并发把最新运行时拉回来，所以几秒就能下完。
///
/// 当前进程本身就跑在要被删掉的那份运行时上（Windows 不允许删除正在执行的文件），
/// 因此删除与重启交给一个「等本进程退出后才动手」的脚本执行；新进程带着
/// [`#REDOWNLOAD_FLAG`] 启动，先重下载运行时，再用新运行时进入正常流程。
public final class LauncherResourceReset {

    /// 新进程用来区分「这次启动是资源重置后的首次启动」的启动参数。
    public static final String REDOWNLOAD_FLAG = "--fsl-redownload-resources";

    /// 启动器自己安装、随时可以重新下载回来的资源目录（相对 [Metadata#HMCL_LOCAL_HOME]）。
    /// 账号、存档、启动器设置都不在这里，删掉不影响玩家数据。
    private static final String[] RESOURCE_DIRECTORIES = {
            "java",          // 自带的 Java 运行时
            "dependencies",  // SelfDependencyPatcher 下载的依赖
            "cache"          // 下载缓存（含 JavaFX 模块缓存）
    };

    private LauncherResourceReset() {
    }

    /// 本次启动是否由「重新下载启动器资源」发起。
    public static boolean hasRedownloadFlag(String[] args) {
        if (args == null)
            return false;
        for (String arg : args) {
            if (REDOWNLOAD_FLAG.equalsIgnoreCase(arg))
                return true;
        }
        return false;
    }

    /// 删掉启动器自带的运行资源并重新启动启动器，正常返回即代表清理脚本已经拉起。
    ///
    /// 删除动作由独立脚本在本进程退出之后执行，脚本随后用 [REDOWNLOAD_FLAG] 重新拉起启动器。
    public static void resetAndRestart() throws IOException {
        Path self = JarUtils.thisJarPath();
        if (self == null)
            throw new IOException("Failed to find the current FSL location");
        self = self.toAbsolutePath().normalize();

        Path script = Files.createTempFile("fsl-reset-resources-", ".ps1");
        String content = buildScript(ProcessHandle.current().pid(), self, Metadata.HMCL_LOCAL_HOME);
        // PowerShell 5.1 按 ANSI 读取没有 BOM 的脚本，路径里有中文就会读坏，这里补上 BOM。
        Files.write(script, ("\ufeff" + content).getBytes(StandardCharsets.UTF_8));

        LOG.info("Deleting the launcher resources under " + Metadata.HMCL_LOCAL_HOME
                + " and restarting " + self + " (script: " + script + ")");

        ProcessBuilder builder = new ProcessBuilder(
                "powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-WindowStyle", "Hidden", "-File", script.toAbsolutePath().toString());
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.start();
    }

    private static String buildScript(long pid, Path self, Path localHome) {
        StringBuilder script = new StringBuilder();
        script.append("$ErrorActionPreference = 'SilentlyContinue'\n");
        script.append("try { Wait-Process -Id ").append(pid).append(" -Timeout 180 } catch { }\n");
        script.append("Start-Sleep -Milliseconds 500\n");
        for (String name : RESOURCE_DIRECTORIES) {
            appendRemove(script, localHome.resolve(name));
        }

        // 重新拉起启动器：优先用系统自带的 Java 带上开关启动，这样才能确定走「重新下载运行时」
        // 这条路；找不到可用的系统 Java 时退回直接启动 exe，由启动器自身的自愈流程补齐资源。
        String exe = quote(self);
        String workDir = quote(self.getParent());
        script.append("$exe = '").append(exe).append("'\n");
        script.append("$javaw = $null\n");
        script.append("if ($env:JAVA_HOME) { $c = Join-Path $env:JAVA_HOME 'bin\\javaw.exe'; if (Test-Path -LiteralPath $c) { $javaw = $c } }\n");
        script.append("if (-not $javaw) { foreach ($root in @('C:\\Program Files\\Java', 'C:\\Program Files\\Eclipse Adoptium', 'C:\\Program Files\\Microsoft', 'C:\\Program Files\\Zulu')) { if (-not $javaw -and (Test-Path -LiteralPath $root)) { $c = Get-ChildItem -LiteralPath $root -Directory | Where-Object { $_.Name -match 'jdk[-_]?(1[7-9]|[2-9][0-9])' } | Sort-Object Name -Descending | ForEach-Object { Join-Path $_.FullName 'bin\\javaw.exe' } | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1; if ($c) { $javaw = $c } } } }\n");
        script.append("if (-not $javaw) { $c = Get-Command javaw.exe -ErrorAction SilentlyContinue; if ($c) { $javaw = $c.Source } }\n");
        script.append("if ($javaw) {\n");
        script.append("  Start-Process -FilePath $javaw -ArgumentList ('-jar \"' + $exe + '\" ")
                .append(REDOWNLOAD_FLAG).append("') -WorkingDirectory '").append(workDir).append("'\n");
        script.append("} else {\n");
        script.append("  Start-Process -FilePath $exe -WorkingDirectory '").append(workDir).append("'\n");
        script.append("}\n");
        return script.toString();
    }

    private static void appendRemove(StringBuilder script, Path directory) {
        String path = quote(directory);
        script.append("if (Test-Path -LiteralPath '").append(path).append("') { Remove-Item -LiteralPath '")
                .append(path).append("' -Recurse -Force }\n");
    }

    private static String quote(Path path) {
        return path.toAbsolutePath().normalize().toString().replace("'", "''");
    }
}
