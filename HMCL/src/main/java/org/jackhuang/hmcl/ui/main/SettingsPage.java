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
package org.jackhuang.hmcl.ui.main;

import com.jfoenix.controls.JFXButton;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.beans.WeakInvalidationListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.EntryPoint;
import org.jackhuang.hmcl.LauncherResourceReset;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.fsl.FslVersionsPage;
import org.jackhuang.hmcl.ui.fsl.ds.Fsl;
import org.jackhuang.hmcl.ui.fsl.ds.FslToggle;
import org.jackhuang.hmcl.ui.fsl.ds.FslUpdateCard;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane.MessageType;
import org.jackhuang.hmcl.upgrade.*;
import org.jackhuang.hmcl.util.Lang;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.i18n.SupportedLocale;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.tukaani.xz.XZInputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.jackhuang.hmcl.setting.SettingsManager.settings;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public final class SettingsPage extends ScrollPane {
    @SuppressWarnings("FieldCanBeLocal")
    private final InvalidationListener updateListener;

    public SettingsPage() {
        this.setFitToWidth(true);
        // FSL: 内容不足一屏时不再出现可下拉的空白区域，只有内容超过窗口高度才允许滚动
        this.setFitToHeight(true);

        VBox rootPane = new VBox(10);
        rootPane.setPadding(new Insets(10));
        this.setContent(rootPane);
        FXUtils.smoothScrolling(this);

        {
            VBox updateSection = new VBox(10);

            {
                // FSL: 标题只保留启动器名称，版本号在「关于」页查看，避免窄窗口下标题被裁切
                FslUpdateCard updateCard = new FslUpdateCard(Metadata.FULL_NAME, SVG.UPDATE.createIcon(18));

                // FSL: 「检查更新」只负责检查；更新动作交给右侧独立的「更新」按钮
                Button recheckButton = Fsl.button(i18n("fsl.update.check"), SVG.REFRESH, Fsl.ButtonKind.SECONDARY);
                recheckButton.setOnAction(e -> UpdateChecker.requestCheckUpdate(
                        UpdateChannel.STABLE, settings().acceptPreviewUpdateProperty().get()));

                // FSL: 「更新日志」与「检查更新」保持同一种边框样式
                Button changelogButton = Fsl.button(i18n("fsl.update.changelog"), Fsl.ButtonKind.SECONDARY);
                changelogButton.setOnAction(e -> showChangelog());

                // FSL: 「更新」按钮默认置灰，仅在检测到新版本时点亮
                Button updateButton = Fsl.button(i18n("fsl.update.do_update"), SVG.UPDATE, Fsl.ButtonKind.PRIMARY);
                updateButton.setGraphicTextGap(6);
                updateButton.setDisable(true);
                updateButton.setOnAction(e -> {
                    RemoteVersion latest = UpdateChecker.getLatestVersion();
                    if (UpdateChecker.isOutdated() && latest != null) {
                        UpdateHandler.updateFrom(latest);
                    }
                });

                // FSL: 更新日志/检查更新整组往左移一点，右侧留给「更新」按钮
                updateCard.trailing().setSpacing(8);
                updateCard.trailing().setPadding(new Insets(0, 16, 0, 0));
                updateCard.trailing().getChildren().addAll(changelogButton, recheckButton, updateButton);

                updateListener = any -> {
                    RemoteVersion latest = UpdateChecker.getLatestVersion();
                    // FSL: source() is already the site picked by the network probe (withFastestSource),
                    // so the card names exactly the one source the auto-detection chose.
                    String source = latest != null && latest.source() != null
                            ? RemoteVersion.sourceName(latest.source())
                            : null;

                    boolean hasUpdate = UpdateChecker.isOutdated() && latest != null;

                    if (UpdateChecker.isCheckingUpdate()) {
                        recheckButton.setDisable(true);
                        updateButton.setDisable(true);
                        updateCard.setStatus(i18n("fsl.update.checking_network"), FslUpdateCard.Tone.BUSY);
                        return;
                    }

                    recheckButton.setDisable(false);
                    updateButton.setDisable(!hasUpdate);

                    Throwable t = UpdateChecker.errorProperty().get();
                    if (t != null) {
                        if (t instanceof SelfVerificationException) {
                            updateCard.setStatus(i18n("update.unverified"), FslUpdateCard.Tone.ERROR);
                        } else {
                            updateCard.setStatus(i18n("update.check_failed",
                                    t.getClass().getSimpleName() + ": " + t.getLocalizedMessage()),
                                    FslUpdateCard.Tone.ERROR);
                        }
                    } else if (hasUpdate) {
                        updateCard.setStatus(source == null
                                        ? i18n("update.newest_version", latest.version())
                                        : i18n("fsl.update.new_version", latest.version(), source),
                                FslUpdateCard.Tone.NEW);
                    } else if (latest != null) {
                        updateCard.setStatus(source == null
                                        ? i18n("update.latest")
                                        : i18n("fsl.update.latest_source", source),
                                FslUpdateCard.Tone.LATEST);
                    } else if (UpdateChecker.isCheckingUpdate()) {
                        updateCard.setStatus(i18n("update.checking"), FslUpdateCard.Tone.NORMAL);
                    } else {
                        // FSL: no result yet. Showing "This is the latest version" here made the page
                        // claim the launcher was up to date before any check had finished.
                        updateCard.setStatus(i18n("fsl.update.check"), FslUpdateCard.Tone.NORMAL);
                    }
                };

                UpdateChecker.latestVersionProperty().addListener(new WeakInvalidationListener(updateListener));
                UpdateChecker.outdatedProperty().addListener(new WeakInvalidationListener(updateListener));
                UpdateChecker.checkingUpdateProperty().addListener(new WeakInvalidationListener(updateListener));
                UpdateChecker.errorProperty().addListener(new WeakInvalidationListener(updateListener));

                updateListener.invalidated(null);
                updateSection.getChildren().add(updateCard);
            }

            {
                // FSL: 「历史版本」是更新区里的第二张卡，紧跟启动器更新卡。它把全部已发布版本
                // 列在启动器内，不必再去浏览器翻 COS 目录。
                FslUpdateCard versionsCard = new FslUpdateCard(
                        i18n("fsl.versions.entry"), SVG.LIST.createIcon(18));
                versionsCard.setStatus(i18n("fsl.versions.entry.subtitle"));

                Button versionsButton = Fsl.button(i18n("fsl.versions.open"),
                        SVG.LIST, Fsl.ButtonKind.SECONDARY);
                versionsButton.setOnAction(e -> FslVersionsPage.open());

                versionsCard.trailing().setPadding(new Insets(0, 16, 0, 0));
                versionsCard.trailing().getChildren().add(versionsButton);
                updateSection.getChildren().add(versionsCard);
            }


            {
                FslUpdateCard autoShowCard = new FslUpdateCard(
                        i18n("update.disable_auto_show_update_dialog"), SVG.INFO.createIcon(18));
                autoShowCard.setStatus(i18n("update.disable_auto_show_update_dialog.subtitle"));

                FslToggle autoShowToggle = new FslToggle(settings().disableAutoShowUpdateDialogProperty().get());
                autoShowToggle.selectedProperty().bindBidirectional(settings().disableAutoShowUpdateDialogProperty());
                autoShowCard.trailing().getChildren().add(autoShowToggle);

                updateSection.getChildren().add(autoShowCard);
            }

            {
                // FSL: 「重新下载启动器资源」排在更新区最下方。它删的不是启动器本体，而是启动器
                // 自己装的运行资源（Java 运行时、依赖、缓存）：删完重启走的就是首次启动那条路，
                // 由 JavaRuntimeBootstrap 按当前网络挑最快的国内镜像、分段并发把最新运行时拉回来，
                // 几秒就完成，玩家看到的是首次启动时的那个下载窗口。
                FslUpdateCard redownloadCard = new FslUpdateCard(
                        i18n("fsl.update.redownload"), SVG.REFRESH.createIcon(18));
                redownloadCard.setStatus(i18n("fsl.update.redownload.subtitle"));

                Button redownloadButton = Fsl.button(i18n("fsl.update.redownload.button"),
                        SVG.REFRESH, Fsl.ButtonKind.SECONDARY);
                redownloadButton.setOnAction(e -> {
                    // FSL: 要动磁盘上的运行时和缓存，先让用户确认一次，避免误触。
                    Controllers.confirm(
                            i18n("fsl.update.redownload.confirm"),
                            i18n("fsl.update.redownload"),
                            MessageType.QUESTION,
                            () -> {
                                redownloadButton.setDisable(true);
                                // FSL: 修复分两步走。先向官方更新源要一份最新版本信息：
                                // 如果官网版本确实比本地新，就下载整包重装成本体；
                                // 否则（已是最新、或者官网连不上）只重建本地运行资源。
                                redownloadCard.setStatus(i18n("fsl.update.redownload.fetching"),
                                        FslUpdateCard.Tone.BUSY);

                                Lang.thread(() -> {
                                    try {
                                        SettingsManager.savePendingChanges();
                                    } catch (Throwable t) {
                                        LOG.warning("Failed to save pending changes before repairing", t);
                                    }

                                    RemoteVersion latest = null;
                                    try {
                                        latest = UpdateChecker.fetchLatest(UpdateChannel.getChannel(),
                                                settings().acceptPreviewUpdateProperty().get());
                                    } catch (Throwable t) {
                                        LOG.warning("Failed to fetch the latest launcher version, will repair local resources only", t);
                                    }

                                    // FSL: 只有官网版本严格高于本地才覆盖本体，避免更新源落后时
                                    // 把用户拉回更旧的版本（曾出现过这种降级事故）。
                                    if (latest != null && VersionNumber.compare(Metadata.VERSION, latest.version()) < 0) {
                                        RemoteVersion newer = latest;
                                        LOG.info("Repairing launcher by reinstalling " + newer.version() + " from the official source");
                                        Platform.runLater(() -> {
                                            redownloadCard.setStatus(i18n("fsl.update.redownload.ready", newer.version()),
                                                    FslUpdateCard.Tone.BUSY);
                                            UpdateHandler.redownload(newer);
                                        });
                                        return;
                                    }

                                    try {
                                        Platform.runLater(() -> redownloadCard.setStatus(
                                                i18n("fsl.update.redownload.resetting"), FslUpdateCard.Tone.BUSY));
                                        LauncherResourceReset.resetAndRestart();
                                    } catch (Throwable t) {
                                        LOG.warning("Failed to reset the launcher resources", t);
                                        Platform.runLater(() -> {
                                            redownloadButton.setDisable(false);
                                            redownloadCard.setStatus(i18n("fsl.update.redownload.failed",
                                                            t.getClass().getSimpleName() + ": " + t.getLocalizedMessage()),
                                                    FslUpdateCard.Tone.ERROR);
                                        });
                                        return;
                                    }

                                    // FSL: 清理脚本已拉起，本进程立刻退出，删除动作才能接管那些文件
                                    Platform.runLater(() -> EntryPoint.exit(0));
                                }, "FSL Launcher Repair", true);
                            },
                            () -> {
                            });
                });

                redownloadCard.trailing().setPadding(new Insets(0, 16, 0, 0));
                redownloadCard.trailing().getChildren().add(redownloadButton);
                updateSection.getChildren().add(redownloadCard);
            }

            rootPane.getChildren().addAll(ComponentList.createComponentListTitle(i18n("update")), updateSection);
        }

        {
            ComponentList languagePaneList = new ComponentList();

            {
                var chooseLanguagePane = new LineSelectButton<SupportedLocale>();
                chooseLanguagePane.setTitle(i18n("settings.launcher.language"));

                SupportedLocale currentLocale = I18n.getLocale();
                chooseLanguagePane.setNullSafeConverter(locale -> {
                    if (locale.isDefault())
                        return locale.getDisplayName(currentLocale);
                    else if (locale.isSameLanguage(currentLocale))
                        return locale.getDisplayName(locale);
                    else
                        return locale.getDisplayName(currentLocale) + " - " + locale.getDisplayName(locale);
                });
                chooseLanguagePane.setItems(SupportedLocale.getSupportedLocales());
                chooseLanguagePane.valueProperty().bindBidirectional(settings().languageProperty());

                languagePaneList.getContent().add(chooseLanguagePane);

            }

            rootPane.getChildren().addAll(ComponentList.createComponentListTitle(i18n("settings.launcher.language")), languagePaneList);
        }

        {
            ComponentList miscPaneList = new ComponentList();

            {
                LineToggleButton disableAprilFools = new LineToggleButton();
                disableAprilFools.setTitle(i18n("settings.launcher.disable_april_fools"));
                disableAprilFools.setSubtitle(i18n("settings.take_effect_after_restart"));
                disableAprilFools.selectedProperty().bindBidirectional(settings().disableAprilFoolsProperty());
                miscPaneList.getContent().add(disableAprilFools);
            }

            {
                BorderPane debugPane = new BorderPane();

                Label left = new Label(i18n("settings.launcher.debug"));
                BorderPane.setAlignment(left, Pos.CENTER_LEFT);
                debugPane.setLeft(left);

                JFXButton openLogFolderButton = new JFXButton(i18n("settings.launcher.launcher_log.reveal"));
                openLogFolderButton.setOnAction(e -> openLogFolder());
                openLogFolderButton.getStyleClass().add("jfx-button-border");
                if (LOG.getLogFile() == null)
                    openLogFolderButton.setDisable(true);

                SpinnerPane exportLogPane = new SpinnerPane();

                JFXButton logButton = FXUtils.newBorderButton(i18n("settings.launcher.launcher_log.export"));
                exportLogPane.setContent(logButton);
                logButton.setOnAction(e -> {
                    exportLogPane.showSpinner();
                    onExportLogs().whenCompleteAsync((result, exception) -> {
                        exportLogPane.hideSpinner();
                        if (exception == null) {
                            Controllers.dialog(i18n("settings.launcher.launcher_log.export.success", result));
                            FXUtils.showFileInExplorer(result);
                        } else {
                            LOG.warning("Failed to export logs", exception);
                            Controllers.dialog(
                                    i18n("settings.launcher.launcher_log.export.failed") + "\n" + StringUtils.getStackTrace(exception),
                                    null,
                                    MessageType.ERROR
                            );
                        }
                    }, Schedulers.javafx());
                });

                HBox buttonBox = new HBox();
                buttonBox.setSpacing(10);
                buttonBox.getChildren().addAll(openLogFolderButton, exportLogPane);
                BorderPane.setAlignment(buttonBox, Pos.CENTER_RIGHT);
                debugPane.setRight(buttonBox);

                miscPaneList.getContent().add(debugPane);
            }

            rootPane.getChildren().addAll(ComponentList.createComponentListTitle(i18n("settings.launcher.misc")), miscPaneList);
        }
    }

    private void openLogFolder() {
        FXUtils.openFolder(LOG.getLogFile().getParent());
    }

    private void showChangelog() {
        RemoteVersion latest = UpdateChecker.getLatestVersion();
        if (latest != null && latest.changelog() != null && !latest.changelog().isBlank()) {
            Controllers.dialog(latest.changelog().strip(), i18n("update.changelog"), MessageType.INFO);
        } else if (latest != null && latest.page() != null) {
            FXUtils.openLink(latest.page());
        } else {
            FXUtils.openLink(Metadata.PUBLISH_URL);
        }
    }

    private void onUpdate() {
        RemoteVersion target = UpdateChecker.getLatestVersion();
        if (target == null) {
            return;
        }
        UpdateHandler.updateFrom(target);
    }

    private static String getEntryName(Set<String> entryNames, String name) {
        if (entryNames.add(name)) {
            return name;
        }

        for (long i = 1; ; i++) {
            String newName = name + "." + i;
            if (entryNames.add(newName)) {
                return newName;
            }
        }
    }

    /// This method guarantees to close both `input` and the current zip entry.
    ///
    /// If no exception occurs, this method returns `true`;
    /// If an exception occurs while reading from `input`, this method returns `false`;
    /// If an exception occurs while writing to `output`, this method will throw it as is.
    private static boolean exportLogFile(ZipOutputStream output,
                                         Path file, // For logging
                                         String entryName,
                                         InputStream input,
                                         byte[] buffer) throws IOException {
        //noinspection TryFinallyCanBeTryWithResources
        try {
            output.putNextEntry(new ZipEntry(entryName));
            int read;
            while (true) {
                try {
                    read = input.read(buffer);
                    if (read <= 0)
                        return true;
                } catch (Throwable ex) {
                    LOG.warning("Failed to decompress log file " + file, ex);
                    return false;
                }

                output.write(buffer, 0, read);
            }
        } finally {
            try {
                input.close();
            } catch (Throwable ex) {
                LOG.warning("Failed to close log file " + file, ex);
            }
            output.closeEntry();
        }
    }

    private CompletableFuture<Path> onExportLogs() {
        return CompletableFuture.supplyAsync(Lang.wrap(() -> {
            String nameBase = "hmcl-exported-logs-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss"));
            List<Path> recentLogFiles = LOG.findRecentLogFiles(5);

            Path outputFile;
            if (recentLogFiles.isEmpty()) {
                outputFile = Metadata.CURRENT_DIRECTORY.resolve(nameBase + ".log");

                LOG.info("Exporting latest logs to " + outputFile);
                try (OutputStream output = Files.newOutputStream(outputFile)) {
                    LOG.exportLogs(output);
                }
            } else {
                outputFile = Metadata.CURRENT_DIRECTORY.resolve(nameBase + ".zip");

                LOG.info("Exporting latest logs to " + outputFile);

                byte[] buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
                try (var os = Files.newOutputStream(outputFile);
                     var zos = new ZipOutputStream(os)) {

                    Set<String> entryNames = new HashSet<>();

                    for (Path path : recentLogFiles) {
                        String fileName = FileUtils.getName(path);
                        String extension = StringUtils.substringAfterLast(fileName, '.');

                        if ("gz".equals(extension) || "xz".equals(extension)) {
                            // If an exception occurs while decompressing the input file, we should
                            // ensure the input file and the current zip entry are closed,
                            // then copy the compressed file content as-is into a new entry in the zip file.

                            InputStream input = null;
                            try {
                                input = Files.newInputStream(path);
                                input = "gz".equals(extension)
                                        ? new GZIPInputStream(input)
                                        : new XZInputStream(input);
                            } catch (Throwable ex) {
                                LOG.warning("Failed to open log file " + path, ex);
                                IOUtils.closeQuietly(input, ex);
                                input = null;
                            }

                            String entryName = getEntryName(entryNames, StringUtils.substringBeforeLast(fileName, "."));
                            if (input != null && exportLogFile(zos, path, entryName, input, buffer))
                                continue;
                        }

                        // Copy the log file content as-is into a new entry in the zip file.
                        // If an exception occurs while decompressing the input file, we should
                        // ensure the input file and the current zip entry are closed.

                        InputStream input;
                        try {
                            input = Files.newInputStream(path);
                        } catch (Throwable ex) {
                            LOG.warning("Failed to open log file " + path, ex);
                            continue;
                        }

                        exportLogFile(zos, path, getEntryName(entryNames, fileName), input, buffer);
                    }

                    zos.putNextEntry(new ZipEntry(getEntryName(entryNames, "hmcl-latest.log")));
                    LOG.exportLogs(zos);
                    zos.closeEntry();
                }
            }

            return outputFile;
        }), Schedulers.io());
    }
}
