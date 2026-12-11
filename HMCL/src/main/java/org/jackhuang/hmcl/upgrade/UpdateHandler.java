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
package org.jackhuang.hmcl.upgrade;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import javafx.application.Platform;
import org.jackhuang.hmcl.EntryPoint;
import org.jackhuang.hmcl.Main;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.UpgradeDialog;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane.MessageType;
import org.jackhuang.hmcl.util.FileSaver;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.SwingUtils;
import org.jackhuang.hmcl.util.TaskCancellationAction;
import org.jackhuang.hmcl.util.io.JarUtils;
import org.jackhuang.hmcl.util.platform.OperatingSystem;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.jackhuang.hmcl.ui.FXUtils.checkFxUserThread;
import static org.jackhuang.hmcl.util.Lang.thread;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public final class UpdateHandler {
    private UpdateHandler() {
    }

    /**
     * @return whether to exit
     */
    public static boolean processArguments(String[] args) {
        breakForceUpdateFeature();

        if (isNestedApplication()) {
            // updated from old versions
            try {
                performMigration();
            } catch (IOException e) {
                LOG.warning("Failed to perform migration", e);
                SwingUtils.showErrorDialog(i18n("fatal.apply_update_failure", Metadata.MANUAL_UPDATE_URL) + "\n" + StringUtils.getStackTrace(e));
            }
            return true;
        }

        // FSL: --reinstall-to 是「重新下载启动器资源」用的落地参数，比普通更新多做一步：
        // 先把当前版本的启动器文件删掉，再把全新下载的整包装回去。
        if (args.length == 2 && (args[0].equals("--apply-to") || args[0].equals("--reinstall-to"))) {
            if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS && !OperatingSystem.isWindows7OrLater()) {
                SwingUtils.showErrorDialog(i18n("fatal.apply_update_need_win7", Metadata.PUBLISH_URL));
                return true;
            }

            try {
                applyUpdate(Paths.get(args[1]), args[0].equals("--reinstall-to"));
            } catch (IOException e) {
                LOG.warning("Failed to apply update", e);
                SwingUtils.showErrorDialog(i18n("fatal.apply_update_failure", Metadata.MANUAL_UPDATE_URL) + "\n" + StringUtils.getStackTrace(e));
            }
            return true;
        }

        if (isFirstLaunchAfterUpgrade()) {
            SwingUtils.showInfoDialog(i18n("fatal.migration_requires_manual_reboot"));
            return true;
        }

        return false;
    }

    /// FSL: true from the moment an update download starts until it fails or is cancelled
    /// (on success the launcher restarts). Only one update may run at a time.
    private static volatile boolean updating;

    public static boolean isUpdating() {
        return updating;
    }

    public static void updateFrom(RemoteVersion version) {
        checkFxUserThread();

        if (updating) {
            Controllers.dialog(i18n("fsl.update.running"));
            return;
        }

        if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS && !OperatingSystem.isWindows7OrLater()) {
            Controllers.dialog(i18n("fatal.apply_update_need_win7", Metadata.PUBLISH_URL), i18n("message.error"), MessageType.ERROR);
            return;
        }

        Controllers.dialog(new UpgradeDialog(version, chosen -> {
            if (updating) { // two upgrade dialogs were open and both were confirmed
                Controllers.dialog(i18n("fsl.update.running"));
                return;
            }
            updating = true;
            // FSL: download from the faster site found by the network test (the other one is the backup)
            LOG.info("Updating to " + chosen);
            Path downloaded;
            try {
                downloaded = Files.createTempFile("hmcl-update-", ".jar");
            } catch (IOException e) {
                LOG.warning("Failed to create temp file", e);
                updating = false;
                return;
            }

            Task<?> task = new HMCLDownloadTask(chosen, downloaded);

            TaskExecutor executor = task.executor();
            Controllers.taskDialog(executor, i18n("fsl.task.update", version.version()), TaskCancellationAction.NORMAL);
            thread(() -> {
                boolean success = executor.test();

                if (success) {
                    try {
                        if (!IntegrityChecker.isSelfVerified() && !IntegrityChecker.DISABLE_SELF_INTEGRITY_CHECK) {
                            // FSL: never block the update because of the jar that is already running:
                            // the jar that was just downloaded is verified in requestUpdate below, and a
                            // modified local jar has no way to recover if it refuses to be replaced.
                            LOG.warning("Current JAR is not verified, the update continues");
                        }

                        var latch = new CountDownLatch(1);
                        Platform.runLater(() -> {
                            try {
                                SettingsManager.savePendingChanges();
                            } finally {
                                latch.countDown();
                            }
                        });

                        try {
                            latch.await();
                        } catch (InterruptedException ignored) {
                            // Ignore
                        }

                        try {
                            FileSaver.waitForAllSaves();
                        } catch (InterruptedException ignored) {
                            // Ignore
                        }

                        requestUpdate(downloaded, getCurrentLocation());
                        EntryPoint.exit(0);
                    } catch (IOException e) {
                        LOG.warning("Failed to update to " + version, e);
                        updating = false;
                        Platform.runLater(() -> Controllers.dialog(StringUtils.getStackTrace(e), i18n("update.failed"), MessageType.ERROR));
                    }

                } else {
                    Exception e = executor.getException();
                    updating = false;
                    LOG.warning("Failed to update to " + version, e);
                    if (!(e instanceof CancellationException)) {
                        Platform.runLater(() -> Controllers.dialog(e.toString(), i18n("update.failed"), MessageType.ERROR));
                    }
                }
            });
        }));
    }

    /// FSL: 「重新下载启动器资源」。它不是更新：不看本地版本新旧、不弹更新确认框，
    /// 直接把当前版本的启动器文件删掉，再从官方更新源拿最新版本的整份启动器资源写回原位。
    /// 更新源由调用方传进来的版本决定（`RemoteVersion#withFastestSource` 已按当前网络挑过最快源）。
    ///
    /// 用于更新流程走不通、或者本地启动器文件损坏的场景：玩家点一下就能拿回一份官方最新版本。
    public static void redownload(RemoteVersion version) {
        checkFxUserThread();

        if (updating) {
            Controllers.dialog(i18n("fsl.update.running"));
            return;
        }

        if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS && !OperatingSystem.isWindows7OrLater()) {
            Controllers.dialog(i18n("fatal.apply_update_need_win7", Metadata.PUBLISH_URL), i18n("message.error"), MessageType.ERROR);
            return;
        }

        updating = true;
        LOG.info("Redownloading launcher resources from " + version);

        Path downloaded;
        try {
            downloaded = Files.createTempFile("fsl-redownload-", ".jar");
        } catch (IOException e) {
            LOG.warning("Failed to create temp file", e);
            updating = false;
            return;
        }

        Task<?> task = new HMCLDownloadTask(version, downloaded);
        TaskExecutor executor = task.executor();
        Controllers.taskDialog(executor, i18n("fsl.task.redownload", version.version()), TaskCancellationAction.NORMAL);
        thread(() -> {
            boolean success = executor.test();

            if (success) {
                try {
                    var latch = new CountDownLatch(1);
                    Platform.runLater(() -> {
                        try {
                            SettingsManager.savePendingChanges();
                        } finally {
                            latch.countDown();
                        }
                    });

                    try {
                        latch.await();
                    } catch (InterruptedException ignored) {
                        // Ignore
                    }

                    try {
                        FileSaver.waitForAllSaves();
                    } catch (InterruptedException ignored) {
                        // Ignore
                    }

                    requestReinstall(downloaded, getCurrentLocation());
                    EntryPoint.exit(0);
                } catch (IOException e) {
                    LOG.warning("Failed to reinstall launcher resources", e);
                    updating = false;
                    Platform.runLater(() -> Controllers.dialog(StringUtils.getStackTrace(e), i18n("update.failed"), MessageType.ERROR));
                }
            } else {
                Exception e = executor.getException();
                updating = false;
                LOG.warning("Failed to download launcher resources", e);
                if (!(e instanceof CancellationException)) {
                    Platform.runLater(() -> Controllers.dialog(e.toString(), i18n("update.failed"), MessageType.ERROR));
                }
            }
        });
    }

    /// FSL: 「重新下载启动器资源」用。先把上一次更新留在临时目录里的启动器包删掉，
    /// 保证接下来下载到的是全新的一整份资源，而不是复用可能已经损坏的旧文件。
    public static void clearStaleUpdatePackages() {
        Path tmp = Paths.get(System.getProperty("java.io.tmpdir"));
        // FSL: 除了更新用的临时包，也要清掉「重新下载启动器资源」上一次没走完留下的整包
        for (String glob : new String[]{"hmcl-update-*.jar", "fsl-redownload-*.jar"}) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(tmp, glob)) {
                for (Path path : stream) {
                    try {
                        Files.deleteIfExists(path);
                        LOG.info("Removed stale update package " + path);
                    } catch (IOException e) {
                        LOG.warning("Failed to remove stale update package " + path, e);
                    }
                }
            } catch (IOException e) {
                LOG.warning("Failed to clean stale update packages", e);
            }
        }
    }

    private static void applyUpdate(Path target, boolean reinstall) throws IOException {
        LOG.info("Applying update to " + target);

        Path self = getCurrentLocation();
        if (!IntegrityChecker.DISABLE_SELF_INTEGRITY_CHECK && !IntegrityChecker.isSelfVerified()) {
            // FSL: the jar that just started was verified before it was handed over to Java, so a
            // failure here means the copy was altered afterwards; applying the update is still the
            // only way back to a verified installation, hence a warning instead of an abort.
            LOG.warning("Current JAR is not verified, applying the update anyway");
        }

        if (reinstall) {
            // FSL: 「重新下载启动器资源」不覆盖旧文件，而是把当前版本的启动器文件直接删掉，
            // 再把刚下载的整份新文件放回原路径：磁盘上不会留下半新半旧的残件。
            // 新文件先写成同后缀的临时文件（exe 头按后缀从新包里取，不依赖旧文件），
            // 只有写成功了才删旧文件，避免下载或写入异常时把启动器删成残废。
            Path staged = target.resolveSibling(stagedName(target));
            ExecutableHeaderHelper.copyWithHeader(self, staged);
            LOG.info("Removing current launcher " + target);
            try {
                Files.deleteIfExists(target);
            } catch (IOException e) {
                LOG.warning("Failed to remove the old launcher, it will be replaced instead", e);
            }
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        } else {
            ExecutableHeaderHelper.copyWithHeader(self, target);
        }

        Optional<Path> newFilename = tryRename(target, Metadata.VERSION);
        if (newFilename.isPresent()) {
            LOG.info("Move " + target + " to " + newFilename.get());
            try {
                Files.move(target, newFilename.get());
                target = newFilename.get();
            } catch (IOException e) {
                LOG.warning("Failed to move target", e);
            }
        }

        startJava(target);
    }

    private static void requestUpdate(Path updateTo, Path self) throws IOException {
        if (!IntegrityChecker.DISABLE_SELF_INTEGRITY_CHECK) {
            IntegrityChecker.verifyJar(updateTo);
        }
        startJava(updateTo, "--apply-to", self.toString());
    }

    /// FSL: 「重新下载启动器资源」的落地：校验新下载的整包，再用 --reinstall-to 启动它，
    /// 由新进程删掉当前版本的启动器文件并把新文件放回原位。
    private static void requestReinstall(Path downloaded, Path self) throws IOException {
        if (!IntegrityChecker.DISABLE_SELF_INTEGRITY_CHECK) {
            IntegrityChecker.verifyJar(downloaded);
        }
        startJava(downloaded, "--reinstall-to", self.toString());
    }

    /// FSL: 重下时新文件的临时名，保留原后缀（exe 的头部要按后缀从新包里取）。
    private static String stagedName(Path target) {
        String name = target.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name + ".new" : name.substring(0, dot) + ".new" + name.substring(dot);
    }

    public static void startJava(Path jar, String... appArgs) throws IOException {
        List<String> commandline = new ArrayList<>();
        commandline.add(JavaRuntime.getDefault().getBinary().toString());

        try {
            for (String inputArgument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (inputArgument.startsWith("-D") || inputArgument.startsWith("-X")) {
                    commandline.add(inputArgument);
                }
            }
        } catch (Throwable ignored) {
            // ManagementFactory not available
            for (Map.Entry<Object, Object> entry : System.getProperties().entrySet()) {
                if (entry.getKey() instanceof String key && key.startsWith("hmcl.")) {
                    commandline.add("-D" + key + "=" + entry.getValue());
                }
            }
        }

        commandline.add("-jar");
        commandline.add(jar.toAbsolutePath().toString());
        commandline.addAll(Arrays.asList(appArgs));
        LOG.info("Starting process: " + maskCommandline(commandline));
        new ProcessBuilder(commandline)
                .directory(Paths.get("").toAbsolutePath().toFile())
                .inheritIO()
                .start();
    }

    private static String maskCommandline(List<String> commandline) {
        return commandline.stream().map(str -> {
            if (str.startsWith("-D")) {
                int eqIdx = str.indexOf('=');
                if (eqIdx != -1) {
                    String key = str.substring(2, eqIdx);
                    String value = str.substring(eqIdx + 1);
                    if (key.contains("http.proxy") ||
                            key.startsWith("https.proxy") ||
                            key.startsWith("socksProxy") ||
                            key.equals("hmcl.microsoft.auth.id") ||
                            key.equals("hmcl.curseforge.apikey")
                    ) {
                        return "-D" + key + "=" + (value.isEmpty() ? "" : value.charAt(0) + "*".repeat(value.length() - 1));
                    }
                }
            }

            return str;
        }).collect(Collectors.joining(" "));
    }

    private static Optional<Path> tryRename(Path path, String newVersion) {
        String filename = path.getFileName().toString();
        Matcher matcher = Pattern.compile("^(?<prefix>(?:[hH][mM][cC][lL]|[fF][sS][lL])[.-])(?<version>\\d+(?:\\.\\d+)*)(?<suffix>\\.[^.]+)$").matcher(filename);
        if (matcher.find()) {
            String newFilename = matcher.group("prefix") + newVersion + matcher.group("suffix");
            if (!newFilename.equals(filename)) {
                return Optional.of(path.resolveSibling(newFilename));
            }
        }
        return Optional.empty();
    }

    private static Path getCurrentLocation() throws IOException {
        Path path = JarUtils.thisJarPath();
        if (path == null) {
            throw new IOException("Failed to find current HMCL location");
        }
        return path;
    }

    // ==== support for old versions ===
    private static void performMigration() throws IOException {
        LOG.info("Migrating from old versions");

        Path location = getParentApplicationLocation()
                .orElseThrow(() -> new IOException("Failed to get parent application location"));

        requestUpdate(getCurrentLocation(), location);
    }

    /**
     * This method must be called from the main thread.
     */
    private static boolean isNestedApplication() {
        StackTraceElement[] stacktrace = Thread.currentThread().getStackTrace();
        for (int i = 0; i < stacktrace.length; i++) {
            StackTraceElement element = stacktrace[i];
            if (Main.class.getName().equals(element.getClassName()) && "main".equals(element.getMethodName())) {
                // we've reached the main method
                return i + 1 != stacktrace.length;
            }
        }
        return false;
    }

    private static Optional<Path> getParentApplicationLocation() {
        String command = System.getProperty("sun.java.command");
        if (command != null) {
            Path path = Paths.get(command);
            if (Files.isRegularFile(path)) {
                return Optional.of(path.toAbsolutePath());
            }
        }
        return Optional.empty();
    }

    private static boolean isFirstLaunchAfterUpgrade() {
        Path currentPath = JarUtils.thisJarPath();
        if (currentPath != null) {
            Path updated = Metadata.HMCL_USER_HOME.resolve("HMCL-" + Metadata.VERSION + ".jar");
            if (currentPath.equals(updated.toAbsolutePath())) {
                return true;
            }
        }
        return false;
    }

    private static void breakForceUpdateFeature() {
        Path hmclVersionJson = Metadata.HMCL_USER_HOME.resolve("hmclver.json");
        if (Files.isRegularFile(hmclVersionJson)) {
            try {
                Map<?, ?> content = new Gson().fromJson(Files.readString(hmclVersionJson), Map.class);
                Object ver = content.get("ver");
                if (ver instanceof String && ((String) ver).startsWith("3.")) {
                    Files.delete(hmclVersionJson);
                    LOG.info("Successfully broke the force update feature");
                }
            } catch (IOException e) {
                LOG.warning("Failed to break the force update feature", e);
            } catch (JsonParseException e) {
                hmclVersionJson.toFile().delete();
            }
        }
    }
}
