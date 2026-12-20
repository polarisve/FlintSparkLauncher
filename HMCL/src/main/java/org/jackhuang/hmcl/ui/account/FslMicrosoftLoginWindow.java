/*
 * Flint Spark Launcher (FSL), a modified version of Hello Minecraft! Launcher.
 * Copyright (C) 2026 FSL contributors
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

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.VBox;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.util.Duration;
import org.jackhuang.hmcl.game.NativeClientOAuthSession;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.util.FslWebComponent;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// FSL: small window that shows the Microsoft login page in an embedded web view.
///
/// It watches the page location; once Microsoft redirects to
/// [NativeClientOAuthSession#REDIRECT_URI], the redirected URL is handed to the session and the
/// window closes. The user's password is typed into Microsoft's own page and never reaches the
/// launcher. Closing the window early leaves the session pending, so the login can be reopened.
///
/// Must only be used on the JavaFX application thread, and only after `javafx.web` is loaded.
@NotNullByDefault
public final class FslMicrosoftLoginWindow {

    /// The window currently showing, or `null` when none is open.
    private static @Nullable Stage current;

    /// How long [#show] waits for the background WebKit warm-up before opening the window anyway.
    /// FSL: kept short, waiting there used to add up to 1.5 seconds to every click on the embedded
    /// login once the background warm up was running, which felt like a frozen launcher.
    private static final Duration WARM_UP_WAIT_TIMEOUT = Duration.millis(400);

    /// Whether the WebKit warm-up has finished, successfully or not. Written on the JavaFX thread,
    /// read from [#show] only.
    private static volatile boolean warmUpFinished;

    /// Callers waiting for [#warmUpFinished]; only touched on the JavaFX application thread.
    private static final List<Runnable> warmUpWaiters = new ArrayList<>();

    private FslMicrosoftLoginWindow() {
    }

    /// Opens the login window for the given session, replacing any window already open.
    ///
    /// @param session the session that receives the redirect
    /// @param url     the authorization URL to load
    public static void show(NativeClientOAuthSession session, String url) {
        show(session, url, () -> {
        });
    }

    /// Opens the login window for the given session, replacing any window already open.
    ///
    /// @param session     the session that receives the redirect
    /// @param url         the authorization URL to load
    /// @param onAbandoned called if the user closes the window before signing in
    public static void show(NativeClientOAuthSession session, String url, Runnable onAbandoned) {
        if (warmUpFinished || warmUpView == null) {
            openWindow(session, url, onAbandoned);
            return;
        }

        // WebKit is still warming up. Wait for its signal instead of a fixed delay, so that the
        // window is built on the engine that is already initializing. The wait never blocks the
        // JavaFX thread: when the signal does not arrive in time, the window opens as it did before.
        AtomicBoolean openStarted = new AtomicBoolean();
        Runnable openOnce = () -> {
            if (openStarted.compareAndSet(false, true)) {
                openWindow(session, url, onAbandoned);
            }
        };
        warmUpWaiters.add(openOnce);

        PauseTransition timeout = new PauseTransition(WARM_UP_WAIT_TIMEOUT);
        timeout.setOnFinished(event -> {
            warmUpWaiters.remove(openOnce);
            openOnce.run();
        });
        timeout.play();
    }

    /// Builds the window and loads the given URL into a fresh web view.
    private static void openWindow(NativeClientOAuthSession session, String url, Runnable onAbandoned) {
        close();

        boolean[] redirected = {false};

        WebView webView = new WebView();
        WebEngine engine = webView.getEngine();

        ProgressBar progress = new ProgressBar();
        progress.setMaxWidth(Double.MAX_VALUE);
        progress.progressProperty().bind(engine.getLoadWorker().progressProperty());

        // FSL: the window is on screen before WebKit has anything to paint, which used to leave a
        // plain white sheet with no sign of progress. The bar and this hint are therefore shown
        // from the very first frame on, and taken down once the page starts rendering or the load
        // is over.
        Label initializing = new Label(i18n("account.methods.microsoft.methods.embedded.initializing"));
        initializing.setMaxWidth(Double.MAX_VALUE);
        initializing.setAlignment(Pos.CENTER);

        VBox status = new VBox(progress, initializing);
        status.setAlignment(Pos.CENTER);
        status.setPadding(new Insets(8, 12, 8, 12));

        engine.getLoadWorker().stateProperty().addListener((observable, oldState, state) -> {
            boolean finished = state == Worker.State.SUCCEEDED
                    || state == Worker.State.FAILED
                    || state == Worker.State.CANCELLED;
            progress.setVisible(!finished);
            progress.setManaged(!finished);

            // The hint only covers the blank stage that precedes the first painted frame
            boolean blank = state == Worker.State.READY || state == Worker.State.SCHEDULED;
            initializing.setVisible(blank);
            initializing.setManaged(blank);
        });

        BorderPane root = new BorderPane(webView);
        root.setTop(status);

        Stage stage = new Stage();
        stage.setTitle(i18n("account.methods.microsoft.methods.embedded.title"));
        stage.setScene(new Scene(root, 520, 680));
        FXUtils.setIcon(stage);

        @Nullable Stage owner = Controllers.getStage();
        if (owner != null) {
            stage.initOwner(owner);
            stage.initModality(Modality.WINDOW_MODAL);
        }

        engine.locationProperty().addListener((observable, oldLocation, location) -> {
            if (location != null && NativeClientOAuthSession.isRedirect(location)) {
                // The code is in the URL itself. This listener runs inside WebKit's redirect
                // callback; cancelling or unloading the page here frees the request WebKit is still
                // handling and crashes the JVM, so close the window only after the callback returns.
                redirected[0] = true;
                session.complete(location);
                Platform.runLater(stage::close);
            }
        });

        engine.getLoadWorker().exceptionProperty().addListener((observable, oldException, exception) -> {
            if (exception != null) {
                LOG.warning("Embedded Microsoft login page failed to load: " + engine.getLocation(), exception);
            }
        });

        stage.setOnHidden(event -> {
            if (current == stage) {
                current = null;
            }
            // Release the page, again outside any WebKit callback
            Platform.runLater(() -> engine.load(null));
            if (!redirected[0]) {
                onAbandoned.run();
            }
        });

        current = stage;
        stage.show();
        engine.load(url);
    }

    /// Closes the login window if one is open.
    public static void close() {
        @Nullable Stage stage = current;
        current = null;
        if (stage != null) {
            stage.close();
        }
    }

    /// The web view kept alive while the engine warms up, see [#warmUp()].
    private static @Nullable WebView warmUpView;

    /// FSL: preloads `javafx.web` and the WebKit engine in the background, so that choosing the
    /// embedded login opens the window at once instead of after a prepare step of several seconds.
    ///
    /// Starts right away: [#show] waits for the warm-up signal instead of for a fixed delay, so the
    /// window is built as soon as WebKit can paint. Safe to call once the main window is on screen;
    /// it never blocks the caller and every failure is logged only, leaving the on-demand install in
    /// `MicrosoftAccountLoginPane` as the fallback.
    public static void warmKit() {
        warmUpEngine();
    }

    /// Starts WebKit once so that the first real login window does not pay its initialization cost.
    ///
    /// Marks the warm-up as finished whether it succeeds or fails, so windows waiting for it are
    /// never held back.
    private static void warmUpEngine() {
        if (warmUpView != null || !FslWebComponent.isLoaded()) {
            return;
        }

        try {
            WebView webView = new WebView();
            WebEngine engine = webView.getEngine();

            warmUpView = webView;
            engine.getLoadWorker().stateProperty().addListener((observable, oldState, state) -> {
                if (warmUpView != webView) {
                    return;
                }
                if (state == Worker.State.SUCCEEDED) {
                    // Dropping the only reference is enough: WebKit is initialized process wide by
                    // now, and reloading anything here would start the whole warm up over again
                    warmUpView = null;
                    LOG.info("Preloaded the WebKit engine for the embedded Microsoft login");
                }
                if (state == Worker.State.SUCCEEDED
                        || state == Worker.State.FAILED
                        || state == Worker.State.CANCELLED) {
                    signalWarmUpFinished();
                }
            });

            engine.load("about:blank");
        } catch (Throwable e) {
            LOG.warning("Failed to preload the WebKit engine", e);
            signalWarmUpFinished();
        }
    }

    /// Signals that the warm-up is over and opens every window waiting for it.
    private static void signalWarmUpFinished() {
        warmUpFinished = true;

        List<Runnable> waiters = new ArrayList<>(warmUpWaiters);
        warmUpWaiters.clear();
        for (Runnable waiter : waiters) {
            waiter.run();
        }
    }
}
