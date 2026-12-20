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
package org.jackhuang.hmcl.ui.fsl;

import java.util.ArrayDeque;
import java.util.Queue;

import javafx.animation.*;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.*;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.layout.*;
import javafx.scene.shape.*;
import javafx.scene.transform.Rotate;
import javafx.scene.transform.Scale;
import javafx.util.Duration;
import org.jackhuang.hmcl.setting.Accounts;
import org.jackhuang.hmcl.task.FetchTask;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.fsl.ds.Fsl;
import org.jackhuang.hmcl.ui.fsl.ds.FslMotion;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.function.Consumer;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// FSL: like PCL, launching a game shows a launch card in the middle of the left column
/// (pickaxe animation, instance name, progress bar, current step, login method, download speed, cancel).
/// The account card stays at the top, the launch button disappears.
@NotNullByDefault
public final class FslLaunchCard {

    private static final BooleanProperty LAUNCHING = new SimpleBooleanProperty(false);
    private static final StringProperty INSTANCE = new SimpleStringProperty("");
    private static final StringProperty TITLE = new SimpleStringProperty("");
    private static final StringProperty STEP = new SimpleStringProperty("");
    private static final StringProperty LOGIN_METHOD = new SimpleStringProperty("");
    private static final DoubleProperty PROGRESS = new SimpleDoubleProperty(0);
    private static final LongProperty SPEED = new SimpleLongProperty(0);
    private static final BooleanProperty FINISHED = new SimpleBooleanProperty(false);

    /// Launch-card info block: the font size declared by `.fsl-launch-label` / `.fsl-launch-value`
    /// and the smallest size the fitter in `wrap` is allowed to shrink it to.
    private static final double INFO_FONT_SIZE = 12;
    private static final double INFO_FONT_MIN_SIZE = 10;
    /// Gap between a row label and its value. It is applied per row instead of as a grid column
    /// gap, so the value of "Step" sits as close to its label as the value of "Progress" does.
    private static final double INFO_ROW_GAP = 6;

    private static @Nullable TaskExecutor current;

    /// PCL's launch loaders (`McLaunchStart` in ModLaunch.vb), in PCL's order and with PCL's
    /// progress weights. Every step below is an operation the launch pipeline really performs,
    /// not just a label.
    public enum LaunchStep {
        JAVA("fsl.launch.step.java", 4),
        LOGIN("fsl.launch.step.login", 15),
        FIX_FILES("fsl.launch.step.fix_files", 15),
        MEMORY("fsl.launch.step.memory", 30),
        ARGUMENTS("fsl.launch.step.arguments", 2),
        NATIVES("fsl.launch.step.natives", 2),
        PRERUN("fsl.launch.step.prerun", 1),
        CUSTOM("fsl.launch.step.custom", 1),
        PROCESS("fsl.launch.step.process", 2),
        WINDOW("fsl.launch.step.window", 1),
        END("fsl.launch.step.end", 1);

        private final String key;
        private final int weight;

        LaunchStep(String key, int weight) {
            this.key = key;
            this.weight = weight;
        }

        public String key() {
            return key;
        }

        public int weight() {
            return weight;
        }
    }

    /// Sum of every loader weight, the denominator of PCL's weighted progress.
    private static final int TOTAL_WEIGHT;

    static {
        int sum = 0;
        for (LaunchStep s : LaunchStep.values()) sum += s.weight();
        TOTAL_WEIGHT = sum;
    }

    private static LaunchStep step = LaunchStep.JAVA;
    /// Step the pipeline reached before the card was attached (see {@link #enter(LaunchStep)}).
    private static @Nullable LaunchStep pending;
    private static int stepDone;
    private static int stepTotal;
    /// Progress inside the current step for steps that have no tasks of their own (PCL advances
    /// 内存优化 in 100 ms ticks instead of task events).
    private static double stepProgress;

    /// PCL's `IsLaunched`: the game window is being waited for (or the launch is being wrapped up).
    private static final BooleanProperty LAUNCHED = new SimpleBooleanProperty(false);

    /// Real progress reported by the task executor, 0..1. Never moves backwards.
    private static double actualProgress;

    /// PCL drives the bar from its own `ShowProgress`, which crawls towards the real value
    /// instead of jumping: `ShowProgress += (Actual - ShowProgress) * 0.1 + 0.0025`.
    /// HMCL's task graph is expanded on the fly, so the raw ratio may already be at 50 %
    /// when the card shows up; crawling keeps the bar starting from 0 like PCL does.
    private static final AnimationTimer PROGRESS_PUMP = new AnimationTimer() {
        /// Timestamp of the previous frame, 0 until the timer is (re)started.
        private long lastNanos;

        /// Real progress seen on the previous frame and the moment it last moved: together they
        /// tell the pump how long the pipeline has been silent, which decides how far the bar is
        /// allowed to run ahead of the real value.
        private double lastActual;
        private long lastAdvanceNanos;

        @Override
        public void start() {
            lastNanos = 0;
            lastActual = 0;
            lastAdvanceNanos = 0;
            super.start();
        }

        @Override
        public void handle(long now) {
            // Frame-rate independent: the crawl has to look the same on 60 Hz and 144 Hz panels,
            // so the increments below are expressed per second instead of per frame.
            double dt = lastNanos == 0 ? 1.0 / 60.0 : (now - lastNanos) / 1_000_000_000.0;
            lastNanos = now;
            dt = Math.max(0.001, Math.min(0.1, dt));

            if (actualProgress > lastActual) {
                lastActual = actualProgress;
                lastAdvanceNanos = now;
            }

            // PCL never lets the bar freeze between two task reports, and neither may we: a single
            // long task (补全文件, 登录, 解压 natives) reports nothing until it is over, which is
            // what made the bar stand still and then jump. The lead below is that same idea taken
            // conservatively: it is tiny (5 % at most), it only grows while the real progress
            // stands still, and it stays well below 100 % so the bar never claims to be done.
            double stalled = lastAdvanceNanos == 0 ? 0 : (now - lastAdvanceNanos) / 1_000_000_000.0;
            double target = actualProgress >= 1
                    ? 1
                    : Math.min(0.995, actualProgress + Math.min(0.05, 0.004 + stalled * 0.004));

            // Ease towards the target instead of assigning it: the rate is proportional to the
            // distance left, so a 10 % report reads as a short acceleration rather than as a jump,
            // and the constant floor keeps the crawl visible even when the distance is tiny. The
            // bar never moves backwards, so a target behind the shown value is simply ignored
            // (a launch expands its task graph while it runs, which lowers the computed ratio).
            double shown = PROGRESS.get();
            double diff = target - shown;
            if (diff > 0) {
                double rate = Math.max(0.05, diff * 4.0);
                PROGRESS.set(Math.max(0, Math.min(1, Math.min(target, shown + rate * dt))));
            }
        }
    };

