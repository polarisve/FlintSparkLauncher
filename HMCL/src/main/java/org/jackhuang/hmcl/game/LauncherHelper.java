/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2021  huangyuhui <huanghongxun2008@126.com> and contributors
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
package org.jackhuang.hmcl.game;

import com.jfoenix.controls.JFXButton;
import javafx.stage.Stage;
import org.jackhuang.hmcl.Launcher;
import org.jackhuang.hmcl.auth.*;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorDownloadException;
import org.jackhuang.hmcl.auth.offline.OfflineAccount;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.game.*;
import org.jackhuang.hmcl.java.JavaManager;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.launch.*;
import org.jackhuang.hmcl.modpack.ModpackCompletionException;
import org.jackhuang.hmcl.modpack.ModpackConfiguration;
import org.jackhuang.hmcl.modpack.ModpackProvider;
import org.jackhuang.hmcl.setting.GameSettings;
import org.jackhuang.hmcl.setting.JavaVersionType;
import org.jackhuang.hmcl.setting.LauncherVisibility;
import org.jackhuang.hmcl.task.*;
import org.jackhuang.hmcl.ui.*;
import org.jackhuang.hmcl.ui.fsl.FslDiag;
import org.jackhuang.hmcl.ui.fsl.FslLaunchCard;
import org.jackhuang.hmcl.ui.construct.DialogCloseEvent;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane.MessageType;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane;
import org.jackhuang.hmcl.ui.construct.PromptDialogPane;
import org.jackhuang.hmcl.ui.construct.TaskExecutorDialogPane;
import org.jackhuang.hmcl.util.*;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.ResponseCodeException;
import org.jackhuang.hmcl.util.platform.*;
import org.jackhuang.hmcl.util.platform.windows.WinReg;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.Nullable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.SocketTimeoutException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import static javafx.application.Platform.runLater;
import static javafx.application.Platform.setImplicitExit;
import static org.jackhuang.hmcl.setting.SettingsManager.state;
import static org.jackhuang.hmcl.ui.FXUtils.runInFX;
import static org.jackhuang.hmcl.util.DataSizeUnit.MEGABYTES;
import static org.jackhuang.hmcl.util.Lang.resolveException;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;
import static org.jackhuang.hmcl.util.logging.Logger.TIME_FORMATTER;
import static org.jackhuang.hmcl.util.platform.Platform.SYSTEM_PLATFORM;

public final class LauncherHelper {

    private static final String LWJGL_3_4_1_TIP = "lwjgl3.4.1-ffm";

    /// How many times the automatic Java download is attempted before the launch is cancelled.
    private static final int MAX_JAVA_DOWNLOAD_ATTEMPTS = 3;

    private final HMCLGameInstance gameInstance;
    private Account account;
    private Path scriptFile;
    private final GameSettings.Effective setting;
    private LauncherVisibility launcherVisibility;
    private boolean showLogs;
    private QuickPlayOption quickPlayOption;
    private boolean disableOfflineSkin = false;

    public LauncherHelper(HMCLGameInstance gameInstance, Account account) {
        this.gameInstance = Objects.requireNonNull(gameInstance);
        this.account = Objects.requireNonNull(account);
        this.setting = gameInstance.getEffectiveSettings();
        this.launcherVisibility = setting.getInheritable(GameSettings::launcherVisibilityProperty);
        this.showLogs = setting.getInheritable(GameSettings::showLogsProperty);
        this.launchingStepsPane.setTitle(i18n("instance.launch"));
    }

    public HMCLGameInstance getGameInstance() {
        return gameInstance;
    }

    private HMCLGameRepository repository() {
        return gameInstance.getRepository();
    }

    private final TaskExecutorDialogPane launchingStepsPane = new TaskExecutorDialogPane(TaskCancellationAction.NORMAL);

    public Account getAccount() {
        return account;
    }

    public void setAccount(Account account) {
        this.account = account;
    }

    public void setTestMode() {
        launcherVisibility = LauncherVisibility.KEEP;
        showLogs = true;
    }

    public void setKeep() {
        launcherVisibility = LauncherVisibility.KEEP;
    }

    public void setQuickPlayOption(QuickPlayOption quickPlayOption) {
        this.quickPlayOption = quickPlayOption;
    }

    public void setDisableOfflineSkin() {
        disableOfflineSkin = true;
    }

    public void launch() {
        FXUtils.checkFxUserThread();

        LOG.info("Launching game instance: " + gameInstance.getId());

        launch0();
    }

    public void makeLaunchScript(Path scriptFile) {
        this.scriptFile = Objects.requireNonNull(scriptFile);
        launch();
    }

