/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2025 huangyuhui <huanghongxun2008@126.com> and contributors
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
package org.jackhuang.hmcl.setting;

import javafx.beans.binding.Bindings;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.scene.Scene;
import javafx.scene.paint.Color;
import org.glavo.monetfx.Brightness;
import org.glavo.monetfx.ColorRole;
import org.glavo.monetfx.ColorScheme;
import org.glavo.monetfx.ColorStyle;
import org.jackhuang.hmcl.theme.ThemeColor;
import org.jackhuang.hmcl.theme.ThemeRecolor;
import org.jackhuang.hmcl.theme.Themes;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;

/**
 * @author Glavo
 */
public final class StyleSheets {
    private static final int FONT_STYLE_SHEET_INDEX = 0;
    private static final int THEME_STYLE_SHEET_INDEX = 1;
    private static final int BRIGHTNESS_SHEET_INDEX = 2;
    private static final int FSL_SHEET_INDEX = 4;
    private static final int FSL_UI_SHEET_INDEX = 5;

    /// Colours the shell keeps frozen at the violet values it was designed with, whatever accent is
    /// selected: the surfaces, the text and outline family, the secondary container, tertiary, error
    /// and the inverse pair. Only the primary family follows the theme colour, see
    /// [#FSL_LEGACY_PRIMARY_ROLES].
    private static final Map<ColorRole, Color> FSL_PINNED_ROLES = Map.ofEntries(
            Map.entry(ColorRole.SURFACE, Color.web("#14111D")),
            Map.entry(ColorRole.SURFACE_BRIGHT, Color.web("#3A3252")),
            Map.entry(ColorRole.SURFACE_VARIANT, Color.web("#2F2843")),
            Map.entry(ColorRole.SURFACE_CONTAINER_LOWEST, Color.web("#100D18")),
            Map.entry(ColorRole.SURFACE_CONTAINER_LOW, Color.web("#1D1929")),
            Map.entry(ColorRole.SURFACE_CONTAINER, Color.web("#221D31")),
            Map.entry(ColorRole.SURFACE_CONTAINER_HIGH, Color.web("#2F2843")),
            Map.entry(ColorRole.SURFACE_CONTAINER_HIGHEST, Color.web("#372F4E")),
            Map.entry(ColorRole.ON_SURFACE, Color.web("#F3F0FF")),
            Map.entry(ColorRole.ON_SURFACE_VARIANT, Color.web("#F3F0FF")),
            Map.entry(ColorRole.OUTLINE, Color.web("#5A4D80")),
            Map.entry(ColorRole.OUTLINE_VARIANT, Color.web("#3C3358")),
            Map.entry(ColorRole.SECONDARY_CONTAINER, Color.web("#352C52")),
            Map.entry(ColorRole.ON_SECONDARY_CONTAINER, Color.web("#F3F0FF")),
            Map.entry(ColorRole.TERTIARY, Color.web("#5EEAD4")),
            Map.entry(ColorRole.ERROR, Color.web("#FB7185")),
            Map.entry(ColorRole.ERROR_CONTAINER, Color.web("#4A1D2A")),
            Map.entry(ColorRole.ON_ERROR_CONTAINER, Color.web("#FFE4E8")),
            Map.entry(ColorRole.INVERSE_SURFACE, Color.web("#F3F0FF")),
            Map.entry(ColorRole.INVERSE_ON_SURFACE, Color.web("#1D1929")),
            Map.entry(ColorRole.INVERSE_PRIMARY, Color.web("#6D5DF5")));

    /// The accent seed the pinned palette above was tuned against.
    private static final Color FSL_DESIGN_SEED = Color.web("#6F62F5");

    /// The primary family used while the accent still is [#FSL_DESIGN_SEED]: the violet ramp the
    /// pinned colours were designed together with.
    private static final Map<ColorRole, Color> FSL_LEGACY_PRIMARY_ROLES = Map.of(
            ColorRole.PRIMARY, Color.web("#A78BFA"),
            ColorRole.ON_PRIMARY, Color.web("#160F2B"),
            ColorRole.PRIMARY_CONTAINER, Color.web("#3B2F63"),
            ColorRole.ON_PRIMARY_CONTAINER, Color.web("#EDE6FF"),
            ColorRole.SURFACE_TINT, Color.web("#A78BFA"),
            ColorRole.INVERSE_PRIMARY, Color.web("#6D5DF5"));

