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

import javafx.scene.paint.Color;
import org.jetbrains.annotations.NotNullByDefault;

/// Colours painted from Java code, i.e. the ones a stylesheet variable cannot reach.
///
/// The launcher is drawn for a violet palette, so the painted backdrop uses the fixed steps of that
/// palette instead of following the accent: the shell keeps its identity whatever theme colour is
/// picked in the settings, and only the accent driven controls change hue. Everything a stylesheet
/// can express lives in `assets/css/fsl.css` and binds to the `-fsl2-*` variables instead.
@NotNullByDefault
public final class FslPalette {

    /// Top colour of the painted backdrop gradient: the deepest surface step.
    public static final Color BACKDROP_TOP = Color.web("#0C0B18");

    /// Middle colour of the painted backdrop gradient.
    public static final Color BACKDROP_MIDDLE = Color.web("#121027");

    /// Bottom colour of the painted backdrop gradient: the raised surface the content sits on.
    public static final Color BACKDROP_BOTTOM = Color.web("#1A1640");

    private FslPalette() {
    }
}