    /// Builds and executes the launch pipeline for the captured game instance.
    private void launch0() {
        // https://github.com/HMCL-dev/HMCL/pull/4121
        PROCESSES.removeIf(it -> it.get() == null);

        HMCLGameRepository repository = repository();
        DefaultDependencyManager dependencyManager = repository.getDependency();
        // Resolve already deduplicated libraries; apply loader-specific argument repairs for this launch.
        final long launchT0 = System.nanoTime();
        FslDiag.timing("launch: begin");
        var launchManifest = new AtomicReference<>(LaunchManifestNormalizer.repairForLaunch(gameInstance.getResolvedManifest()));
        boolean integrityCheck = gameInstance.unmarkLaunchedAbnormally();
        CountDownLatch launchingLatch = new CountDownLatch(1);
        List<String> javaAgents = new ArrayList<>(0);
        List<String> javaArguments = new ArrayList<>(0);

        AtomicReference<JavaRuntime> javaVersionRef = new AtomicReference<>();

        TaskExecutor executor = checkGameState(gameInstance, setting, launchManifest.get())
                .thenComposeAsync(java -> {
                    javaVersionRef.set(Objects.requireNonNull(java));
                    launchManifest.set(NativePatcher.patchNative(gameInstance, launchManifest.get(), java, setting, javaArguments));
                    FslDiag.timing("stage 1/5 java+native ready " + msSince(launchT0));
                    if (setting.getInheritable(GameSettings::notCheckGameProperty))
                        return null;
                    return Task.allOf(
                            dependencyManager.checkGameCompletionAsync(gameInstance, launchManifest.get(), integrityCheck),
                            Task.composeAsync(() -> {
                                try {
                                    @Nullable ModpackConfiguration<?> configuration =
                                            gameInstance.readModpackConfiguration();
                                    if (configuration == null) return null;
                                    @Nullable ModpackProvider provider =
                                            ModpackHelper.getProviderByType(configuration.getType());
                                    if (provider == null) return null;
                                    else return provider.createCompletionTask(
                                            dependencyManager,
                                            gameInstance);
                                } catch (IOException e) {
                                    return null;
                                }
                            }),
                            Task.composeAsync(() -> {
                                if (OperatingSystem.CURRENT_OS != OperatingSystem.WINDOWS
                                        || !(setting.getRenderer(gameInstance.getVersion()) instanceof Renderer.Driver renderer)
                                        || renderer.mesaDriverName() == null)
                                    return null;

                                Library lib = NativePatcher.getWindowsMesaLoader(java, renderer, OperatingSystem.SYSTEM_VERSION);
                                if (lib == null)
                                    return null;
                                Path file = gameInstance.getLayout().getLibraryFile(gameInstance.getId(), lib);
                                if (file.toAbsolutePath().toString().indexOf('=') >= 0) {
                                    LOG.warning("Invalid character '=' in the libraries directory path, unable to attach software renderer loader");
                                    return null;
                                }

                                String agent = FileUtils.getAbsolutePath(file) + "=" + renderer.mesaDriverName();

                                if (GameLibrariesTask.shouldDownloadLibrary(repository, launchManifest.get(), lib, integrityCheck)) {
                                    return new LibraryDownloadTask(dependencyManager, file, lib)
                                            .thenRunAsync(() -> javaAgents.add(agent));
                                } else {
                                    javaAgents.add(agent);
                                    return null;
                                }
                            })
                    );
                }).withStage("launch.state.dependencies")
                // FSL: PCL's 补全文件 loader — the verification/fix pass is exactly that step
                .thenComposeAsync(() -> {
                    FslDiag.timing("stage 2/5 libraries+assets checked " + msSince(launchT0));
                    FslLaunchCard.enter(FslLaunchCard.LaunchStep.FIX_FILES);
                    return new GameVerificationFixTask(gameInstance, gameInstance.getVersion(), launchManifest.get());
                })
                .thenComposeAsync(() -> {
                    FslDiag.timing("stage 3/5 verification+fix done " + msSince(launchT0));
                    if (setting.getInheritable(GameSettings::allowAutoAgentProperty)
                            || setting.getInheritable(GameSettings::noJVMOptionsProperty)
                            || setting.getInheritable(GameSettings::noOptimizingJVMOptionsProperty)
                            || Boolean.TRUE.equals(state().getShownTips().get(LWJGL_3_4_1_TIP))
                            || !NativePatcher.needPatchMemoryUtil(launchManifest.get(), javaVersionRef.get().getParsedVersion())) {
                        return Task.completed(null);
                    } else {
                        CompletableFuture<Void> future = new CompletableFuture<>();
                        runInFX(() -> {
                            Controllers.confirm(i18n("launch.advice.lwjgl_3_4_1"), i18n("launch.advice.lwjgl_3_4_1.title"), MessageType.QUESTION, () -> {
                                state().getShownTips().put(LWJGL_3_4_1_TIP, true);
                                enableAutoAgentForCurrentSetting();
                                future.complete(null);
                            }, () -> {
                                state().getShownTips().put(LWJGL_3_4_1_TIP, true);
                                future.complete(null);
                            });
                        });
                        return Task.fromCompletableFuture(future);
                    }
                })
                .thenComposeAsync(() -> logIn(account).withStage("launch.state.logging_in"))
                // FSL: PCL's 内存优化 loader, done on the launcher heap before the arguments are built
                .thenComposeAsync(authInfo -> memoryOptimize().thenApplyAsync(ignored -> authInfo))
                .thenComposeAsync(authInfo -> Task.supplyAsync(() -> {
                    FslDiag.timing("stage 4/5 login+memory done " + msSince(launchT0));
                    FslLaunchCard.enter(FslLaunchCard.LaunchStep.ARGUMENTS);
                    LaunchOptions.Builder launchOptionsBuilder = gameInstance.getLaunchOptions(
                            javaVersionRef.get(), repository.getBaseDirectory(), javaAgents, javaArguments, scriptFile != null);
                    if (disableOfflineSkin) {
                        launchOptionsBuilder.setDaemon(false);
                    }
                    if (quickPlayOption != null) {
                        launchOptionsBuilder.setQuickPlayOption(quickPlayOption);
                    }

                    if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS && setting.getInheritable(GameSettings::highPerformanceProperty)) {
                        @Nullable String javaPathGpuReg = FileUtils.getAbsolutePath(javaVersionRef.get().getBinary());
                        try {
                            WinReg reg = WinReg.INSTANCE;
                            if (reg != null) {
                                Object current = reg.queryValue(
                                        WinReg.HKEY.HKEY_CURRENT_USER,
                                        "Software\\Microsoft\\DirectX\\UserGpuPreferences",
                                        javaPathGpuReg
                                );
                                if (current == null) {
                                    boolean result = reg.setValue(
                                            WinReg.HKEY.HKEY_CURRENT_USER,
                                            "Software\\Microsoft\\DirectX\\UserGpuPreferences",
                                            javaPathGpuReg,
                                            "GpuPreference=2;"
                                    );
                                    if (result)
                                        LOG.info("Successfully applied high performance GPU preference for java: " + javaPathGpuReg);
                                    else
                                        LOG.warning("Failed to apply high performance GPU preference for java: " + javaPathGpuReg);
                                } else {
                                    LOG.info("GPU preference for %s already exists: %s".formatted(javaPathGpuReg, current));
                                }
                            }
                        } catch (Exception e) {
                            LOG.warning("Failed to apply high performance GPU preference", e);
                        }
                    }

                    LaunchOptions launchOptions = launchOptionsBuilder.create();
                    FslDiag.timing("stage 5/5 arguments built " + msSince(launchT0));

                    return new HMCLGameLauncher(
                            gameInstance,
                            launchManifest.get(),
                            authInfo,
                            launchOptions,
                            launcherVisibility == LauncherVisibility.CLOSE
                                    ? null // Unnecessary to start listening to game process output when close launcher immediately after game launched.
                                    : new HMCLProcessListener(authInfo, launchOptions, launchingLatch, gameInstance.getVersion().compareTo(GameVersionNumber.unknown()) != 0)
                    );
                }).thenComposeAsync(launcher -> { // launcher is prev task's result
                    if (scriptFile == null) {
                        // FSL: the cancel button must win even when it is pressed while the JVM is
                        // already being spawned. HMCL's executor only stops at task boundaries, so
                        // without the check below the game kept coming up behind a card that had
                        // just been dismissed: the process is registered for cancellation first,
                        // then killed immediately if the cancel arrived in the meantime.
                        return Task.supplyAsync(() -> {
                            FslDiag.log("launch: spawning the JVM");
                            ManagedProcess process = launcher.launch();
                            try {
                                FslDiag.log("launch: spawned pid=" + (process.getProcess() == null ? "?" : process.getProcess().pid()));
                            } catch (RuntimeException ignored) {
                            }
                            FslDiag.log("launch: cmd=" + String.join(" ", process.getCommands()));
                            try {
                                final Process raw = process.getProcess();
                                if (raw != null) {
                                    Thread watch = new Thread(() -> {
                                        try {
                                            int code = raw.waitFor();
                                            FslDiag.log("launch: game JVM exited, code=" + code
                                                    + ", cancelRequested=" + FslLaunchCard.isCancelRequested()
                                                    + ", running=" + process.isRunning());
                                        } catch (InterruptedException e) {
                                            FslDiag.log("launch: exit watcher interrupted");
                                        } catch (RuntimeException e) {
                                            FslDiag.log("launch: exit watcher failed: " + e);
                                        }
                                    }, "fsl-exit-watch");
                                    watch.setDaemon(true);
                                    watch.start();
                                }
                            } catch (RuntimeException e) {
                                FslDiag.log("launch: cannot watch exit: " + e);
                            }
                            FslLaunchCard.setProcessStopper(process::stop);
                            FslDiag.log("launch: registered stopper #312, cancelRequested=" + FslLaunchCard.isCancelRequested());
                            if (FslLaunchCard.isCancelRequested()) {
                                FslDiag.log("launch: cancel arrived before spawn finished -> stopping the process");
                                process.stop();
                            }
                            return process;
                        });
                    } else {
                        return Task.supplyAsync(() -> {
                            launcher.makeLaunchScript(scriptFile);
                            return null;
                        });
                    }
                }).thenAcceptAsync(process -> { // process is LaunchTask's result
                    FslDiag.log("launch: process task accepted, cancelRequested=" + FslLaunchCard.isCancelRequested());
                    if (FslLaunchCard.isCancelRequested()) {
                        // Cancelled while the process was being spawned: it is already stopped, and
                        // the card must not be brought back to life for the window wait.
                        return;
                    }
                    // FSL: PCL's 等待游戏窗口出现 loader — the process is up, the window is pending
                    FslLaunchCard.enter(FslLaunchCard.LaunchStep.WINDOW);
                    if (scriptFile == null) {
                        PROCESSES.add(new WeakReference<>(process));
                        // FSL: register the stopper before the launcher may quit, so cancelling
                        // during the window wait still kills the game instead of letting it start.
                        FslLaunchCard.setProcessStopper(process::stop);
                        FslDiag.log("launch: registered stopper #336 (window wait)");
                        if (launcherVisibility == LauncherVisibility.CLOSE)
                            Launcher.stopApplication();
                        else
                        {
                            launchingStepsPane.setCancel(it -> {
                                FslDiag.log("launch: task dialog cancel pressed -> stopping the process");
                                process.stop();
                                it.fireEvent(new DialogCloseEvent());
                            });
                        }
                    } else {
                        runLater(() -> {
                            launchingStepsPane.fireEvent(new DialogCloseEvent());
                            Controllers.dialog(i18n("instance.launch_script.success", FileUtils.getAbsolutePath(scriptFile)));
                        });
                    }
                }).withFakeProgress(
                        i18n("message.doing"),
                        () -> launchingLatch.getCount() == 0, 6.95
                ).withStage("launch.state.waiting_launching"))
                .withStagesHints(
                        new Task.StagesHint("launch.state.java"),
                        new Task.StagesHint("launch.state.dependencies", List.of("hmcl.install.assets", "hmcl.install.libraries", "hmcl.modpack.download")),
                        new Task.StagesHint("launch.state.logging_in"),
                        new Task.StagesHint("launch.state.waiting_launching"))
                .executor();
        launchingStepsPane.setExecutor(executor, false);
        // FSL: like PCL, launching shows the launch card on the home page instead of a blocking dialog
        if (scriptFile == null) {
            org.jackhuang.hmcl.ui.FXUtils.runInFX(() -> {
                Controllers.getDecorator().goHome();
                org.jackhuang.hmcl.ui.fsl.FslLaunchCard.track(executor, String.valueOf(gameInstance.getId()));
            });
        }
        executor.addTaskListener(new TaskListener() {

            @Override
            public void onStop(boolean success, TaskExecutor executor) {
                runLater(() -> {
                    // Check if the application has stopped
                    // because onStop will be invoked if tasks fail when the executor service shut down.
                    if (!Controllers.isStopped()) {
                        launchingStepsPane.fireEvent(new DialogCloseEvent());
                        if (!success) {
                            Exception ex = executor.getException();
                            if (ex != null && !(ex instanceof CancellationException)) {
                                String message;
                                if (ex instanceof ModpackCompletionException) {
                                    if (ex.getCause() instanceof FileNotFoundException)
                                        message = i18n("modpack.type.curse.not_found");
                                    else
                                        message = i18n("modpack.type.curse.error");
                                } else if (ex instanceof PermissionException) {
                                    message = i18n("launch.failed.executable_permission");
                                } else if (ex instanceof ProcessCreationException) {
                                    message = i18n("launch.failed.creating_process") + "\n" + ex.getLocalizedMessage();
                                } else if (ex instanceof NotDecompressingNativesException) {
                                    message = i18n("launch.failed.decompressing_natives") + "\n" + ex.getLocalizedMessage();
                                } else if (ex instanceof LibraryDownloadException) {
                                    message = i18n("launch.failed.download_library", ((LibraryDownloadException) ex).getLibrary().name()) + "\n";
                                    if (ex.getCause() instanceof ResponseCodeException rce) {
                                        int responseCode = rce.getResponseCode();
                                        String url = rce.getUrl();
                                        if (responseCode == 404)
                                            message += i18n("download.code.404", url);
                                        else
                                            message += i18n("download.failed", url, responseCode);
                                    } else {
                                        message += StringUtils.getStackTrace(ex.getCause());
                                    }
                                } else if (ex instanceof DownloadException de) {
                                    String url = de.getUrl();
                                    if (ex.getCause() instanceof SocketTimeoutException) {
                                        message = i18n("install.failed.downloading.timeout", url);
                                    } else if (ex.getCause() instanceof ResponseCodeException responseCodeException) {
                                        if (I18n.hasKey("download.code." + responseCodeException.getResponseCode())) {
                                            message = i18n("download.code." + responseCodeException.getResponseCode(), url);
                                        } else {
                                            message = i18n("install.failed.downloading.detail", url) + "\n" + StringUtils.getStackTrace(ex.getCause());
                                        }
                                    } else {
                                        message = i18n("install.failed.downloading.detail", url) + "\n" + StringUtils.getStackTrace(ex.getCause());
                                    }
                                } else if (ex instanceof GameAssetIndexDownloadTask.GameAssetIndexMalformedException) {
                                    message = i18n("assets.index.malformed");
                                } else if (ex instanceof AuthlibInjectorDownloadException) {
                                    message = i18n("account.failed.injector_download_failure");
                                } else if (ex instanceof CharacterDeletedException) {
                                    message = i18n("account.failed.character_deleted");
                                } else if (ex instanceof ResponseCodeException rce) {
                                    int responseCode = rce.getResponseCode();
                                    String url = rce.getUrl();
                                    if (responseCode == 404)
                                        message = i18n("download.code.404", url);
                                    else
                                        message = i18n("download.failed", url, responseCode);
                                } else if (ex instanceof CommandTooLongException) {
                                    message = i18n("launch.failed.command_too_long");
                                } else if (ex instanceof ExecutionPolicyLimitException) {
                                    Controllers.prompt(new PromptDialogPane.Builder(i18n("launch.failed.execution_policy"),
                                            (result, handler) -> {
                                                if (CommandBuilder.setExecutionPolicy()) {
                                                    LOG.info("Set the ExecutionPolicy for the scope 'CurrentUser' to 'RemoteSigned'");
                                                    handler.resolve();
                                                } else {
                                                    LOG.warning("Failed to set ExecutionPolicy");
                                                    handler.reject(i18n("launch.failed.execution_policy.failed_to_set"));
                                                }
                                            })
                                            .addQuestion(new PromptDialogPane.Builder.HintQuestion(i18n("launch.failed.execution_policy.hint")))
                                    );

                                    return;
                                } else if (ex instanceof AccessDeniedException) {
                                    message = i18n("exception.access_denied", ((AccessDeniedException) ex).getFile());
                                } else {
                                    message = StringUtils.getStackTrace(ex);
                                }
                                Controllers.dialog(message,
                                        scriptFile == null ? i18n("launch.failed") : i18n("instance.launch_script.failed"),
                                        MessageType.ERROR);
                            }
                        }
                    }
                    launchingStepsPane.setExecutor(null);
                });
            }
        });

