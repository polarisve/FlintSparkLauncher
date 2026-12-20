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

import javafx.animation.AnimationTimer;
import javafx.beans.InvalidationListener;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.RadialGradient;
import javafx.scene.paint.Stop;
import org.jackhuang.hmcl.setting.LauncherSettings;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.theme.LauncherBackground;
import org.jackhuang.hmcl.theme.Themes;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// Animated backdrop for FSL: a dark night-blue gradient with a slowly breathing violet-blue glow.
///
/// The backdrop deliberately contains no starfield or spark particles. The animation only runs
/// while the node is attached to a scene, and falls back to a single static frame when launcher
/// animations are disabled, so it costs nothing on other pages.
@NotNullByDefault
public final class EmberBackground extends Pane {

    /// Canvas the backdrop is painted on; resized with this pane.
    private final Canvas canvas = new Canvas();

    /// Drives the per-frame repaint while the pane is showing.
    private final AnimationTimer timer = new AnimationTimer() {
        @Override
        public void handle(long now) {
            step(now / 1e9);
        }
    };

    /// Creates the backdrop. It is mouse-transparent so it never steals clicks from the page.
    public EmberBackground() {
        getStyleClass().add("fsl-ember-background");
        setMouseTransparent(true);
        getChildren().add(canvas);

        sceneProperty().addListener((obs, oldScene, newScene) -> {
            if (newScene != null && AnimationUtils.isAnimationEnabled()) {
                timer.start();
            } else {
                timer.stop();
            }
        });

        // FSL: an explicitly chosen background picture/paint would otherwise stay invisible on the
        // home page, because this layer paints an opaque gradient on top of it. Blend the gradient
        // over such a background instead of hiding it.
        InvalidationListener backgroundListener = observable -> updateBlendWithThemeBackground();
        Themes.backgroundProperty().addListener(backgroundListener);
        Themes.windowTransparentProperty().addListener(backgroundListener);
        SettingsManager.settings().getThemeAppearanceOverrides().addListener(backgroundListener);
        updateBlendWithThemeBackground();
    }

    /// Lets a user-selected launcher background show through the gradient, and keeps the glass look
    /// while the window itself is made transparent.
    ///
    /// The gradient stays at full strength for the default look; it becomes translucent once the
    /// user picked a background in the appearance settings (otherwise the picture would be covered
    /// by this layer) or when window transparency is enabled (otherwise the desktop behind the
    /// window would never show through, making that switch look broken).
    private void updateBlendWithThemeBackground() {
        @Nullable LauncherBackground background = Themes.backgroundProperty().get();
        boolean userBackground = SettingsManager.settings().getThemeAppearanceOverrides()
                        .contains(LauncherSettings.THEME_APPEARANCE_BACKGROUND)
                && background != null
                && background.opacity() >= 0.001;
        double opacity = 1.0;
        if (userBackground) {
            opacity = 0.55;
        }
        if (Themes.windowTransparentProperty().get()) {
            // Transparent window: this full-window gradient layer must step aside entirely,
            // otherwise it keeps painting an opaque veil over the desktop.
            opacity = 0;
        }
        setOpacity(opacity);
    }

    @Override
    protected void layoutChildren() {
        double w = getWidth(), h = getHeight();
        if (canvas.getWidth() != w || canvas.getHeight() != h) {
            canvas.setWidth(w);
            canvas.setHeight(h);
            // Paint once immediately so a static frame exists even with animations off
            step(System.nanoTime() / 1e9);
        }
    }

    /// Repaints the whole canvas.
    ///
    /// @param time absolute time in seconds, used for the glow pulse
    private void step(double time) {
        double w = canvas.getWidth(), h = canvas.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        GraphicsContext g = canvas.getGraphicsContext2D();

        // Base: the deep violet gradient of the launcher backdrop. The steps are fixed rather than
        // derived from the accent, so the shell keeps its identity whatever theme colour is picked.
        g.setFill(new LinearGradient(0, 0, 0, 1, true, CycleMethod.NO_CYCLE,
                new Stop(0, FslPalette.BACKDROP_TOP),
                new Stop(0.65, FslPalette.BACKDROP_MIDDLE),
                new Stop(1, FslPalette.BACKDROP_BOTTOM)));
        g.fillRect(0, 0, w, h);

        // Breathing glow rising from the bottom-right, where the launch button sits. It is tinted by
        // the theme colour seed, so a custom accent lights up the backdrop instead of leaving a
        // violet halo behind non-violet controls. The default seed keeps the original violet-blue.
        Color glow = Themes.getColorScheme().getPrimaryColorSeed();
        if (glow == null) {
            glow = Color.web("#6F62F5");
        }
        double pulse = 0.5 + 0.5 * Math.sin(time * 0.8);
        g.setFill(new RadialGradient(0, 0, w * 0.78, h * 1.05, Math.max(w, h) * (0.55 + 0.05 * pulse),
                false, CycleMethod.NO_CYCLE,
                new Stop(0, glow.deriveColor(0, 1.05, 1.05, 0.30 + 0.10 * pulse)),
                new Stop(0.45, glow.deriveColor(0, 0.9, 0.72, 0.12)),
                new Stop(1, Color.TRANSPARENT)));
        g.fillRect(0, 0, w, h);

        // Soft counter-light top-left keeps the dark from looking flat. It is a fixed cool blue, the
        // one the violet backdrop was designed with, so it never fights with the theme colour.
        g.setFill(new RadialGradient(0, 0, w * 0.1, -h * 0.1, Math.max(w, h) * 0.6,
                false, CycleMethod.NO_CYCLE,
                new Stop(0, Color.rgb(80, 180, 255).deriveColor(0, 1, 1, 0.08)),
                new Stop(1, Color.TRANSPARENT)));
        g.fillRect(0, 0, w, h);
    }
}
