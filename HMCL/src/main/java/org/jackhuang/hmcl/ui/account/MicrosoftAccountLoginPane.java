/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2026  huangyuhui <huanghongxun2008@126.com> and contributors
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
package org.jackhuang.hmcl.ui.account;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXDialogLayout;
import com.jfoenix.controls.JFXProgressBar;
import com.jfoenix.controls.JFXSpinner;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.css.PseudoClass;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.*;
import javafx.util.Duration;
import org.jackhuang.hmcl.auth.Account;
import org.jackhuang.hmcl.auth.AuthInfo;
import org.jackhuang.hmcl.auth.AuthenticationException;
import org.jackhuang.hmcl.auth.OAuth;
import org.jackhuang.hmcl.auth.microsoft.MicrosoftAccount;
import org.jackhuang.hmcl.auth.yggdrasil.YggdrasilService;
import org.jackhuang.hmcl.game.NativeClientOAuthSession;
import org.jackhuang.hmcl.setting.Accounts;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.WeakListenerHolder;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.upgrade.IntegrityChecker;
import org.jackhuang.hmcl.util.FslWebComponent;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class MicrosoftAccountLoginPane extends JFXDialogLayout implements DialogAware {
    private final Account accountToRelogin;
    private final Consumer<AuthInfo> loginCallback;
    private final Runnable cancelCallback;

    @SuppressWarnings("FieldCanBeLocal")
    private final WeakListenerHolder holder = new WeakListenerHolder();

    private final ObjectProperty<Step> step = new SimpleObjectProperty<>();

    private TaskExecutor browserTaskExecutor;

    /// FSL: the login method picked with the radio buttons, or `null` when nothing is picked yet.
    private @Nullable LoginMethod selectedMethod;

    /// FSL: the two ways a Microsoft login can run.
    private enum LoginMethod {
        EMBEDDED,
        BROWSER
    }

    // FSL: plain, border-less buttons (the tips "back" button and the browser "log in again" one)
    private static final String PLAIN_BUTTON_STYLE_CLASS = "fsl-plain-button";

    /// FSL: the plain texts of this dialog (radio buttons, inline links) are drawn in the bright
    /// foreground instead of the dimmed one the theme would give them.
    private static final String BRIGHT_TEXT_STYLE = "-fx-text-fill: #F3F0FF;";

    // FSL: a JavaFX hyperlink keeps a 0.25em padding on its left, which pushed the link row
    // about 9px to the right of the dialog title. Dropping it lines the row up with the
    // texts above, which start right at the content edge.
    private static final String LINK_FLUSH_STYLE = "-fx-padding: 0 0.25em 0 0;";

    private final JFXButton btnLogin;
    private final SpinnerPane loginButtonSpinner;
    private final JFXButton btnCancel;

    // FSL: the verification block of one sign-in run is built once and updated in place for every
    // stage. Rebuilding it per stage creates a fresh spinner, whose skin starts a brand new
    // animation from angle zero - that is what made the circle flicker and jump back to the start.
    private @Nullable VBox verifyingContainer;
    private @Nullable Label verifyingTitle;
    private @Nullable Label verifyingStageLabel;
    private @Nullable JFXProgressBar verifyingProgress;

    /// FSL: holds the short delay that keeps the last stage on screen before the pane closes, so
    /// that the running animation is not collected before it fires.
    private @Nullable PauseTransition completionDelay;

    public MicrosoftAccountLoginPane() {
        this(false);
    }

    public MicrosoftAccountLoginPane(boolean bodyonly) {
        this(null, null, null, bodyonly);
    }

    public MicrosoftAccountLoginPane(Account account, Consumer<AuthInfo> callback, Runnable onCancel, boolean bodyonly) {
        this.accountToRelogin = account;
        this.loginCallback = callback;
        this.cancelCallback = onCancel;

        getStyleClass().add("microsoft-login-dialog");
        if (bodyonly) {
            this.pseudoClassStateChanged(PseudoClass.getPseudoClass("bodyonly"), true);
        } else {
            Label heading = new Label(accountToRelogin != null ? i18n("account.login.refresh") : i18n("account.create.microsoft"));
            heading.getStyleClass().add("header-label");
            setHeading(heading);
        }

        this.setMaxWidth(650);

        onEscPressed(this, this::onCancel);

        btnLogin = new JFXButton(i18n("account.login"));
        btnLogin.getStyleClass().add("dialog-accept");

        loginButtonSpinner = new SpinnerPane();
        loginButtonSpinner.getStyleClass().add("small-spinner-pane");
        loginButtonSpinner.setContent(btnLogin);

        btnCancel = new JFXButton(i18n("button.cancel"));
        btnCancel.getStyleClass().add("dialog-cancel");
        btnCancel.setOnAction(e -> onCancel());

        setActions(loginButtonSpinner, btnCancel);

        holder.registerWeak(Accounts.OAUTH_CALLBACK.onOpenBrowserAuthorizationCode, event -> Platform.runLater(() -> {
            if (step.get() instanceof Step.StartAuthorizationCodeLogin)
                step.set(new Step.WaitForOpenBrowser(event.getUrl()));
        }));

        // FSL: after the user signs in, show which verification step is running
        holder.registerWeak(Accounts.OAUTH_CALLBACK.onLoginStage, event -> Platform.runLater(() -> {
            Step current = step.get();
            if (current instanceof Step.WaitForOpenBrowser
                    || current instanceof Step.Verifying) {
                step.set(new Step.Verifying(event.getStage()));
            }
        }));

        this.step.set(Accounts.OAUTH_CALLBACK.getClientId().isEmpty()
                ? new Step.Init()
                : new Step.ChooseLoginMethod());
        FXUtils.onChangeAndOperate(step, this::onStep);
    }

    private void onStep(Step currentStep) {
        // FSL: only the "choose login method" step needs the bottom login button disabled.
        btnLogin.setDisable(false);
        // FSL: the tips page turns the bottom button into "back", so reset it on every step change
        btnLogin.setText(i18n("account.login"));
        btnLogin.getStyleClass().remove(PLAIN_BUTTON_STYLE_CLASS);
        // FSL: the failure page detaches the login button from the spinner, restore it here
        loginButtonSpinner.setContent(btnLogin);

        // FSL: while the account is being verified there is nothing to click but "cancel", so the
        // bottom row drops the login button (and its spinning circle) instead of showing a dead one
        if (currentStep instanceof Step.Verifying) {
            setActions(btnCancel);
        } else {
            setActions(loginButtonSpinner, btnCancel);
        }

        // FSL: while the account is being verified the stage changes several times in a row. Keep the
        // block that is already on screen and only refresh its texts and progress bar, so the spinner
        // keeps turning smoothly instead of starting over from the top on every stage.
        if (currentStep instanceof Step.Verifying verifying && verifyingContainer != null) {
            updateVerifying(verifying);
            return;
        }

        // FSL: any other step starts a new sign-in run, so the cached verification block is dropped
        verifyingContainer = null;
        verifyingTitle = null;
        verifyingStageLabel = null;
        verifyingProgress = null;

        VBox rootContainer = new VBox(10);
        setBody(rootContainer);
        rootContainer.setAlignment(Pos.TOP_CENTER);

        StackPane warningPane = new StackPane();

        if (!IntegrityChecker.isOfficial()) {
            var unofficialHintPane = new HintPane(MessageDialogPane.MessageType.WARNING);
            unofficialHintPane.setSegment(i18n("unofficial.hint"));
            warningPane.getChildren().add(unofficialHintPane);
        } else if (Accounts.OAUTH_CALLBACK.getClientId().isEmpty()) {
            HintPane snapshotHint = new HintPane(MessageDialogPane.MessageType.WARNING);
            snapshotHint.setSegment(i18n("account.methods.microsoft.snapshot"));
            warningPane.getChildren().add(snapshotHint);
            btnLogin.setDisable(true);
            loginButtonSpinner.setLoading(false);
            return;
        }

        rootContainer.getChildren().add(warningPane);

        if (currentStep instanceof Step.Init) {
            // FSL: `Init` is only used when this build has no Azure client ID, so there is
            // nothing to choose between - report it instead of offering a login method
            btnLogin.setOnAction(e -> this.step.set(new Step.LoginFailed(i18n("account.methods.microsoft.snapshot"))));
            loginButtonSpinner.setLoading(false);
        } else if (currentStep instanceof Step.ChooseLoginMethod) {
            // FSL: pick a method first, then start it with the login button below, so that the
            // login button is never a no-op
            boolean webSupported = FslWebComponent.isSupported();
            if (!webSupported) {
                selectedMethod = LoginMethod.BROWSER;
            }
            loginButtonSpinner.setLoading(false);

            ToggleGroup methods = new ToggleGroup();

            RadioButton embeddedRadio = new RadioButton(i18n("account.methods.microsoft.methods.choose.embedded"));
            embeddedRadio.setToggleGroup(methods);
            embeddedRadio.setDisable(!webSupported);
            embeddedRadio.setSelected(selectedMethod == LoginMethod.EMBEDDED);
            embeddedRadio.setStyle(BRIGHT_TEXT_STYLE);

            RadioButton browserRadio = new RadioButton(i18n("account.methods.microsoft.methods.choose.browser"));
            browserRadio.setToggleGroup(methods);
            browserRadio.setSelected(selectedMethod == LoginMethod.BROWSER);
            browserRadio.setStyle(BRIGHT_TEXT_STYLE);

            methods.selectedToggleProperty().addListener((observable, oldValue, newValue) -> {
                selectedMethod = newValue == embeddedRadio ? LoginMethod.EMBEDDED
                        : newValue == browserRadio ? LoginMethod.BROWSER
                        : null;
                btnLogin.setDisable(selectedMethod == null);
            });

            VBox methodBox = new VBox(10, embeddedRadio, browserRadio);
            methodBox.setAlignment(Pos.CENTER_LEFT);
            rootContainer.getChildren().add(methodBox);

            btnLogin.setDisable(selectedMethod == null);
            btnLogin.setOnAction(e -> {
                @Nullable LoginMethod method = selectedMethod;
                if (method == null) {
                    return;
                }
                this.step.set(new Step.StartAuthorizationCodeLogin(method == LoginMethod.EMBEDDED));
            });
        } else if (currentStep instanceof Step.StartAuthorizationCodeLogin login) {
            loginButtonSpinner.setLoading(false);
            cancelAllTasks();

            rootContainer.getChildren().add(new JFXSpinner());

            // FSL: the embedded window needs `javafx.web`, which is downloaded on first use.
            // The download only starts when the user explicitly picked that option, and the user
            // can still abandon it in favour of the system browser at any time.
            if (login.embedded() && !FslWebComponent.isLoaded()) {
                if (!FslWebComponent.isSupported()) {
                    LOG.warning("javafx.web is not available on this platform, using the system browser instead");
                    this.step.set(new Step.StartAuthorizationCodeLogin(false));
                    return;
                }

                loginButtonSpinner.setLoading(true);

                // FSL: a plain status line instead of a hint box, so the dialog stays quiet
                Label preparingLabel = new Label(i18n("account.methods.microsoft.methods.embedded.preparing"));
                preparingLabel.setWrapText(true);
                rootContainer.getChildren().add(preparingLabel);

                var switchToBrowser = new JFXButton(i18n("account.methods.microsoft.methods.embedded.switch"));
                switchToBrowser.setStyle(BRIGHT_TEXT_STYLE);
                switchToBrowser.setOnAction(e -> this.step.set(new Step.StartAuthorizationCodeLogin(false)));
                rootContainer.getChildren().add(switchToBrowser);

                // FSL: joins the install the background warm up already started, so the jars are
                // never downloaded twice on the same files
                browserTaskExecutor = Task.supplyAsync("Prepare javafx.web", () -> {
                            FslWebComponent.installAsync().join();
                            return null;
                        })
                        .whenComplete(Schedulers.javafx(), exception -> {
                            if (!(this.step.get() instanceof Step.StartAuthorizationCodeLogin current) || !current.embedded()) {
                                return;
                            }
                            if (exception == null) {
                                this.step.set(new Step.StartAuthorizationCodeLogin(true));
                            } else if (!(exception instanceof CancellationException)) {
                                LOG.warning("Failed to prepare the embedded Microsoft login", exception);
                                this.step.set(new Step.LoginFailed(i18n("account.methods.microsoft.methods.embedded.failed")
                                        + "\n" + I18n.localizeErrorMessage(exception)));
                            }
                        })
                        .executor(true);
                setBody(rootContainer);
                return;
            }

            boolean embedded = login.embedded();
            TaskExecutor[] self = new TaskExecutor[1];
            self[0] = browserTaskExecutor = Task.supplyAsync(() -> {
                        // FSL: the browser option must keep using the localhost callback even when
                        // `javafx.web` is installed, so both login methods stay available.
                        Accounts.OAUTH_CALLBACK.setPreferBrowserCallback(!embedded);
                        try {
                            return Accounts.FACTORY_MICROSOFT.create(null, null, null, null, OAuth.GrantFlow.AUTHORIZATION_CODE);
                        } finally {
                            Accounts.OAUTH_CALLBACK.setPreferBrowserCallback(false);
                        }
                    })
                    .whenComplete(Schedulers.javafx(), (account, exception) -> onLoginCompleted(self[0], account, exception))
                    .executor(true);
        } else if (currentStep instanceof Step.WaitForOpenBrowser wait) {
            @Nullable NativeClientOAuthSession nativeSession = Accounts.OAUTH_CALLBACK.getNativeSession();
            if (nativeSession != null) {
                // FSL: the user already picked the embedded window, so it opens right away;
                // "Log in" reopens it if the window was closed too early
                Runnable openWindow = () -> {
                    loginButtonSpinner.setLoading(true);
                    FslMicrosoftLoginWindow.show(nativeSession, wait.url(), () -> {
                        if (this.step.get() == currentStep) {
                            loginButtonSpinner.setLoading(false);
                        }
                    });
                };
                btnLogin.setOnAction(e -> openWindow.run());
                loginButtonSpinner.setLoading(false);
                Platform.runLater(() -> {
                    if (this.step.get() == currentStep) {
                        openWindow.run();
                    }
                });

            } else {
                btnLogin.setOnAction(e -> {
                    FXUtils.openLink(wait.url());
                    loginButtonSpinner.setLoading(true);
                });
                loginButtonSpinner.setLoading(false);
                // FSL: the user already picked the system browser, so open it without an extra click
                Platform.runLater(() -> {
                    if (this.step.get() == currentStep) {
                        FXUtils.openLink(wait.url());
                        loginButtonSpinner.setLoading(true);
                    }
                });

                // FSL: when the browser hand-off does not finish, this page says so and the bottom
                // row offers "log in again" left of "cancel", drawn exactly like "cancel"
                Label browserHint = new Label(i18n("account.methods.microsoft.browser.relogin.hint"));
                browserHint.setWrapText(true);
                // FSL: the long hint starts at the same left edge as the link row below it
                browserHint.setMaxWidth(Double.MAX_VALUE);
                browserHint.setAlignment(Pos.CENTER_LEFT);
                rootContainer.getChildren().add(browserHint);

                JFXButton btnReloginBrowser = new JFXButton(i18n("account.methods.microsoft.browser.relogin"));
                btnReloginBrowser.getStyleClass().add("dialog-cancel");
                btnReloginBrowser.setOnAction(e -> {
                    FXUtils.openLink(wait.url());
                    loginButtonSpinner.setLoading(true);
                });

                // FSL: here the spinner shows nothing but the turning circle, so drop the "log in"
                // button it normally carries; the row reads [spinner] [log in again] [cancel]
                loginButtonSpinner.setContent(null);
                setActions(loginButtonSpinner, btnReloginBrowser, btnCancel);
            }
        } else if (currentStep instanceof Step.Verifying verifying) {
            // FSL: signed in to Microsoft; the launcher is now verifying the account step by step
            loginButtonSpinner.setLoading(true);
            if (FslWebComponent.isLoaded()) FslMicrosoftLoginWindow.close();

            verifyingTitle = new Label();
            verifyingTitle.getStyleClass().add("subtitle-label");

            verifyingStageLabel = new Label();

            // FSL: this single spinner instance spins for the whole run; later stages only rewrite
            // the label next to it, so its animation never restarts from the top
            var spinner = new JFXSpinner();
            spinner.getStyleClass().add("small-spinner");

            var row = new HBox(10, spinner, verifyingStageLabel);
            row.setAlignment(Pos.CENTER_LEFT);

            verifyingProgress = new JFXProgressBar(0);
            verifyingProgress.setMaxWidth(Double.MAX_VALUE);

            var box = new VBox(10, verifyingTitle, row, verifyingProgress);
            box.setAlignment(Pos.CENTER_LEFT);
            box.setMaxWidth(Double.MAX_VALUE);
            rootContainer.getChildren().add(box);

            // FSL: cache the whole page so the following stages of this run update it in place
            verifyingContainer = rootContainer;
            updateVerifying(verifying);
        } else if (currentStep instanceof Step.LoginFailed failed) {
            loginButtonSpinner.setLoading(false);
            cancelAllTasks();

            // FSL: the bottom row reads [log in again] [cancel]; the re-login button copies the
            // cancel button's style so the two look exactly the same. The spinner stays out of
            // this row: it holds nothing once the login has failed, yet an empty node still takes
            // one row gap on each side, which is what pushed the two buttons slightly apart
            loginButtonSpinner.setContent(null);
            JFXButton btnRelogin = new JFXButton(i18n("account.login.refresh"));
            btnRelogin.getStyleClass().add("dialog-cancel");
            btnRelogin.setOnAction(e -> this.step.set(new Step.ChooseLoginMethod()));
            setActions(btnRelogin, btnCancel);

            HintPane errHintPane = new HintPane(MessageDialogPane.MessageType.ERROR);
            errHintPane.setSegment(failed.message());
            rootContainer.getChildren().add(errHintPane);
        } else if (currentStep instanceof Step.Tips tips) {
            // FSL: every hint text lives on this page, so the login dialog itself stays clean
            btnLogin.setDisable(false);
            loginButtonSpinner.setLoading(false);

            // FSL: the tips page has nothing to log in to, so the bottom button goes back instead
            btnLogin.setText(i18n("account.methods.microsoft.tips.back"));
            btnLogin.getStyleClass().add(PLAIN_BUTTON_STYLE_CLASS);
            btnLogin.setOnAction(e -> this.step.set(tips.returnTo()));

            Label tipsTitle = new Label(i18n("account.methods.microsoft.tips.title"));
            tipsTitle.getStyleClass().add("subtitle-label");

            VBox tipsBox = new VBox(8);
            tipsBox.setAlignment(Pos.TOP_LEFT);
            tipsBox.setMaxWidth(Double.MAX_VALUE);
            for (String key : new String[]{
                    "account.methods.microsoft.tips.item.choose",
                    "account.methods.microsoft.methods.choose.embedded.hint",
                    "account.methods.microsoft.methods.choose.browser.hint",
                    "account.methods.microsoft.methods.embedded.preparing",
                    "account.methods.microsoft.methods.embedded.hint",
                    "account.methods.microsoft.tips.item.browser_link",
                    "account.methods.microsoft.tips.item.network"
            }) {
                Label item = new Label("· " + i18n(key));
                item.setWrapText(true);
                item.setMaxWidth(Double.MAX_VALUE);
                tipsBox.getChildren().add(item);
            }

            VBox tipsContent = new VBox(12, tipsTitle, tipsBox);
            tipsContent.setAlignment(Pos.TOP_LEFT);
            tipsContent.setMaxWidth(Double.MAX_VALUE);
            rootContainer.getChildren().add(tipsContent);
        }

        var linkBox = new FlowPane(8, 8);
        linkBox.setAlignment(Pos.CENTER_LEFT);
        linkBox.setPrefWrapLength(500);
        // FSL: take the whole width so the links start at the same left edge as the texts above
        linkBox.setMaxWidth(Double.MAX_VALUE);
        linkBox.setPadding(javafx.geometry.Insets.EMPTY);

        // FSL: QR code login removed; only the window login is offered

        JFXHyperlink profileLink = new JFXHyperlink(i18n("account.methods.microsoft.profile"));
        profileLink.setStyle(LINK_FLUSH_STYLE);
        profileLink.setExternalLink("https://account.live.com/editprof.aspx");
        JFXHyperlink purchaseLink = new JFXHyperlink(i18n("account.methods.microsoft.purchase"));
        purchaseLink.setStyle(LINK_FLUSH_STYLE);
        purchaseLink.setExternalLink(YggdrasilService.PURCHASE_URL);

        // FSL: the hint texts are gathered behind this link instead of being shown inline
        JFXHyperlink tipsLink = new JFXHyperlink(i18n("account.methods.microsoft.tips"));
        tipsLink.setStyle(LINK_FLUSH_STYLE);
        tipsLink.setOnAction(e -> {
            Step current = this.step.get();
            if (!(current instanceof Step.Tips)) {
                this.step.set(new Step.Tips(current));
            }
        });

        linkBox.getChildren().addAll(profileLink, purchaseLink, tipsLink);
        rootContainer.getChildren().add(linkBox);

        setBody(rootContainer);
    }

    private void updateVerifying(Step.Verifying verifying) {
        int total = OAuth.LoginStage.values().length;
        int index = verifying.stage().ordinal() + 1;

        if (verifyingTitle != null) {
            verifyingTitle.setText(i18n("account.methods.microsoft.stage.title", index, total));
        }
        if (verifyingStageLabel != null) {
            verifyingStageLabel.setText(i18n("account.methods.microsoft.stage."
                    + verifying.stage().name().toLowerCase(Locale.ROOT)));
        }
        if (verifyingProgress != null) {
            // FSL: the last stage (fetching the Minecraft profile) is the one that leads straight to
            // a successful login, so the bar must be full there instead of stopping one step short
            verifyingProgress.setProgress(index >= total ? 1.0 : (double) (index - 1) / total);
        }
    }

    private void cancelAllTasks() {
        if (browserTaskExecutor != null) browserTaskExecutor.cancel();
        // FSL: unblock a login waiting for the embedded window and close that window
        Accounts.OAUTH_CALLBACK.cancelNativeSession();
        if (FslWebComponent.isLoaded()) FslMicrosoftLoginWindow.close();
    }

    private void onCancel() {
        cancelAllTasks();
        if (cancelCallback != null) cancelCallback.run();
        fireEvent(new DialogCloseEvent());
    }

    private void onLoginCompleted(@Nullable TaskExecutor executor, MicrosoftAccount account, Exception exception) {
        // FSL: a login that was cancelled (e.g. the user switched to QR code login) fails with
        // "OAuth session is closing"; showing that error would also cancel the login the user switched to
        if (executor != null && executor.isCancelled()) return;
        if (FslWebComponent.isLoaded()) FslMicrosoftLoginWindow.close();
        if (exception == null) {
            // FSL: the last stage event (fetching the Minecraft profile) and the completion of the
            // login are only a few dozen milliseconds apart, so both can land in the same frame and
            // the bar would stop at the fifth stage. Set the last stage here again, so the sixth
            // step is always reached, and give it at least one frame before the pane goes away.
            if (!(step.get() instanceof Step.Verifying verifying) || verifying.stage() != OAuth.LoginStage.PROFILE) {
                step.set(new Step.Verifying(OAuth.LoginStage.PROFILE));
            }
            // FSL: keep the bar full while the pane closes, in case the last stage event was skipped
            if (verifyingProgress != null) verifyingProgress.setProgress(1.0);

            // FSL: finishing the login right here would close the pane in the same frame, so the
            // last step would never be painted. Everything below runs one frame later instead; the
            // cancellation check and closing the browser window above stay immediate.
            PauseTransition delay = new PauseTransition(Duration.millis(180));
            delay.setOnFinished(event -> {
                boolean storageReadOnly = accountToRelogin != null
                        ? Accounts.isAccountFilesReadOnly(accountToRelogin)
                        : Accounts.isAccountFilesReadOnly(account);
                if (storageReadOnly) {
                    Controllers.confirmBackupAndOverwrite(i18n("account.storage.read_only"), () -> {
                        Accounts.forceOverwriteAccountFiles(accountToRelogin != null ? accountToRelogin : account);
                        completeLogin(account);
                    });
                    return;
                }

                completeLogin(account);
            });
            completionDelay = delay;
            delay.play();
        } else if (!(exception instanceof CancellationException)) {
            this.step.set(new Step.LoginFailed(Accounts.localizeErrorMessage(exception)));
        }
    }

    /// Adds the logged-in account, selects it, and completes the login callback.
    private void completeLogin(MicrosoftAccount account) {
        boolean replaced;
        int reloginIndex = accountToRelogin != null ? Accounts.getAccounts().indexOf(accountToRelogin) : -1;
        if (reloginIndex != -1 && Accounts.isSameAccount(accountToRelogin, account)) {
            // keep the entry where it was
            account.setPortable(accountToRelogin.isPortable());
            Accounts.getAccounts().set(reloginIndex, account);
            replaced = true;
        } else {
            if (accountToRelogin != null) Accounts.getAccounts().remove(accountToRelogin);
            // FSL: logging into an already-added account updates it instead of adding a duplicate
            replaced = Accounts.addOrReplaceAccount(account);
        }

        Accounts.setSelectedAccount(account);

        if (loginCallback != null) {
            try {
                loginCallback.accept(account.logIn());
            } catch (AuthenticationException e) {
                this.step.set(new Step.LoginFailed(Accounts.localizeErrorMessage(e)));
                return;
            }
        }
        fireEvent(new DialogCloseEvent());
        // FSL: make it obvious the account was added
        Controllers.showToast(i18n(replaced ? "account.updated" : "account.methods.microsoft.added", account.getProfileName()));
    }

    private sealed interface Step {
        final class Init implements Step {
        }

        /// FSL: the user chooses between the embedded window and the system browser.
        record ChooseLoginMethod() implements Step {
        }

        /// FSL: `embedded` is `true` when the login runs in the launcher window.
        record StartAuthorizationCodeLogin(boolean embedded) implements Step {
        }

        /// FSL: the page that gathers all the hint texts; `returnTo` is the step to go back to.
        record Tips(Step returnTo) implements Step {
        }

        record WaitForOpenBrowser(String url) implements Step {

        }

        record LoginFailed(String message) implements Step {
        }

        /// FSL: signed in to Microsoft, verifying the account; `stage` is the step in progress.
        record Verifying(OAuth.LoginStage stage) implements Step {
        }
    }

}