    /// Returns the colour a role has to be emitted with.
    ///
    /// Every role listed in [#FSL_PINNED_ROLES] keeps its fixed violet value, so the shell looks the
    /// same for every accent. The remaining roles, i.e. the primary family, are taken from the live
    /// Monet palette generated from the accent picked in the settings, and fall back to the hand
    /// tuned violet ramp in [#FSL_LEGACY_PRIMARY_ROLES] while the default seed is selected.
    private static Color resolveRoleColor(ColorScheme scheme, ColorRole role) {
        Color pinned = FSL_PINNED_ROLES.get(role);
        if (pinned != null) {
            return pinned;
        }

        if (usesLegacyPrimary(scheme)) {
            Color legacy = FSL_LEGACY_PRIMARY_ROLES.get(role);
            if (legacy != null) {
                return legacy;
            }
        }

        return scheme.getColor(role);
    }

    /// Whether the selected accent still is the default violet seed, in which case the hand tuned
    /// violet primary ramp is used instead of the generated one.
    private static boolean usesLegacyPrimary(ColorScheme scheme) {
        Color seed = scheme.getPrimaryColorSeed();
        return seed != null && seed.equals(FSL_DESIGN_SEED);
    }

    private static final ObservableList<String> stylesheets;

    private static String toStyleSheetUri(String styleSheet) {
        return "data:text/css;charset=UTF-8;base64," + Base64.getEncoder().encodeToString(styleSheet.getBytes(StandardCharsets.UTF_8));
    }

    private static String getFontStyleSheet() {
        final String defaultCss = "/assets/css/font.css";
        final FontManager.FontReference font = FontManager.getFont();

        if (font == null || "System".equals(font.family()))
            return defaultCss;

        String fontFamily = font.family();
        String style = font.style();
        String weight = null;
        String posture = null;

        if (style != null) {
            style = style.toLowerCase(Locale.ROOT);

            if (style.contains("thin"))
                weight = "100";
            else if (style.contains("extralight") || style.contains("extra light") || style.contains("ultralight") | style.contains("ultra light"))
                weight = "200";
            else if (style.contains("medium"))
                weight = "500";
            else if (style.contains("semibold") || style.contains("semi bold") || style.contains("demibold") || style.contains("demi bold"))
                weight = "600";
            else if (style.contains("extrabold") || style.contains("extra bold") || style.contains("ultrabold") || style.contains("ultra bold"))
                weight = "800";
            else if (style.contains("black") || style.contains("heavy"))
                weight = "900";
            else if (style.contains("light"))
                weight = "lighter";
            else if (style.contains("bold"))
                weight = "bold";

            posture = style.contains("italic") || style.contains("oblique") ? "italic" : null;
        }

        StringBuilder builder = new StringBuilder();
        builder.append(".root {");
        builder.append("-fx-font-family:\"").append(fontFamily).append("\";");

        if (weight != null)
            builder.append("-fx-font-weight:").append(weight).append(";");

        if (posture != null)
            builder.append("-fx-font-style:").append(posture).append(";");

        builder.append('}');

        return toStyleSheetUri(builder.toString());
    }

    private static String getBrightnessStyleSheet() {
        return Themes.getColorScheme().getBrightness() == Brightness.LIGHT
                ? "/assets/css/brightness-light.css"
                : "/assets/css/brightness-dark.css";
    }

    private static void addColor(StringBuilder builder, String name, Color color) {
        builder.append("  ").append(name)
                .append(": ").append(ThemeColor.getColorDisplayName(color)).append(";\n");
    }

    private static void addColor(StringBuilder builder, String name, Color color, double opacity) {
        builder.append("  ").append(name)
                .append(": ").append(ThemeColor.getColorDisplayNameWithOpacity(color, opacity)).append(";\n");
    }

    private static void addColor(StringBuilder builder, ColorScheme scheme, ColorRole role, double opacity) {
        builder.append("  ").append(role.getVariableName()).append("-transparent-%02d".formatted((int) (100 * opacity)))
                .append(": ").append(ThemeColor.getColorDisplayNameWithOpacity(resolveRoleColor(scheme, role), opacity))
                .append(";\n");
    }

    /// Emits the tinted variants (`-monet-primary-transparent-16`, ...) of a role at the given
    /// opacity percentages. The shipped stylesheets look these names up, so they have to be derived
    /// from the live scheme instead of being spelled out as literals.
    private static void addTints(StringBuilder builder, ColorScheme scheme, ColorRole role, int... opacities) {
        for (int opacity : opacities) {
            builder.append("  ").append(role.getVariableName()).append("-transparent-%02d".formatted(opacity))
                    .append(": ").append(ThemeColor.getColorDisplayNameWithOpacity(resolveRoleColor(scheme, role), opacity / 100.0))
                    .append(";\n");
        }
    }