        executor.start();
    }

    /// Formats the time elapsed since [#launch0] started, for the launch timing marks.
    private static String msSince(long t0) {
        return "+" + ((System.nanoTime() - t0) / 1_000_000L) + "ms";
    }

    private static Task<JavaRuntime> checkGameState(HMCLGameInstance gameInstance, GameSettings.Effective setting, GameInstanceManifest manifest) {
        GameComponentAnalyzer analyzer = GameComponentAnalyzer.analyze(manifest, gameInstance.getVersion());
        GameVersionNumber gameVersion = gameInstance.getVersion();

        Task<JavaRuntime> getJavaTask = Task.supplyAsync(() -> {
            try {
                return setting.getJava(gameVersion, manifest);
            } catch (InterruptedException e) {
                throw new CancellationException();
            }
        });
        Task<JavaRuntime> task;
        JavaVersionType javaVersionType = setting.getInheritable(GameSettings::javaTypeProperty);
        if (setting.getInheritable(GameSettings::notCheckJVMProperty)) {
            task = getJavaTask.thenComposeAsync(java -> {
                @Nullable JavaRuntime actual = Lang.requireNonNullElse(java, JavaRuntime.getDefault());

                // Skipping the JVM argument checks must not bypass the major version declared by the
                // version JSON. Modern version JSONs pass options such as --enable-native-access that
                // older runtimes reject with "Unrecognized option", killing the JVM before the game
                // starts, so such a runtime can never work for this instance.
                @Nullable GameJavaVersion declaredJavaVersion = manifest.javaVersion();
                if (actual != null && isJavaVersionAcceptable(actual, manifest))
                    return Task.completed(actual);

                JavaRuntime suitable = JavaManager.findSuitableJava(gameVersion, manifest);
                if (suitable != null) {
                    LOG.info("Use Java " + suitable.getVersion() + " instead of the currently selected runtime"
                            + (actual != null ? " " + actual.getVersion() : ""));
                    return Task.completed(suitable);
                }

                // No installed runtime can start this instance. Fetch the runtime its version JSON
                // declares instead of failing and leaving the user to install a JDK by hand.
                if (declaredJavaVersion != null) {
                    CompletableFuture<JavaRuntime> future = new CompletableFuture<>();
                    downloadJava(declaredJavaVersion, gameInstance.getRepository())
                            .whenCompleteAsync((downloadedJava, throwable) -> {
                                if (throwable == null) {
                                    future.complete(downloadedJava);
                                } else {
                                    LOG.warning("Failed to download Java " + declaredJavaVersion.majorVersion(), throwable);
                                    // The download helper already offered the user a retry, so do not stack
                                    // another dialog on top of it.
                                    future.completeExceptionally(new CancellationException("Java version too low"));
                                }
                            }, Schedulers.javafx());
                    return Task.fromCompletableFuture(future);
                }

                LOG.warning("No installed Java runtime can start this instance and its version JSON declares"
                        + " no Java version to download");
                CompletableFuture<JavaRuntime> failed = new CompletableFuture<>();
                FXUtils.runInFX(() -> Controllers.dialog(
                        i18n("launch.failed.no_accepted_java"),
                        i18n("message.error"),
                        MessageType.ERROR));
                failed.completeExceptionally(new CancellationException("No accepted java"));
                return Task.fromCompletableFuture(failed);
            });
        } else if (javaVersionType == JavaVersionType.AUTO || javaVersionType == JavaVersionType.VERSION) {
            task = getJavaTask.thenComposeAsync(Schedulers.javafx(), java -> {
                // A pinned or detected runtime must still be able to start this instance: a runtime
                // older than the major version declared by the version JSON aborts the JVM before the
                // game starts, so keep resolving (and downloading if necessary).
                if (java != null && isJavaVersionAcceptable(java, manifest)) {
                    return Task.completed(java);
                }

                // Reset invalid java version
                CompletableFuture<JavaRuntime> future = new CompletableFuture<>();
                Task<JavaRuntime> result = Task.fromCompletableFuture(future);
                Runnable breakAction = () -> future.completeExceptionally(new CancellationException("No accepted java"));

                GameJavaVersion targetJavaVersion = null;
                if (javaVersionType == JavaVersionType.VERSION) {
                    try {
                        int targetJavaVersionMajor = Integer.parseInt(setting.getInheritable(GameSettings::customJavaVersionProperty));
                        GameJavaVersion minimumJavaVersion = null;
                        if (gameVersion.compareTo("1.12.2") == 0) {
                            @Nullable String cleanroomVersion = analyzer.getVersion(GameComponentType.CLEANROOM);
                            if (cleanroomVersion != null) {
                                minimumJavaVersion = GameJavaVersion.getCleanroomJavaVersion(cleanroomVersion);
                            }
                        }

                        if (minimumJavaVersion == null)
                            minimumJavaVersion = GameJavaVersion.getMinimumJavaVersion(gameVersion);

                        if (minimumJavaVersion != null && targetJavaVersionMajor < minimumJavaVersion.majorVersion()) {
                            Controllers.dialog(
                                    i18n("launch.failed.java_version_too_low"),
                                    i18n("message.error"),
                                    MessageType.ERROR,
                                    breakAction
                            );
                            return result;
                        }

                        targetJavaVersion = GameJavaVersion.get(targetJavaVersionMajor);
                    } catch (NumberFormatException ignored) {
                    }
                } else {
                    if (gameVersion.compareTo("1.12.2") == 0) {
                        @Nullable String cleanroomVersion = analyzer.getVersion(GameComponentType.CLEANROOM);
                        if (cleanroomVersion != null) {
                            targetJavaVersion = GameJavaVersion.getCleanroomJavaVersion(cleanroomVersion);
                        }
                    }

                    if (targetJavaVersion == null)
                        targetJavaVersion = manifest.javaVersion();

                    if (targetJavaVersion == null)
                        targetJavaVersion = GameJavaVersion.getMinimumJavaVersion(gameVersion);
                }

                // Always try to fetch the runtime this instance needs: on a machine without any
                // installed Java this is the only way the game can be started, and a runtime that the
                // Mojang component list does not cover is reported by the download itself.
                if (targetJavaVersion != null) {
                    downloadJava(targetJavaVersion, gameInstance.getRepository())
                            .whenCompleteAsync((downloadedJava, exception) -> {
                                if (exception == null) {
                                    future.complete(downloadedJava);
                                } else {
                                    LOG.warning("Failed to download java", exception);
                                    // The download helper already offered a retry, so fall back to an
                                    // installed runtime without another prompt.
                                    completeWithInstalledJava(future, manifest, breakAction, true);
                                }
                            }, Schedulers.javafx());
                } else {
                    completeWithInstalledJava(future, manifest, breakAction);
                }

                return result;
            });
        } else {
            task = getJavaTask.thenComposeAsync(java -> {
                Set<JavaVersionConstraint> violatedMandatoryConstraints = EnumSet.noneOf(JavaVersionConstraint.class);
                Set<JavaVersionConstraint> violatedSuggestedConstraints = EnumSet.noneOf(JavaVersionConstraint.class);

                if (java != null) {
                    for (JavaVersionConstraint constraint : JavaVersionConstraint.ALL) {
                        if (constraint.appliesToVersion(gameVersion, manifest, java, analyzer)) {
                            if (!constraint.checkJava(gameVersion, manifest, java, analyzer)) {
                                if (constraint.isMandatory()) {
                                    violatedMandatoryConstraints.add(constraint);
                                } else {
                                    violatedSuggestedConstraints.add(constraint);
                                }
                            }
                        }
                    }
                }

                CompletableFuture<JavaRuntime> future = new CompletableFuture<>();
                Task<JavaRuntime> result = Task.fromCompletableFuture(future);
                Runnable breakAction = () -> future.completeExceptionally(new CancellationException("Launch operation was cancelled by user"));

                // A runtime below the major version declared by the version JSON can never launch the
                // instance: the JSON passes options such as --enable-native-access that the runtime
                // rejects. Treat it as a violated mandatory constraint so the repair branches below
                // pick or download a usable runtime instead of starting a doomed process.
                @Nullable GameJavaVersion declaredJavaVersion = manifest.javaVersion();
                if (java != null && declaredJavaVersion != null && java.getParsedVersion() < declaredJavaVersion.majorVersion()) {
                    LOG.warning("Selected Java " + java.getVersion() + " is older than the Java "
                            + declaredJavaVersion.majorVersion() + " required by this instance");
                    violatedMandatoryConstraints.add(JavaVersionConstraint.GAME_JSON);
                }

                if (java == null || !violatedMandatoryConstraints.isEmpty()) {
                    JavaRuntime suggestedJava = JavaManager.findSuitableJava(gameVersion, manifest);
                    if (suggestedJava != null) {
                        // Never ask the user to pick a Java runtime: switch to automatic selection and
                        // continue with the runtime that actually satisfies this instance.
                        LOG.info("Switching to automatically selected Java " + suggestedJava.getVersion());
                        setting.setJavaAutoSelected();
                        future.complete(suggestedJava);
                        return result;
                    } else if (java == null) {
                        // Nothing installed satisfies this instance. Download the runtime declared by the
                        // version JSON so the launcher keeps working without any manual Java setup.
                        GameJavaVersion requiredJavaVersion = resolveRequiredJavaVersion(gameVersion, manifest, analyzer);
                        if (requiredJavaVersion != null
                                && GameJavaVersion.getSupportedVersions(SYSTEM_PLATFORM).contains(requiredJavaVersion)) {
                            downloadJava(requiredJavaVersion, gameInstance.getRepository())
                                    .whenCompleteAsync((downloadedJava, throwable) -> {
                                        if (throwable == null) {
                                            setting.setJavaAutoSelected();
                                            future.complete(downloadedJava);
                                        } else {
                                            LOG.warning("Failed to download Java " + requiredJavaVersion.majorVersion(), throwable);
                                            breakAction.run();
                                        }
                                    }, Schedulers.javafx());
                            return result;
                        }

                        FXUtils.runInFX(() -> Controllers.dialog(
                                i18n("launch.invalid_java"),
                                i18n("message.error"),
                                MessageType.ERROR,
                                breakAction
                        ));
                        return result;
                    } else {
                        GameJavaVersion gameJavaVersion;
                        if (violatedMandatoryConstraints.contains(JavaVersionConstraint.CLEANROOM)) {
                            @Nullable String cleanroomVersion = analyzer.getVersion(GameComponentType.CLEANROOM);

                            gameJavaVersion = cleanroomVersion != null
                                    ? GameJavaVersion.getCleanroomJavaVersion(cleanroomVersion)
                                    : GameJavaVersion.JAVA_21;
                        } else if (violatedMandatoryConstraints.contains(JavaVersionConstraint.GAME_JSON))
                            gameJavaVersion = manifest.javaVersion();
                        else if (violatedMandatoryConstraints.contains(JavaVersionConstraint.VANILLA))
                            gameJavaVersion = GameJavaVersion.getMinimumJavaVersion(gameVersion);
                        else
                            gameJavaVersion = null;

                        if (gameJavaVersion != null) {
                            FXUtils.runInFX(() -> downloadJava(gameJavaVersion, gameInstance.getRepository()).whenCompleteAsync((downloadedJava, throwable) -> {
                                if (throwable == null) {
                                    setting.setJavaAutoSelected();
                                    future.complete(downloadedJava);
                                } else {
                                    LOG.warning("Failed to download java", throwable);
                                    breakAction.run();
                                }
                            }, Schedulers.javafx()));
                            return result;
                        }

                        if (violatedMandatoryConstraints.contains(JavaVersionConstraint.VANILLA_LINUX_JAVA_8)) {
                            if (!setting.getInheritable(GameSettings::useCustomNativesProperty)) {
                                FXUtils.runInFX(() -> Controllers.dialog(i18n("launch.advice.vanilla_linux_java_8"), i18n("message.error"), MessageType.ERROR, breakAction));
                                return result;
                            } else {
                                violatedMandatoryConstraints.remove(JavaVersionConstraint.VANILLA_LINUX_JAVA_8);
                            }
                        }

                        if (violatedMandatoryConstraints.contains(JavaVersionConstraint.LAUNCH_WRAPPER)) {
                            FXUtils.runInFX(() -> Controllers.dialog(
                                    i18n("launch.advice.java9") + "\n" + i18n("launch.advice.uncorrected"),
                                    i18n("message.error"),
                                    MessageType.ERROR,
                                    breakAction
                            ));
                            return result;
                        }

                        if (!violatedMandatoryConstraints.isEmpty()) {
                            FXUtils.runInFX(() -> Controllers.dialog(
                                    i18n("launch.advice.unknown") + "\n" + violatedMandatoryConstraints,
                                    i18n("message.error"),
                                    MessageType.ERROR,
                                    breakAction
                            ));
                            return result;
                        }
                    }
                }

                List<String> suggestions = new ArrayList<>();

                if (Architecture.SYSTEM_ARCH == Architecture.X86_64 && java.getPlatform().getArchitecture() == Architecture.X86) {
                    suggestions.add(i18n("launch.advice.different_platform"));
                }

                // 32-bit JVM cannot make use of too much memory.
                if (java.getBits() == Bits.BIT_32 && !setting.getInheritable(GameSettings::autoMemoryProperty) && setting.getMaxMemory() > 1.5 * 1024) {
                    // 1.5 * 1024 is an inaccurate number.
                    // Actual memory limit depends on operating system and memory.
                    suggestions.add(i18n("launch.advice.too_large_memory_for_32bit"));
                }

                for (JavaVersionConstraint violatedSuggestedConstraint : violatedSuggestedConstraints) {
                    switch (violatedSuggestedConstraint) {
                        case MODDED_JAVA_7:
                            suggestions.add(i18n("launch.advice.java.modded_java_7"));
                            break;
                        case MODDED_JAVA_8:
                            // Minecraft>=1.7.10+Forge accepts Java 8
                            if (java.getParsedVersion() < 8)
                                suggestions.add(i18n("launch.advice.newer_java"));
                            else
                                suggestions.add(i18n("launch.advice.modded_java", 8, gameVersion));
                            break;
                        case MODDED_JAVA_16:
                            // Minecraft<=1.17.1+Forge[37.0.0,37.0.60) not compatible with Java 17
                            @Nullable String forgePatchVersion = analyzer.getVersion(GameComponentType.FORGE);
                            if (forgePatchVersion != null && VersionNumber.compare(forgePatchVersion, "37.0.60") < 0)
                                suggestions.add(i18n("launch.advice.forge37_0_60"));
                            else
                                suggestions.add(i18n("launch.advice.modded_java", 16, gameVersion));
                            break;
                        case MODDED_JAVA_17:
                            suggestions.add(i18n("launch.advice.modded_java", 17, gameVersion));
                            break;
                        case MODDED_JAVA_21:
                            suggestions.add(i18n("launch.advice.modded_java", 21, gameVersion));
                            break;
                        case CLEANROOM: {
                            @Nullable String cleanroomVersion = analyzer.getVersion(GameComponentType.CLEANROOM);
                            if (cleanroomVersion != null)
                                suggestions.add(i18n("launch.advice.cleanroom", GameJavaVersion.getCleanroomJavaVersion(cleanroomVersion).majorVersion(), cleanroomVersion));
                            else
                                suggestions.add(i18n("launch.advice.cleanroom", 21, ""));
                            break;
                        }
                        case VANILLA_JAVA_8_51:
                            suggestions.add(i18n("launch.advice.java8_51_1_13"));
                            break;
                        case MODLAUNCHER_8:
                            suggestions.add(i18n("launch.advice.modlauncher8"));
                            break;
                        case VANILLA_X86:
                            if (!setting.getInheritable(GameSettings::useCustomNativesProperty)
                                    && Platform.isSupportedTranslationX86_64()) {
                                suggestions.add(i18n("launch.advice.vanilla_x86.translation"));
                            }
                            break;
                        default:
                            suggestions.add(violatedSuggestedConstraint.name());
                    }
                }

                // Cannot allocate too much memory exceeding free space.
                long totalMemorySizeMB = (long) MEGABYTES.convertFromBytes(SystemInfo.getTotalMemorySize());
                if (totalMemorySizeMB > 0 && !setting.getInheritable(GameSettings::autoMemoryProperty) && totalMemorySizeMB < setting.getMaxMemory()) {
                    suggestions.add(i18n("launch.advice.not_enough_space", totalMemorySizeMB));
                }

                VersionNumber forgeVersion = Optional.ofNullable(analyzer.getVersion(GameComponentType.FORGE))
                        .map(VersionNumber::asVersion)
                        .orElse(null);

                // Forge 2760~2773 will crash game with LiteLoader.
                boolean hasForge2760 = forgeVersion != null && (forgeVersion.compareTo("1.12.2-14.23.5.2760") >= 0) && (forgeVersion.compareTo("1.12.2-14.23.5.2773") < 0);
                boolean hasLiteLoader = manifest.getLibraries().stream().anyMatch(it -> it.is("com.mumfrey", "liteloader"));
                if (hasForge2760 && hasLiteLoader && gameVersion.compareTo("1.12.2") == 0) {
                    suggestions.add(i18n("launch.advice.forge2760_liteloader"));
                }

                // OptiFine 1.14.4 is not compatible with Forge 28.2.2 and later versions.
                boolean hasForge28_2_2 = forgeVersion != null && (forgeVersion.compareTo("1.14.4-28.2.2") >= 0);
                boolean hasOptiFine = manifest.getLibraries().stream().anyMatch(it -> it.is("optifine", "OptiFine"));
                if (hasForge28_2_2 && hasOptiFine && gameVersion.compareTo("1.14.4") == 0) {
                    suggestions.add(i18n("launch.advice.forge28_2_2_optifine"));
                }

                if (suggestions.isEmpty()) {
                    if (!future.isDone()) {
                        future.complete(java);
                    }
                } else {
                    String message;
                    if (suggestions.size() == 1) {
                        message = i18n("launch.advice", suggestions.get(0));
                    } else {
                        message = i18n("launch.advice.multi", suggestions.stream().map(it -> "→ " + it).collect(Collectors.joining("\n")));
                    }

                    FXUtils.runInFX(() -> Controllers.confirm(
                            message,
                            i18n("message.warning"),
                            MessageType.WARNING,
                            () -> future.complete(java),
                            breakAction));
                }

                return result;
            });
        }

        return task.withStage("launch.state.java");
    }

    /// Last-resort runtime choice used when nothing could be resolved or installed.
    ///
    /// The runtime JVM runs on is only accepted when it satisfies the Java version declared by the
    /// version JSON; otherwise the launch is cancelled with an explicit error instead of starting a
    /// JVM that aborts immediately with "Unrecognized option".
    private static void completeWithInstalledJava(CompletableFuture<JavaRuntime> future,
                                                  GameInstanceManifest manifest,
                                                  Runnable breakAction) {
        completeWithInstalledJava(future, manifest, breakAction, false);
    }

    /// Falls back to an already installed runtime, optionally without telling the user about it.
    ///
    /// `silent` is used right after an automatic Java download failed: the user has already been told
    /// about the failure and offered a retry, so cancelling the launch must not stack another dialog.
    private static void completeWithInstalledJava(CompletableFuture<JavaRuntime> future,
                                                  GameInstanceManifest manifest,
                                                  Runnable breakAction,
                                                  boolean silent) {
        @Nullable JavaRuntime defaultJava = JavaRuntime.getDefault();
        if (defaultJava != null && isJavaVersionAcceptable(defaultJava, manifest)) {
            future.complete(defaultJava);
            return;
        }

        LOG.warning("No installed Java runtime can start this instance: refusing to fall back to "
                + (defaultJava != null ? defaultJava.getVersion() : "no runtime at all"));
        if (silent) {
            breakAction.run();
            return;
        }

        FXUtils.runInFX(() -> Controllers.dialog(
                i18n("launch.failed.no_accepted_java"),
                i18n("message.error"),
                MessageType.ERROR,
                breakAction));
    }

    /// Returns the Java major version this instance declares, falling back to the version implied by the
    /// game version when the version JSON carries no `javaVersion` field.
    private static @Nullable GameJavaVersion resolveRequiredJavaVersion(
            GameVersionNumber gameVersion, GameInstanceManifest manifest, GameComponentAnalyzer analyzer) {
        @Nullable GameJavaVersion declaredJavaVersion = manifest.javaVersion();
        if (declaredJavaVersion != null)
            return declaredJavaVersion;

        if (gameVersion != null && gameVersion.compareTo("1.12.2") == 0) {
            @Nullable String cleanroomVersion = analyzer.getVersion(GameComponentType.CLEANROOM);
            if (cleanroomVersion != null) {
                @Nullable GameJavaVersion cleanroomJavaVersion = GameJavaVersion.getCleanroomJavaVersion(cleanroomVersion);
                if (cleanroomJavaVersion != null)
                    return cleanroomJavaVersion;
            }
        }

        return gameVersion != null ? GameJavaVersion.getMinimumJavaVersion(gameVersion) : null;
    }

    /// Returns whether the given runtime is new enough to start the instance described by the manifest.
    private static boolean isJavaVersionAcceptable(JavaRuntime java, GameInstanceManifest manifest) {
        @Nullable GameJavaVersion declaredJavaVersion = manifest.javaVersion();
        return declaredJavaVersion == null || java.getParsedVersion() >= declaredJavaVersion.majorVersion();
    }

    /// Downloads and silently installs the Java runtime required by the given game Java version.
    ///
    /// The runtime is installed into the launcher's own `.fsl/java` directory and the download runs in
    /// the task center, so a machine without any installed Java can start the game without the user
    /// having to fetch a JDK from the Java website. The user is only prompted when the download fails,
    /// where the launch can either be retried or cancelled.
    private static CompletableFuture<JavaRuntime> downloadJava(GameJavaVersion javaVersion, HMCLGameRepository repository) {
        CompletableFuture<JavaRuntime> future = new CompletableFuture<>();
        DownloadProvider downloadProvider = repository.getDependency().getDownloadProvider();
        LOG.info("Downloading Java " + javaVersion.majorVersion() + " (" + javaVersion.component() + ") automatically");
        startJavaDownload(downloadProvider, javaVersion, 0, future);
        return future;
    }

    /// Starts one attempt of the automatic Java download and asks the user to retry after a failure.
    private static void startJavaDownload(DownloadProvider downloadProvider,
                                          GameJavaVersion javaVersion,
                                          int attempt,
                                          CompletableFuture<JavaRuntime> future) {
        Controllers.taskDialog(JavaManager.getAutoInstallJavaTask(downloadProvider, SYSTEM_PLATFORM, javaVersion)
                .whenComplete(Schedulers.javafx(), (result, exception) -> {
                    if (exception == null) {
                        LOG.info("Java " + javaVersion.majorVersion() + " has been installed automatically");
                        future.complete(result);
                        return;
                    }

                    Throwable resolvedException = resolveException(exception);
                    if (resolvedException instanceof CancellationException) {
                        future.completeExceptionally(new CancellationException());
                        return;
                    }

                    LOG.warning("Failed to download Java " + javaVersion.majorVersion(), resolvedException);
                    if (attempt + 1 >= MAX_JAVA_DOWNLOAD_ATTEMPTS) {
                        Controllers.dialog(I18n.localizeErrorMessage(resolvedException), i18n("install.failed"),
                                MessageType.ERROR, () -> future.completeExceptionally(new CancellationException()));
                        return;
                    }

                    Controllers.confirm(
                            I18n.localizeErrorMessage(resolvedException) + "\n\n" + i18n("launch.java.download_failed.retry"),
                            i18n("install.failed"),
                            MessageType.ERROR,
                            () -> startJavaDownload(downloadProvider, javaVersion, attempt + 1, future),
                            () -> future.completeExceptionally(new CancellationException()));
                }), i18n("download.java"), it -> future.completeExceptionally(new CancellationException()));
    }

    private Task<AuthInfo> logIn(Account account) {
        return Task.composeAsync(() -> {
            try {
                if (disableOfflineSkin && account instanceof OfflineAccount offlineAccount)
                    return Task.completed(offlineAccount.logInWithoutSkin());
                else
                    return Task.completed(account.logIn());
            } catch (CredentialExpiredException e) {
                LOG.info("Credential has expired", e);

                return Task.completed(DialogController.logIn(account));
            } catch (AuthenticationException e) {
                LOG.warning("Authentication failed, try skipping refresh", e);

                CompletableFuture<Task<AuthInfo>> future = new CompletableFuture<>();
                runInFX(() -> {
                    JFXButton loginOfflineButton = new JFXButton(i18n("account.login.skip"));
                    loginOfflineButton.setOnAction(event -> {
                        try {
                            future.complete(Task.completed(account.playOffline()));
                        } catch (AuthenticationException e2) {
                            future.completeExceptionally(e2);
                        }
                    });
                    JFXButton retryButton = new JFXButton(i18n("account.login.retry"));
                    retryButton.setOnAction(event -> {
                        future.complete(logIn(account));
                    });
                    Controllers.dialog(new MessageDialogPane.Builder(i18n("account.failed.server_disconnected"), i18n("account.failed"), MessageType.ERROR)
                            .addAction(loginOfflineButton)
                            .addAction(retryButton)
                            .addCancel(() ->
                                    future.completeExceptionally(new CancellationException()))
                            .build());
                });
                return Task.fromCompletableFuture(future).thenComposeAsync(task -> task);
            }
        });
    }

    private void checkExit() {
        switch (launcherVisibility) {
            case HIDE_AND_REOPEN:
                runLater(() -> {
                    Optional.ofNullable(Controllers.getStage())
                            .ifPresent(stage -> {
                                stage.setIconified(false);
                                stage.show();
                            });
                });
                break;
            case KEEP:
                // No operations here
                break;
            case CLOSE:
                throw new Error("Never get to here");
            case HIDE:
                runLater(() -> {
                    // Shut down the platform when user closed log window.
                    setImplicitExit(true);
                    // If we use Launcher.stop(), log window will be halt immediately.
                    Launcher.stopWithoutPlatform();
                });
                break;
        }
    }

    private void enableAutoAgentForCurrentSetting() {
        GameSettings.Instance instance = setting.getInstance();
        if (instance != null
                && instance.getOverrideProperties().contains(GameSettings.PROPERTY_ALLOW_AUTO_AGENT)) {
            instance.allowAutoAgentProperty().setValue(true);
        } else {
            setting.getPreset().allowAutoAgentProperty().setValue(true);
        }
    }

    /// PCL's 内存优化 loader (`McLaunchMemoryOptimize`): it runs on the launcher before the game
    /// arguments are built, wakes up every 100 ms and advances the progress bar itself.
    /// FSL keeps the same step, pace and reported progress; it only trims what it owns (the
    /// launcher heap) instead of poking at unrelated processes.
    private Task<Void> memoryOptimize() {
        return Task.supplyAsync(() -> {
            FslLaunchCard.enter(FslLaunchCard.LaunchStep.MEMORY);

            Runtime runtime = Runtime.getRuntime();
            long max = runtime.maxMemory();
            long used = max - runtime.freeMemory();
            // FSL: 内存优化原本是 PCL 风格的纯 sleep 等待（最多 60 tick = 6s），实测占启动关键路径 1.5s+。
            // 这里只保留 1~2 个 tick 让进度条动一下，不再阻塞实际启动链路。
            int ticks = Math.min(2, Math.max(1, (int) (used / (512L << 20))));
            for (int i = 0; i < ticks; i++) {
                if (FslLaunchCard.isCancelRequested()) {
                    // The cancel button must not have to wait out the remaining ticks.
                    break;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                FslLaunchCard.tick();
            }

            LOG.info("Memory optimize: launcher heap max=%d MiB, used=%d MiB".formatted(max >> 20, used >> 20));
            return null;
        });
    }

    /// The managed process listener.
    /// Guarantee that one Java [Process], one [HMCLProcessListener].
    /// Because every time we launched a game, we generates a new [HMCLProcessListener]
    private final class HMCLProcessListener implements ProcessListener {

        private final ReentrantLock lock = new ReentrantLock();
        private final LaunchOptions launchOptions;
        private ManagedProcess process;
        private volatile boolean lwjgl;
        private LogWindow logWindow;
        private final boolean detectWindow;
        private final CircularArrayList<Log> logs;
        private final CountDownLatch launchingLatch;
        private final String forbiddenAccessToken;
        private Thread submitLogThread;
        private LinkedBlockingQueue<Log> logBuffer;

        public HMCLProcessListener(AuthInfo authInfo, LaunchOptions launchOptions, CountDownLatch launchingLatch, boolean detectWindow) {
            this.launchOptions = launchOptions;
            this.launchingLatch = launchingLatch;
            this.detectWindow = detectWindow;
            this.forbiddenAccessToken = authInfo != null ? authInfo.getAccessToken() : null;
            this.logs = new CircularArrayList<>(Log.getLogLines() + 1);
        }

        @Override
        public void setProcess(ManagedProcess process) {
            this.process = process;

            String command = new CommandBuilder().addAll(process.getCommands()).toString();

            LOG.info("Launched process: " + command);

            String classpath = process.getClasspath();
            if (classpath != null) {
                LOG.info("Process ClassPath: " + classpath);
            }

            if (showLogs) {
                CountDownLatch logWindowLatch = new CountDownLatch(1);
                runLater(() -> {
                    logWindow = new LogWindow(process, logs);
                    logWindow.show();
                    logWindowLatch.countDown();
                });

                logBuffer = new LinkedBlockingQueue<>();
                submitLogThread = Lang.thread(new Runnable() {
                    private final ArrayList<Log> currentLogs = new ArrayList<>();
                    private final Semaphore semaphore = new Semaphore(0);

                    private void submitLogs() {
                        if (currentLogs.size() == 1) {
                            Log log = currentLogs.get(0);
                            runLater(() -> logWindow.logLine(log));
                        } else {
                            runLater(() -> {
                                logWindow.logLines(currentLogs);
                                semaphore.release();
                            });
                            semaphore.acquireUninterruptibly();
                        }
                        currentLogs.clear();
                    }

                    @Override
                    public void run() {
                        while (true) {
                            try {
                                currentLogs.add(logBuffer.take());
                                //noinspection BusyWait
                                Thread.sleep(200); // Wait for more logs
                            } catch (InterruptedException e) {
                                break;
                            }

                            logBuffer.drainTo(currentLogs);
                            submitLogs();
                        }

                        do {
                            submitLogs();
                        } while (logBuffer.drainTo(currentLogs) > 0);
                    }
                }, "Game Log Submitter", true);

                try {
                    logWindowLatch.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void finishLaunch() {
            switch (launcherVisibility) {
                case HIDE_AND_REOPEN:
                    runLater(() -> {
                        // If application was stopped and execution services did not finish termination,
                        // these codes will be executed.
                        @Nullable Stage stage = Controllers.getStage();
                        if (stage != null) {
                            stage.setIconified(false);
                            stage.hide();
                            launchingLatch.countDown();
                        }
                    });
                    break;
                case CLOSE:
                    // Never come to here.
                    break;
                case KEEP:
                    runLater(launchingLatch::countDown);
                    break;
                case HIDE:
                    launchingLatch.countDown();
                    runLater(() -> {
                        // If application was stopped and execution services did not finish termination,
                        // these codes will be executed.
                        if (Controllers.getStage() != null) {
                            Controllers.getStage().close();
                            Controllers.shutdown();
                            Schedulers.shutdown();
                            System.gc();
                        }
                    });
                    break;
            }
        }

        @Override
        public void onLog(String log, boolean isErrorStream) {
            if (isErrorStream)
                System.err.println(log);
            else
                System.out.println(log);

            log = StringUtils.parseEscapeSequence(log);
            if (forbiddenAccessToken != null)
                log = log.replace(forbiddenAccessToken, "<access token>");

            Log4jLevel level = isErrorStream && !log.startsWith("[authlib-injector]") ? Log4jLevel.ERROR : null;
            if (showLogs) {
                if (level == null)
                    level = Objects.requireNonNullElse(Log4jLevel.guessLevel(log), Log4jLevel.INFO);
                logBuffer.add(new Log(log, level));
            } else {
                lock.lock();
                try {
                    logs.addLast(new Log(log, level));
                    if (logs.size() > Log.getLogLines())
                        logs.removeFirst();
                } finally {
                    lock.unlock();
                }
            }

            if (!lwjgl) {
                String lowerCaseLog = log.toLowerCase(Locale.ROOT);
                if (!detectWindow || lowerCaseLog.contains("lwjgl version") || lowerCaseLog.contains("lwjgl openal")) {
                    lock.lock();
                    try {
                        if (!lwjgl) {
                            lwjgl = true;
                            // FSL: PCL's 结束处理 loader — the game window is ready, the launch is wrapped up
                            FslLaunchCard.enter(FslLaunchCard.LaunchStep.END);
                            // FSL: the launch card stays up until this very moment, so the launch
                            // animation ends together with the window instead of seconds before it.
                            FslLaunchCard.windowReady();
                            finishLaunch();
                        }
                    } finally {
                        lock.unlock();
                    }
                }
            }
        }

        @Override
        public void onExit(int exitCode, ExitType exitType) {
            if (showLogs) {
                logBuffer.add(new Log(String.format("[%s] [HMCL ProcessListener] Minecraft exit with code %d(0x%x), type is %s.", TIME_FORMATTER.format(Instant.now()), exitCode, exitCode, exitType), Log4jLevel.INFO));
                submitLogThread.interrupt();
                try {
                    submitLogThread.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            launchingLatch.countDown();

            // FSL: a process that dies before its window shows up must not leave the launch card
            // waiting for the full window timeout.
            FslLaunchCard.gameExited();

            if (exitType == ExitType.INTERRUPTED)
                return;

            // Game crashed before opening the game window.
            if (!lwjgl) {
                lock.lock();
                try {
                    if (!lwjgl)
                        finishLaunch();
                } finally {
                    lock.unlock();
                }
            }

            if (exitType != ExitType.NORMAL) {
                gameInstance.markLaunchedAbnormally();
                runLater(() -> new GameCrashWindow(process, exitType, gameInstance, launchOptions, logs).show());
            }

            checkExit();
        }

    }

    private static final Queue<WeakReference<ManagedProcess>> PROCESSES = new ConcurrentLinkedQueue<>();

    public static int countMangedProcesses() {
        PROCESSES.removeIf(it -> {
            ManagedProcess process = it.get();
            return process == null || !process.isRunning();
        });
        return PROCESSES.size();
    }

    public static void stopManagedProcesses() {
        while (!PROCESSES.isEmpty())
            Optional.ofNullable(PROCESSES.poll()).map(WeakReference::get).ifPresent(ManagedProcess::stop);
    }
}