    @SuppressWarnings({"unused", "FieldCanBeLocal"})
    private static final Consumer<FetchTask.SpeedEvent> SPEED_HANDLER = FetchTask.SPEED_EVENT.registerWeak(
            event -> Platform.runLater(() -> SPEED.set(LAUNCHING.get() ? event.getSpeed() : 0)));

    private FslLaunchCard() {
    }

    /// Shows the launch card for `executor` (not started yet or just started).
    ///
    /// @param executor the launch executor
    /// @param instance the name of the instance being launched
    public static void track(TaskExecutor executor, String instance) {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> track(executor, instance));
            return;
        }
        current = executor;
        cancelRequested = false;
        step = LaunchStep.JAVA;
        stepDone = 0;
        stepTotal = 0;
        stepProgress = 0;
        actualProgress = 0;
        INSTANCE.set(instance);
        TITLE.set(i18n("fsl.launch.title"));
        showStep(i18n(LaunchStep.JAVA.key()), true);
        LAUNCHED.set(false);
        windowReadyPending = false;
        LOGIN_METHOD.set(Accounts.getLocalizedLoginTypeName(Accounts.getAccountFactory(Accounts.getSelectedAccount())));
        PROGRESS.set(0);
        SPEED.set(0);
        if (pending != null) {
            LaunchStep resumed = pending;
            pending = null;
            enter(resumed);
        }
        FINISHED.set(false);
        LAUNCHING.set(true);
        PROGRESS_PUMP.start();

        executor.addTaskListener(new TaskListener() {
            @Override
            public void onReady(Task<?> task) {
                Platform.runLater(() -> {
                    if (current == executor && stepOfStage(task.getInheritedStage()) == step) {
                        stepTotal++;
                    }
                });
            }

            @Override
            public void onFinished(Task<?> task) {
                Platform.runLater(() -> {
                    if (current == executor) {
                        if (stepOfStage(task.getInheritedStage()) == step) {
                            stepDone++;
                        }
                        recompute();
                    }
                });
            }

            @Override
            public void onStop(boolean success, TaskExecutor executor) {
                Platform.runLater(() -> {
                    if (current == executor) {
                        if (executor.isCancelled()) {
                            finish(executor);
                        } else {
                            // PCL jumps to 100 % only once the process is up and then keeps the
                            // card on screen (等待游戏窗口出现) until the game window shows up. The
                            // card is dismissed by windowReady() / gameExited(), never by a fixed
                            // delay: a fixed delay ended the animation seconds before the window
                            // appeared, which is exactly the gap this wait removes.
                            FINISHED.set(true);
                            if (!LAUNCHED.get()) {
                                enter(LaunchStep.WINDOW);
                            }
                            waitForWindow(executor);
                        }
                    }
                });
            }
        });
    }

    /// How long the card keeps waiting for the game window once the pipeline is done. This is only
    /// the safety net for a window that never shows up (a crash, or a platform where no window can
    /// be detected); the normal path is [ #windowReady() ].
    private static final long WINDOW_WAIT_TIMEOUT_MILLIS = 60_000L;

    private static @Nullable PauseTransition windowWait;

    /// The bar must be readable at 100 % even when the window shows up almost at once (a detection
    /// that fires on the first log line hands over in a few milliseconds).
    private static final long WINDOW_READ_MIN_MILLIS = 300L;

    /// When the window wait started; only valid while [ #windowWait ] is armed.
    private static long windowWaitStartNanos;

    /// The window can log its first line before the pipeline reports it is done. The event is kept
    /// here so the wait that is armed a moment later does not sit on a window that is already up.
    private static boolean windowReadyPending;

    /// Keeps the card up (bar at 100 %, 等待游戏窗口出现) while the game window is pending.
    private static void waitForWindow(TaskExecutor executor) {
        stopWindowWait();
        if (windowReadyPending) {
            windowReadyPending = false;
            FslDiag.log("card: window was already ready before the wait was armed -> finish");
            finish(executor);
            return;
        }
        windowWaitStartNanos = System.nanoTime();
        PauseTransition wait = new PauseTransition(Duration.millis(WINDOW_WAIT_TIMEOUT_MILLIS));
        wait.setOnFinished(e -> {
            FslDiag.log("card: no game window within " + WINDOW_WAIT_TIMEOUT_MILLIS + "ms -> finish");
            windowWait = null;
            finish(executor);
        });
        windowWait = wait;
        wait.play();
    }

    private static void stopWindowWait() {
        if (windowWait != null) {
            windowWait.stop();
            windowWait = null;
        }
    }

    /// Called by the process listener the instant the game window exists: the launch is over and
    /// the card is dismissed only now, so the whole launch animation covers the window wait instead
    /// of finishing seconds before the window appears.
    public static void windowReady() {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(FslLaunchCard::windowReady);
            return;
        }
        @Nullable TaskExecutor executor = current;
        FslDiag.log("card: game window ready, current=" + (executor != null));
        if (executor == null || windowWait == null) {
            // Nothing is being waited for yet: remember it for the wait that is armed right after.
            windowReadyPending = true;
            return;
        }
        stopWindowWait();
        long elapsedMillis = (System.nanoTime() - windowWaitStartNanos) / 1_000_000L;
        long remaining = WINDOW_READ_MIN_MILLIS - elapsedMillis;
        if (remaining <= 0) {
            finish(executor);
            return;
        }
        // The window came up before the 100 % bar could be read: dismiss the card a beat later.
        PauseTransition pause = new PauseTransition(Duration.millis(remaining));
        pause.setOnFinished(e -> {
            if (current == executor) {
                finish(executor);
            }
        });
        pause.play();
    }

    /// Called by the process listener when the process is gone: never leave the card waiting for a
    /// window that can no longer appear.
    public static void gameExited() {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(FslLaunchCard::gameExited);
            return;
        }
        if (windowWait == null) {
            return;
        }
        FslDiag.log("card: game process exited during the window wait -> finish");
        windowReady();
    }

    private static void finish(TaskExecutor executor) {
        FslDiag.log("card: finish(), current=" + (current == executor));
        if (current == executor) {
            stopWindowWait();
            current = null;
            processStopper = null;
            PROGRESS_PUMP.stop();
            LAUNCHING.set(false);
            LAUNCHED.set(false);
            SPEED.set(0);
        }
    }

    private static @Nullable Runnable processStopper;

    /// Set the instant the cancel button is pressed and cleared only by the next launch.
    /// HMCL's executors stop at task boundaries only, so a cancel that lands while the JVM is
    /// already being spawned used to leave the game starting behind a card that had just
    /// disappeared. Every step that can still bring a game up checks this flag instead.
    private static volatile boolean cancelRequested;

    /// @return whether the user pressed cancel for the launch that is currently running
    public static boolean isCancelRequested() {
        return cancelRequested;
    }

    /// Every step label is guaranteed to stay on screen for at least this long. Steps hand over to
    /// the next one within a few milliseconds on a warm start, so the label used to be overwritten
    /// before it could be read; the queue below replays them one at a time instead of dropping them.
    private static final long STEP_MIN_DWELL_MILLIS = 70L;

    private static final Queue<String> STEP_QUEUE = new ArrayDeque<>();
    private static @Nullable PauseTransition stepDwell;

    /// Shows a step label, keeping each one readable for [#STEP_MIN_DWELL_MILLIS].
    ///
    /// @param label the already localized label
    /// @param reset true to clear anything still queued and show the label immediately
    private static void showStep(String label, boolean reset) {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> showStep(label, reset));
            return;
        }
        if (reset) {
            stopStepDwell();
            STEP.set(label);
            return;
        }
        if (!STEP_QUEUE.isEmpty() && STEP_QUEUE.peek().equals(label)) {
            return;
        }
        if (STEP_QUEUE.isEmpty() && label.equals(STEP.get()) && stepDwell != null) {
            return;
        }
        STEP_QUEUE.add(label);
        pumpStep();
    }

    private static void pumpStep() {
        if (stepDwell != null) {
            return;
        }
        String next = STEP_QUEUE.poll();
        if (next == null) {
            return;
        }
        STEP.set(next);
        PauseTransition dwell = new PauseTransition(Duration.millis(STEP_MIN_DWELL_MILLIS));
        dwell.setOnFinished(e -> {
            stepDwell = null;
            pumpStep();
        });
        stepDwell = dwell;
        dwell.play();
    }

    private static void stopStepDwell() {
        if (stepDwell != null) {
            stepDwell.stop();
            stepDwell = null;
        }
        STEP_QUEUE.clear();
    }

    /// Called once the game process exists: cancelling then also stops the game.
    ///
    /// @param stopper stops the game process
    public static void setProcessStopper(Runnable stopper) {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> setProcessStopper(stopper));
            return;
        }
        if (cancelRequested) {
            // The process appeared after the user already cancelled: kill it before it can show a
            // window instead of waiting for a cancel that will never come again.
            try {
                stopper.run();
            } catch (RuntimeException ignored) {
            }
            return;
        }
        processStopper = stopper;
    }

    /// PCL tilts the launch title and the instance name by -3 degrees (SkewTransform on X).
    private static void skew(Label label) {
        javafx.scene.transform.Shear shear = new javafx.scene.transform.Shear(-0.0524, 0);
        label.getTransforms().add(shear);
        label.layoutBoundsProperty().addListener((observable, oldBounds, bounds) -> {
            shear.setPivotX(bounds.getWidth() / 2);
            shear.setPivotY(bounds.getHeight() / 2);
        });
    }

    /// Cancel button: stops the launch (and the game if it already started), hides the card at once.
    private static void cancelLaunch() {
        FslDiag.log("card: cancel button pressed");
        // The flag goes up first: everything the pipeline still has in flight (the process that
        // is being spawned right now, the last download, the window wait) has to see the cancel.
        cancelRequested = true;

        @Nullable TaskExecutor executor = current;
        @Nullable Runnable stopper = processStopper;
        processStopper = null;
        if (stopper != null) {
            try {
                stopper.run();
            } catch (RuntimeException ignored) {
            }
        }
        if (executor != null) {
            try {
                executor.cancel();
            } catch (IllegalStateException ignored) {
                // Already finished: the game process, if any, was stopped above.
            }
            finish(executor);
        }
    }

    /// The PCL-style mining animation: a 60 x 47 box, pickaxe 35 px high, a 25 x 2 ground line.
    private static Node createMiningAnimation() {
        // FSL: the pickaxe used to be a fixed violet, so the launch animation stayed purple in every
        // theme. Read the accent straight from the scheme so it follows the user's colour.
        javafx.scene.paint.Color color = org.jackhuang.hmcl.theme.Themes.getColorScheme()
                .getColor(org.glavo.monetfx.ColorRole.PRIMARY);

        SVGPath pickaxe = new SVGPath();
        pickaxe.setContent("M 963.6 858.2 410.816 305.504 C 508.116 213.304 609.204 196.8 711.104 128.6 837.11367 49.573762 879.34045 50.334062 751.5 49.5 611.3 52 471.8 96.2 353.3 182.4 309.8 155.7 252.1 161.2 214.5 198.9 176.9 236.6 171.3 294.2 198 337.7 111.8 456.3 67.6 595.8 65.1 735.9 63.315254 883.82034 65.077966 837.29308 144.2 695.488 212.4 593.588 228.888 492.4 321.088 395.2 L 873.9 948 c 0.60001 0.59999 1.6 0.6 2.2 0 l 87.5 -87.5 c 0.6 -0.7 0.6 -1.6 0 -2.3 z");
        pickaxe.setFill(javafx.scene.paint.Color.TRANSPARENT);
        pickaxe.setStroke(color);
        javafx.geometry.Bounds raw = pickaxe.getLayoutBounds();
        double scale = 35 / Math.max(raw.getWidth(), raw.getHeight());
        pickaxe.setStrokeWidth(2 / scale);
        // WPF defaults: PenLineCap.Flat / PenLineJoin.Miter
        pickaxe.setStrokeLineCap(StrokeLineCap.BUTT);
        pickaxe.setStrokeLineJoin(StrokeLineJoin.MITER);
        // Same as PCL: placed at (10, 6), rotated around (30, 30) of the 35 px pickaxe, resting at 55 degrees
        Rotate rotate = new Rotate(55, 30, 30);
        pickaxe.getTransforms().setAll(
                new javafx.scene.transform.Translate(10, 6),
                rotate,
                new Scale(scale, scale, 0, 0),
                new javafx.scene.transform.Translate(-raw.getMinX(), -raw.getMinY()));
        pickaxe.setManaged(false);

        Rectangle ground = new Rectangle(0, 45, 25, 2);
        ground.setFill(color);
        ground.setManaged(false);

        Polygon left = chip(color, 7, 41, -45);
        Polygon right = chip(color, 14, 41, 45);

        Pane box = new Pane(pickaxe, ground, left, right);
        box.setMinSize(60, 47);
        box.setPrefSize(60, 47);
        box.setMaxSize(60, 47);

        // Straight port of PCL MyLoading.AniLoop, honouring the real AniStart queue semantics
        // (ModAnimation.AniTimer: a step marked IsAfter only starts once every previous
        //  non-IsAfter step has finished, and a zero length AaCode fires the moment its turn
        //  comes up — it does NOT wait for the parallel rotations behind it):
        //   0    -> 250 ms  idle at the resting angle 55 deg
        //   250  -> 600     swing the pickaxe up to the top, -20 deg  (AaRotateTransform, 350 ms, delay 250, AniEaseInBack Weak)
        //   600             AaCode: both chips pop out — exactly at the instant the pickaxe hits the top
        //   600  -> 780     AaX / AaY(+-5, -6, 180, AniEaseOutFluent Middle): chips fly apart
        //   650  -> 750     AaOpacity(-1, 100, delay 50): chips fade out
        //   600  -> 1500    strike back down to 55 deg (two rotations run in parallel, both 900 ms:
        //                   +50 with AniEaseOutFluent Middle and +25 with AniEaseOutElastic Weak)
        //   1500            trailing IsAfter AaCode restarts the loop, so one cycle is 1500 ms.
        final double cycle = 1500;
        Transition loop = new Transition() {
            {
                setCycleDuration(Duration.millis(cycle));
                setCycleCount(INDEFINITE);
                setInterpolator(Interpolator.LINEAR);
            }

            @Override
            protected void interpolate(double frac) {
                double ms = frac * cycle;

                double angle;
                if (ms < 250) {
                    angle = 55;
                } else if (ms < 600) {
                    angle = 55 - 75 * easeInBackWeak((ms - 250) / 350);
                } else {
                    double t = Math.min(1, (ms - 600) / 900);
                    angle = -20 + 50 * easeOutFluentMiddle(t) + 25 * easeOutElasticWeak(t);
                }
                rotate.setAngle(angle);

                if (ms < 600) {
                    left.setOpacity(0);
                    right.setOpacity(0);
                    left.setTranslateX(0);
                    left.setTranslateY(0);
                    right.setTranslateX(0);
                    right.setTranslateY(0);
                } else {
                    double move = easeOutFluentMiddle(Math.min(1, (ms - 600) / 180));
                    left.setTranslateX(-5 * move);
                    left.setTranslateY(-6 * move);
                    right.setTranslateX(5 * move);
                    right.setTranslateY(-6 * move);
                    double fade = Math.min(1, Math.max(0, (ms - 650) / 100));
                    left.setOpacity(1 - fade);
                    right.setOpacity(1 - fade);
                }
            }
        };
        LAUNCHING.addListener((o, old, launching) -> {
            if (launching) {
                loop.playFromStart();
            } else {
                loop.stop();
            }
        });
        if (LAUNCHING.get()) loop.play();
        return box;
    }

    /// PCL AniEaseInBack(Weak): p = 3 - 2 * 0.5 = 2.
    private static double easeInBackWeak(double t) {
        t = Math.max(0, Math.min(1, t));
        return t * t * Math.cos(1.5 * Math.PI * (1 - t));
    }

    /// PCL AniEaseOutFluent(Middle): 1 - (1 - t) ^ 3.
    private static double easeOutFluentMiddle(double t) {
        t = Math.max(0, Math.min(1, t));
        return 1 - Math.pow(1 - t, 3);
    }

    /// PCL AniEaseOutElastic(Weak): p = 2 + 4 = 6.
    /// Source: <c>t = 1 - t.Clamp</c> then <c>1 - t ^ ((p - 1) * 0.25) * cos((p - 3.5) * PI * (1 - t) ^ 1.5)</c>,
    /// where the local <c>t</c> is the reversed fraction, so the cosine takes the forward fraction.
    private static double easeOutElasticWeak(double t) {
        double forward = Math.max(0, Math.min(1, t));
        double reversed = 1 - forward;
        return 1 - Math.pow(reversed, 1.25) * Math.cos(2.5 * Math.PI * Math.pow(forward, 1.5));
    }

    /// The 3 x 5 chip (downward triangle) used by the mining animation.
    /// WPF draws <c>M0,0L2,0L1,4</c> with Stretch=Uniform inside a 3 x 5 box, so the geometry
    /// lands on a 2.5 x 5 area centred in that box: x spans 0.25 .. 2.75.
    private static Polygon chip(javafx.scene.paint.Color color, double x, double y, double angle) {
        Polygon chip = new Polygon(0.25, 0, 2.75, 0, 1.5, 5);
        chip.setFill(color);
        chip.setLayoutX(x);
        chip.setLayoutY(y);
        chip.setRotate(angle);
        chip.setOpacity(0);
        chip.setManaged(false);
        return chip;
    }

    /// Marks the PCL loader the launch pipeline is currently performing. Called by the launch
    /// pipeline itself at the exact point where the matching operation starts.
    ///
    /// @param next the loader that just started; steps never go backwards
    public static void enter(LaunchStep next) {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> enter(next));
            return;
        }
        if (cancelRequested) {
            // The launch is already being torn down: a late step must not revive the card, and it
            // must not leave a stale `pending` behind that the next attempt would resume from.
            return;
        }
        if (current == null) {
            // The card is attached a moment after the executor starts; remember where the pipeline
            // already is so the first frame shows the right step instead of resetting to 获取 Java.
            if (pending == null || next.ordinal() > pending.ordinal()) {
                pending = next;
            }
            return;
        }
        if (next.ordinal() < step.ordinal()) {
            return;
        }
        step = next;
        stepDone = 0;
        stepTotal = 0;
        stepProgress = 0;
        showStep(i18n(next.key()), false);
        if (next == LaunchStep.WINDOW || next == LaunchStep.END) {
            // PCL: `IsLaunched` (等待游戏窗口出现 / 结束处理) is exactly when the bar reads 100 %.
            LAUNCHED.set(true);
            TITLE.set(i18n("fsl.launch.title.launched"));
            // Only the target is raised here: PROGRESS is left to the pump, so the bar climbs to
            // 100 % over a beat instead of snapping there in a single frame.
            actualProgress = 1;
        } else {
            recompute();
        }
    }

    /// PCL's weighted progress: finished loaders plus the finished part of the current one.
    private static void recompute() {
        if (LAUNCHED.get()) {
            return;
        }
        int completed = 0;
        for (LaunchStep s : LaunchStep.values()) {
            if (s.ordinal() < step.ordinal()) {
                completed += s.weight();
            }
        }
        double fraction = Math.max(stepProgress, stepTotal > 0 ? Math.min(1, (double) stepDone / stepTotal) : 0);
        double value = (completed + step.weight() * fraction) / TOTAL_WEIGHT;
        if (value > actualProgress) {
            actualProgress = Math.min(1, value);
        }
    }

    /// Advances the current step by one PCL-style tick (0.7 % of the step every 100 ms), for the
    /// steps PCL drives with a timer instead of task events.
    public static void tick() {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(FslLaunchCard::tick);
            return;
        }
        if (current == null || LAUNCHED.get()) {
            return;
        }
        stepProgress = Math.min(0.98, stepProgress + 0.007);
        recompute();
    }

    /// @return the loader a task stage belongs to, or {@code null} when it is not a launch loader
    private static @Nullable LaunchStep stepOfStage(@Nullable String stage) {
        if (stage == null) {
            return null;
        }
        return switch (stage) {
            case "launch.state.java" -> LaunchStep.JAVA;
            case "launch.state.logging_in" -> LaunchStep.LOGIN;
            case "launch.state.dependencies",
                 "hmcl.install.assets",
                 "hmcl.install.libraries",
                 "hmcl.modpack.download" -> LaunchStep.FIX_FILES;
            default -> null;
        };
    }

    /// Wraps the account card and launch button: while a game launches, shows the
    /// PCL-style launch card in the middle, account stays at top, button disappears.
    ///
    /// @param accountCard the account card at the top of the left column
    /// @param launchButton the launch button at the bottom
    /// @return the node to put in the home page
    public static Node wrap(Node accountCard, Node launchButton) {
        // PCL-style loading: the pickaxe strikes the ground line, two chips fly off, it springs back
        // PCL: MyLoading is 50 px high, the 60 x 47 pickaxe box sits inside it
        StackPane pickaxePane = new StackPane(createMiningAnimation());
        pickaxePane.setMinHeight(50);
        pickaxePane.setPrefHeight(50);
        pickaxePane.setMaxHeight(50);

        Label title = new Label();
        title.textProperty().bind(TITLE);
        title.getStyleClass().add("fsl-launch-title");
        skew(title);

        Label name = new Label();
        name.getStyleClass().add("fsl-launch-name");
        name.textProperty().bind(INSTANCE);
        skew(name);

        // Progress bar (PCL-style: flat gradient fill over a translucent track)
        ProgressBar bar = new ProgressBar(0);
        bar.progressProperty().bind(PROGRESS);
        bar.getStyleClass().add("fsl-launch-progress");
        bar.setMaxWidth(Double.MAX_VALUE);

        // Info block: four independent rows (like PCL). Each row keeps its value glued to the label
        // that precedes it, with one row-local gap, instead of aligning every value on a shared
        // column: a grid sizes its label column from the widest label ("Progress" / "Fortschritt" /
        // "Прогресс"), so in English and every other non-two-character language the short rows
        // ("Step", "Login") opened a wide blank hole before their value while the Chinese card
        // looked tight. Per-row gaps make the distance identical in every language.
        VBox info = new VBox(5);
        info.setAlignment(Pos.CENTER_LEFT);
        info.setFillWidth(true);

        Label stepLabel = new Label(i18n("fsl.launch.step"));
        stepLabel.getStyleClass().add("fsl-launch-label");
        stepLabel.setOpacity(0.5);
        Label stepValue = new Label();
        stepValue.getStyleClass().add("fsl-launch-value");
        stepValue.textProperty().bind(STEP);

        Label methodLabel = new Label(i18n("fsl.launch.method"));
        methodLabel.getStyleClass().add("fsl-launch-label");
        methodLabel.setOpacity(0.5);
        Label methodValue = new Label();
        methodValue.getStyleClass().add("fsl-launch-value");
        methodValue.textProperty().bind(LOGIN_METHOD);

        Label progressLabel = new Label(i18n("fsl.launch.progress"));
        progressLabel.getStyleClass().add("fsl-launch-label");
        progressLabel.setOpacity(0.5);
        Label progressValue = new Label();
        progressValue.getStyleClass().add("fsl-launch-value");
        progressValue.textProperty().bind(PROGRESS.multiply(100).asString("%.2f%%"));

        Label speedLabel = new Label(i18n("fsl.task.speed"));
        speedLabel.getStyleClass().add("fsl-launch-label");
        speedLabel.setOpacity(0.5);
        Label speedValue = new Label();
        speedValue.getStyleClass().add("fsl-launch-value");
        SPEED.addListener((o, a, b) -> speedValue.setText(I18n.formatSpeed(b.longValue())));
        speedValue.setText(I18n.formatSpeed(0));

        HBox stepRow = infoRow(stepLabel, stepValue);
        HBox methodRow = infoRow(methodLabel, methodValue);
        HBox progressRow = infoRow(progressLabel, progressValue);
        HBox speedRow = infoRow(speedLabel, speedValue);

        // Every row starts on the same vertical line: the labels grow from the left edge of the
        // block, so the leftmost glyph of "Step"/"Login"/"Progress" (or of any translation, whatever
        // its width) never moves, while each value simply follows its own label.
        info.getChildren().addAll(stepRow, methodRow, progressRow, speedRow);

        // Speed row: only shown while downloading. The row itself keeps its slot on purpose:
        // hiding it would shrink the info block, and because the card is vertically centred
        // any height change makes the whole card jump to a new position.
        speedLabel.visibleProperty().bind(SPEED.greaterThan(0));
        speedValue.visibleProperty().bind(SPEED.greaterThan(0));

        // The progress row stays visible for the whole lifetime of the launch card, 100 %
        // included: it only goes away together with every other row when the card itself is
        // dismissed once the game has started.

        Button cancel = Fsl.button(i18n("button.cancel"), SVG.CLOSE, Fsl.ButtonKind.SECONDARY);
        cancel.setMaxWidth(Double.MAX_VALUE);
        cancel.setPrefHeight(35);
        cancel.setMinHeight(35);
        cancel.setOnAction(e -> cancelLaunch());
        // PCL keeps the cancel button live until the card is gone: even at 100 % (waiting for
        // the game window) the user must still be able to abort the launch, so never disable it.
        // The button label and icon are centred, not left aligned like JavaFX's default.
        cancel.setAlignment(Pos.CENTER);

        // PCL: the progress bar and the info block share one grid.
        GridPane body = new GridPane();
        body.setAlignment(Pos.CENTER);
        ColumnConstraints bodyColumn = new ColumnConstraints();
        bodyColumn.setPercentWidth(100);
        bodyColumn.setHgrow(Priority.ALWAYS);
        bodyColumn.setFillWidth(true);
        body.getColumnConstraints().add(bodyColumn);
        body.add(bar, 0, 0);
        body.add(info, 0, 1);
        // PCL: progress bar 30 px on both sides, 12 px above, 27 px below.
        // Narrowed to a 4 px side inset so the bar hugs the card edge and every spare pixel of the
        // 246 px column goes to the info text, which is the part that used to be truncated.
        GridPane.setMargin(bar, new javafx.geometry.Insets(12, 4, 27, 4));

        // PCL: no card background, no border; content vertically centred, the cancel button
        // pinned to the bottom of the left column (35 px high, 20 px from the sides and bottom).
        // Spacing comes from the individual margins below, exactly like PCL's StackPanel.
        VBox contentBox = new VBox(0, pickaxePane, title, name, body);
        contentBox.setAlignment(Pos.CENTER);
        contentBox.setFillWidth(true);
        title.setMaxWidth(Region.USE_PREF_SIZE);
        name.setMaxWidth(Region.USE_PREF_SIZE);
        // The info grid must span the whole card and keep its content glued to the left edge:
        // it used to shrink to its preferred size and be centred, so the block was exactly as wide
        // as its widest row. Every text change (step name, percentage, speed, any language) changed
        // that width and moved the left edge, which is what made the three lines jump sideways.
        info.setMaxWidth(Double.MAX_VALUE);
        // Same 4 px inset as the progress bar: the step texts start on the bar's left edge and
        // sit flush against the card's content box, like PCL's Chinese layout.
        GridPane.setMargin(info, new javafx.geometry.Insets(0, 4, 0, 4));
        // PCL margins: MyLoading (0,10,0,5) / title (15,10,15,0) / name (40,5,40,0)
        VBox.setMargin(pickaxePane, new javafx.geometry.Insets(10, 0, 5, 0));
        VBox.setMargin(title, new javafx.geometry.Insets(10, 15, 0, 15));
        VBox.setMargin(name, new javafx.geometry.Insets(5, 40, 0, 40));

        Region topSpacer = new Region();
        VBox.setVgrow(topSpacer, Priority.ALWAYS);
        Region bottomSpacer = new Region();
        VBox.setVgrow(bottomSpacer, Priority.ALWAYS);

        VBox launchView = new VBox(topSpacer, contentBox, bottomSpacer, cancel);
        launchView.setAlignment(Pos.CENTER);
        launchView.setFillWidth(true);
        launchView.getStyleClass().add("fsl-launch-view");
        VBox.setMargin(cancel, new javafx.geometry.Insets(0, 20, 20, 20));

        Region middleGrow = new Region();
        VBox.setVgrow(middleGrow, Priority.ALWAYS);
        VBox side = new VBox(12, accountCard, middleGrow, launchButton);
        side.getStyleClass().add("fsl-home-side");

        StackPane holder = new StackPane(side, launchView);
        holder.getStyleClass().add("fsl-home-side-frame");
        StackPane.setAlignment(side, Pos.TOP_CENTER);
        StackPane.setAlignment(launchView, Pos.CENTER);

        // The bar must already be full width on the first frame. A bare GridPane sizes its single
        // column from the widest child, so the bar used to be as wide as the info block: short
        // while the step text was short, and suddenly longer once a longer step name appeared.
        // Binding the width to the column makes it constant for the whole launch.
        var barWidth = Bindings.createDoubleBinding(
                () -> holder.getWidth() > 120 ? holder.getWidth() - 48 : 192,
                holder.widthProperty());
        bar.prefWidthProperty().bind(barWidth);
        body.maxWidthProperty().bind(barWidth);

        // Nothing in the info block may be cut off, in any language. A 246 px column leaves almost
        // no slack: German "Fortschritt" plus "Warte auf Fenster", Russian "Прогресс" plus
        // "Ожидание окна" and English "Progress" plus "Waiting for window" all sit within a few
        // pixels of the edge, and a dynamic step text only has to be a little longer for the row to
        // overflow - GridPane then truncates it with an ellipsis. Measure the widest row with the
        // text metrics of the very font in use and, only when it does not fit, shrink the whole
        // info block by the missing ratio (10 px floor) so every word stays readable.
        Label[] infoLabels = {stepLabel, methodLabel, progressLabel, speedLabel};
        Label[] infoValues = {stepValue, methodValue, progressValue, speedValue};
        double[] appliedSize = {INFO_FONT_SIZE};
        Runnable refit = () -> {
            // The real width of the info grid is authoritative once it has been laid out; the
            // binding value is the fallback for the very first pass.
            double avail = info.getWidth() > 1 ? info.getWidth() : barWidth.get() - 8;
            if (avail < 40) {
                return;
            }
            javafx.scene.text.Font base = javafx.scene.text.Font.font(
                    stepLabel.getFont().getFamily(), INFO_FONT_SIZE);
            double widest = 0;
            for (int i = 0; i < infoLabels.length; i++) {
                widest = Math.max(widest, textWidth(infoLabels[i].getText(), base)
                        + INFO_ROW_GAP
                        + textWidth(infoValues[i].getText(), base));
            }
            double size = widest > avail
                    ? Math.max(INFO_FONT_MIN_SIZE, INFO_FONT_SIZE * avail / widest)
                    : INFO_FONT_SIZE;
            // Snap the result so the physical height lands on a whole number of device pixels:
            // this 150 % display maps one logical pixel onto 1.5 device pixels, and any fractional
            // product forces every glyph through a resampling filter, which is what smears text.
            size = Math.round(size * 1.5) / 1.5;
            if (Math.abs(size - appliedSize[0]) < 0.05) {
                return;
            }
            appliedSize[0] = size;
            String style = size >= INFO_FONT_SIZE - 0.05
                    ? ""
                    : "-fx-font-size: " + (Math.round(size * 100) / 100.0) + "px;";
            for (Label l : infoLabels) {
                l.setStyle(style);
            }
            for (Label v : infoValues) {
                v.setStyle(style);
            }
        };
        // The percentage is repainted every frame by the progress pump, so coalesce the changes
        // instead of measuring the rows once per pulse.
        boolean[] pending = {false};
        Runnable schedule = () -> {
            if (pending[0]) {
                return;
            }
            pending[0] = true;
            Platform.runLater(() -> {
                pending[0] = false;
                refit.run();
            });
        };
        barWidth.addListener((o, a, b) -> schedule.run());
        stepValue.textProperty().addListener((o, a, b) -> schedule.run());
        methodValue.textProperty().addListener((o, a, b) -> schedule.run());
        progressValue.textProperty().addListener((o, a, b) -> schedule.run());
        speedValue.textProperty().addListener((o, a, b) -> schedule.run());
        // The very first layout happens after the CSS is applied, so the metrics are right there.
        Platform.runLater(refit);

        launchView.setVisible(false);
        launchView.setOpacity(0);
        launchView.managedProperty().bind(launchView.visibleProperty());

        Scale launchScale = centeredScale(launchView, 0.8);
        launchView.getTransforms().add(launchScale);
        Scale sideScale = centeredScale(side, 1);
        side.getTransforms().add(sideScale);

        LAUNCHING.addListener((o, old, launching) -> {
            if (!FslMotion.enabled()) {
                side.setVisible(!launching);
                side.setOpacity(launching ? 0 : 1);
                sideScale.setX(1);
                sideScale.setY(1);
                launchView.setVisible(launching);
                launchView.setOpacity(launching ? 1 : 0);
                launchScale.setX(1);
                launchScale.setY(1);
                return;
            }

            if (launching) {
                // PCL: the whole left column (account card + launch button) fades out while zooming to 1.2x
                side.setVisible(true);
                side.setOpacity(1);
                sideScale.setX(1);
                sideScale.setY(1);
                FadeTransition sideFade = new FadeTransition(Duration.millis(220), side);
                sideFade.setToValue(0);
                Timeline sideZoom = new Timeline(
                        new KeyFrame(Duration.ZERO,
                                new KeyValue(sideScale.xProperty(), 1, Interpolator.EASE_IN),
                                new KeyValue(sideScale.yProperty(), 1, Interpolator.EASE_IN)),
                        new KeyFrame(Duration.millis(220),
                                new KeyValue(sideScale.xProperty(), 1.2, Interpolator.EASE_IN),
                                new KeyValue(sideScale.yProperty(), 1.2, Interpolator.EASE_IN)));
                ParallelTransition sideOut = new ParallelTransition(sideFade, sideZoom);
                sideOut.setOnFinished(e -> side.setVisible(false));
                sideOut.play();

                // PCL: the launch view grows from 0.8x to 1x while fading in
                launchView.setVisible(true);
                launchView.setOpacity(0);
                launchScale.setX(0.8);
                launchScale.setY(0.8);
                FadeTransition launchFade = new FadeTransition(Duration.millis(300), launchView);
                launchFade.setToValue(1);
                Timeline launchZoom = new Timeline(
                        new KeyFrame(Duration.ZERO,
                                new KeyValue(launchScale.xProperty(), 0.8, Interpolator.EASE_OUT),
                                new KeyValue(launchScale.yProperty(), 0.8, Interpolator.EASE_OUT)),
                        new KeyFrame(Duration.millis(300),
                                new KeyValue(launchScale.xProperty(), 1, Interpolator.EASE_OUT),
                                new KeyValue(launchScale.yProperty(), 1, Interpolator.EASE_OUT)));
                PauseTransition delay = new PauseTransition(Duration.millis(80));
                delay.setOnFinished(e -> new ParallelTransition(launchFade, launchZoom).play());
                delay.play();
            } else {
                // Reverse animation: the launch view shrinks away, the left column comes back
                FadeTransition launchFade = new FadeTransition(Duration.millis(200), launchView);
                launchFade.setToValue(0);
                Timeline launchZoom = new Timeline(
                        new KeyFrame(Duration.ZERO,
                                new KeyValue(launchScale.xProperty(), 1, Interpolator.EASE_IN),
                                new KeyValue(launchScale.yProperty(), 1, Interpolator.EASE_IN)),
                        new KeyFrame(Duration.millis(200),
                                new KeyValue(launchScale.xProperty(), 0.8, Interpolator.EASE_IN),
                                new KeyValue(launchScale.yProperty(), 0.8, Interpolator.EASE_IN)));
                ParallelTransition launchOut = new ParallelTransition(launchFade, launchZoom);
                launchOut.setOnFinished(e -> launchView.setVisible(false));
                launchOut.play();

                side.setVisible(true);
                side.setOpacity(0);
                sideScale.setX(1.2);
                sideScale.setY(1.2);
                FadeTransition sideFade = new FadeTransition(Duration.millis(300), side);
                sideFade.setToValue(1);
                Timeline sideZoom = new Timeline(
                        new KeyFrame(Duration.ZERO,
                                new KeyValue(sideScale.xProperty(), 1.2, Interpolator.EASE_OUT),
                                new KeyValue(sideScale.yProperty(), 1.2, Interpolator.EASE_OUT)),
                        new KeyFrame(Duration.millis(300),
                                new KeyValue(sideScale.xProperty(), 1, Interpolator.EASE_OUT),
                                new KeyValue(sideScale.yProperty(), 1, Interpolator.EASE_OUT)));
                new ParallelTransition(sideFade, sideZoom).play();
            }
        });

        return holder;
    }

    /// One line of the launch-card info block: the label, a fixed `INFO_ROW_GAP`, then the value.
    /// The gap is row-local on purpose: a shared grid column would size itself from the widest
    /// label and leave a wide hole after the short ones in every language but Chinese.
    private static HBox infoRow(Label label, Label value) {
        label.setAlignment(Pos.CENTER_LEFT);
        // A Label keeps its full text width instead of collapsing to an ellipsis when the row is
        // too narrow; the fitter in `wrap` shrinks the font if a row really does not fit.
        label.setMinWidth(Region.USE_PREF_SIZE);

        value.setMinWidth(0);
        value.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(value, Priority.ALWAYS);

        HBox row = new HBox(INFO_ROW_GAP, label, value);
        row.setAlignment(Pos.CENTER_LEFT);
        row.setFillHeight(false);
        row.setMaxWidth(Double.MAX_VALUE);
        return row;
    }

    /// Width of `text` in the given font, measured without a scene graph (see `refit` in `wrap`).
    private static double textWidth(@Nullable String text, javafx.scene.text.Font font) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        javafx.scene.text.Text node = new javafx.scene.text.Text(text);
        node.setFont(font);
        return node.getLayoutBounds().getWidth();
    }

    /// A scale transform pivoting around the centre of `node`, like PCL's render transform.
    private static Scale centeredScale(Node node, double initial) {
        Scale scale = new Scale(initial, initial, 0, 0);
        Runnable update = () -> {
            javafx.geometry.Bounds bounds = node.getLayoutBounds();
            scale.setPivotX(bounds.getWidth() / 2);
            scale.setPivotY(bounds.getHeight() / 2);
        };
        node.layoutBoundsProperty().addListener((o, a, b) -> update.run());
        update.run();
        return scale;
    }
}