    private static String getThemeStyleSheet() {
        ColorScheme scheme = Themes.getColorScheme();

        StringBuilder builder = new StringBuilder();
        builder.append("* {\n");
        for (ColorRole colorRole : ColorRole.ALL) {
            addColor(builder, colorRole.getVariableName(), resolveRoleColor(scheme, colorRole));
        }

        addColor(builder, "-monet-primary-seed", scheme.getPrimaryColorSeed());

        addColor(builder, scheme, ColorRole.PRIMARY, 0.5);
        addColor(builder, scheme, ColorRole.PRIMARY, 0.8);
        addColor(builder, scheme, ColorRole.SECONDARY_CONTAINER, 0.5);
        addColor(builder, scheme, ColorRole.SURFACE, 0.5);
        addColor(builder, scheme, ColorRole.SURFACE, 0.8);
        addColor(builder, scheme, ColorRole.SURFACE_CONTAINER_LOW, 0.8);
        addColor(builder, scheme, ColorRole.SECONDARY_CONTAINER, 0.8);
        addColor(builder, scheme, ColorRole.INVERSE_SURFACE, 0.8);

        // Tints looked up by fsl.css / fsl-ui.css / root.css. Every one of them is derived from the
        // scheme, which is what makes a custom accent reach buttons, check boxes, sliders and lists.
        addTints(builder, scheme, ColorRole.PRIMARY,
                3, 6, 8, 10, 14, 16, 18, 20, 22, 28, 30, 32, 35, 45, 50, 55, 75, 80);
        addTints(builder, scheme, ColorRole.ON_PRIMARY, 18, 75);
        addTints(builder, scheme, ColorRole.TERTIARY, 7, 45);
        addTints(builder, scheme, ColorRole.ERROR, 12, 16, 55, 75);
        addTints(builder, scheme, ColorRole.OUTLINE, 40);
        addTints(builder, scheme, ColorRole.ON_SURFACE, 80);
        addTints(builder, scheme, ColorRole.ON_SURFACE_VARIANT, 38, 80);
        addTints(builder, scheme, ColorRole.SURFACE, 45, 50, 62, 72, 80, 85, 95);
        addTints(builder, scheme, ColorRole.SURFACE_CONTAINER, 18, 55, 72, 75);
        addTints(builder, scheme, ColorRole.SURFACE_CONTAINER_LOW, 55, 72, 80, 86);
        addTints(builder, scheme, ColorRole.SURFACE_CONTAINER_HIGH, 85, 95);
        addTints(builder, scheme, ColorRole.SURFACE_CONTAINER_LOWEST, 70);
        addTints(builder, scheme, ColorRole.SECONDARY_CONTAINER, 50, 80);
        addTints(builder, scheme, ColorRole.INVERSE_SURFACE, 80);

        builder.append("}\n");
        return toStyleSheetUri(builder.toString());
    }
    /// Returns the stylesheet to use for the FSL visual layer.
    ///
    /// The shipped file references the generated `-monet-*` palette for every colour it paints, so
    /// it can be used byte for byte: the accent picked in the settings reaches the shell through the
    /// generated variables rather than through literal colour values.
    private static String getRecoloredStyleSheet(String resource) {
        return resource;
    }
    public static void init(Scene scene) {
        Bindings.bindContent(scene.getStylesheets(), stylesheets);
    }

    private StyleSheets() {
    }
    static {
        String[] array = new String[]{
                getFontStyleSheet(),
                getThemeStyleSheet(),
                getBrightnessStyleSheet(),
                "/assets/css/root.css",
                // FSL visual layer, must stay after root.css so it overrides it
                getRecoloredStyleSheet("/assets/css/fsl.css"),
                // FSL design system v2 (new shell and fsl-* components)
                getRecoloredStyleSheet("/assets/css/fsl-ui.css")
        };
        stylesheets = FXCollections.observableList(Arrays.asList(array));

        FontManager.fontProperty().addListener(o -> stylesheets.set(FONT_STYLE_SHEET_INDEX, getFontStyleSheet()));
        Themes.colorSchemeProperty().addListener(o -> {
            stylesheets.set(THEME_STYLE_SHEET_INDEX, getThemeStyleSheet());
            stylesheets.set(BRIGHTNESS_SHEET_INDEX, getBrightnessStyleSheet());
            stylesheets.set(FSL_SHEET_INDEX, getRecoloredStyleSheet("/assets/css/fsl.css"));
            stylesheets.set(FSL_UI_SHEET_INDEX, getRecoloredStyleSheet("/assets/css/fsl-ui.css"));
        });
    }

}
