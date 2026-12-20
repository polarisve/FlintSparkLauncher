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
package org.jackhuang.hmcl.theme;

import javafx.scene.image.Image;
import javafx.scene.image.PixelReader;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;
import org.jetbrains.annotations.Nullable;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Hue-only recolouring for stylesheet text and wallpaper pixels.
public final class ThemeRecolor {

    /// Matches a CSS colour literal (`#rrggbb` or `rgb()/rgba()`).
    private static final Pattern CSS_COLOR = Pattern.compile(
            "#[0-9a-fA-F]{6}\\b|rgba?\\(\\s*\\d+\\s*,\\s*\\d+\\s*,\\s*\\d+\\s*(?:,\\s*[\\d.]+\\s*)?\\)");

    /// Half-width of the hue window around the designed violet that counts as part of the palette.
    private static final double CSS_HUE_WINDOW = 45.0;
    private static final double IMAGE_HUE_WINDOW = 60.0;

    private ThemeRecolor() {
    }

    /// Rotates every violet-family literal of `css` by `shift` degrees.
    ///
    /// Colours outside the designed violet window (success, warning, skin tones, pure white) are
    /// left untouched, and every rotated colour keeps its saturation, lightness and alpha.
    public static String hueShiftCss(String css, double shift) {
        if (shift == 0) {
            return css;
        }
        Matcher matcher = CSS_COLOR.matcher(css);
        StringBuilder out = new StringBuilder(css.length() + 64);
        int last = 0;
        while (matcher.find()) {
            out.append(css, last, matcher.start());
            out.append(shiftCssColor(matcher.group(), shift));
            last = matcher.end();
        }
        out.append(css, last, css.length());
        return out.toString();
    }

    private static String shiftCssColor(String literal, double shift) {
        boolean hex = literal.charAt(0) == '#';
        @Nullable String alphaText = null;
        double r;
        double g;
        double b;
        try {
            if (hex) {
                r = Integer.parseInt(literal.substring(1, 3), 16) / 255.0;
                g = Integer.parseInt(literal.substring(3, 5), 16) / 255.0;
                b = Integer.parseInt(literal.substring(5, 7), 16) / 255.0;
            } else {
                int open = literal.indexOf('(');
                int close = literal.lastIndexOf(')');
                String[] parts = literal.substring(open + 1, close).split(",");
                r = Integer.parseInt(parts[0].trim()) / 255.0;
                g = Integer.parseInt(parts[1].trim()) / 255.0;
                b = Integer.parseInt(parts[2].trim()) / 255.0;
                if (parts.length > 3) {
                    alphaText = parts[3].trim();
                }
            }
        } catch (RuntimeException e) {
            return literal;
        }

        double[] hsl = toHsl(r, g, b);
        if (hsl == null) {
            return literal;
        }
        double hue = hsl[0];
        double saturation = hsl[1];
        double lightness = hsl[2];
        if (hueDistance(hue, Themes.designHue()) > CSS_HUE_WINDOW || saturation < 0.20) {
            return literal;
        }

        int[] rgb = fromHsl(hue + shift, saturation, lightness);
        if (hex) {
            return String.format("#%02X%02X%02X", rgb[0], rgb[1], rgb[2]);
        }
        if (alphaText != null) {
            return "rgba(" + rgb[0] + ", " + rgb[1] + ", " + rgb[2] + ", " + alphaText + ")";
        }
        return "rgb(" + rgb[0] + ", " + rgb[1] + ", " + rgb[2] + ")";
    }

    /// Rotates the violet-family pixels of `image` by `shift` degrees.
    ///
    /// Saturation, brightness and alpha of each pixel are preserved, so gradients, glows and
    /// texture of the artwork stay exactly as drawn.
    public static Image hueShiftImage(@Nullable Image image, double shift) {
        if (image == null || shift == 0) {
            return image;
        }
        int width = (int) Math.round(image.getWidth());
        int height = (int) Math.round(image.getHeight());
        if (width <= 0 || height <= 0) {
            return image;
        }
        @Nullable PixelReader reader = image.getPixelReader();
        if (reader == null) {
            return image;
        }

        WritableImage result = new WritableImage(width, height);
        PixelWriter writer = result.getPixelWriter();
        double designHue = Themes.designHue();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int argb = reader.getArgb(x, y);
                int a = (argb >>> 24) & 0xFF;
                int red = (argb >>> 16) & 0xFF;
                int green = (argb >>> 8) & 0xFF;
                int blue = argb & 0xFF;
                int max = Math.max(red, Math.max(green, blue));
                int min = Math.min(red, Math.min(green, blue));
                if (a == 0 || max == min) {
                    writer.setArgb(x, y, argb);
                    continue;
                }

                double[] hsl = toHsl(red / 255.0, green / 255.0, blue / 255.0);
                if (hsl == null) {
                    writer.setArgb(x, y, argb);
                    continue;
                }
                if (hueDistance(hsl[0], designHue) > IMAGE_HUE_WINDOW || hsl[1] < 0.10) {
                    writer.setArgb(x, y, argb);
                    continue;
                }

                int[] rgb = fromHsl(hsl[0] + shift, hsl[1], hsl[2]);
                writer.setArgb(x, y, (a << 24) | (rgb[0] << 16) | (rgb[1] << 8) | rgb[2]);
            }
        }
        return result;
    }

    /// Returns `{hue in degrees, saturation, lightness}`, or `null` for greyscale input.
    private static double @Nullable [] toHsl(double r, double g, double b) {
        double max = Math.max(r, Math.max(g, b));
        double min = Math.min(r, Math.min(g, b));
        double delta = max - min;
        if (delta < 1e-6) {
            return null;
        }
        double lightness = (max + min) / 2.0;
        double saturation = lightness > 0.5 ? delta / (2.0 - max - min) : delta / (max + min);
        double hue;
        if (max == r) {
            hue = ((g - b) / delta) % 6;
        } else if (max == g) {
            hue = (b - r) / delta + 2;
        } else {
            hue = (r - g) / delta + 4;
        }
        hue *= 60;
        if (hue < 0) {
            hue += 360;
        }
        return new double[]{hue, saturation, lightness};
    }

    private static int[] fromHsl(double hue, double saturation, double lightness) {
        double normalized = hue % 360;
        if (normalized < 0) {
            normalized += 360;
        }
        double c = (1 - Math.abs(2 * lightness - 1)) * saturation;
        double x = c * (1 - Math.abs((normalized / 60) % 2 - 1));
        double m = lightness - c / 2;
        double nr;
        double ng;
        double nb;
        if (normalized < 60) {
            nr = c; ng = x; nb = 0;
        } else if (normalized < 120) {
            nr = x; ng = c; nb = 0;
        } else if (normalized < 180) {
            nr = 0; ng = c; nb = x;
        } else if (normalized < 240) {
            nr = 0; ng = x; nb = c;
        } else if (normalized < 300) {
            nr = x; ng = 0; nb = c;
        } else {
            nr = c; ng = 0; nb = x;
        }
        return new int[]{
                clamp((nr + m) * 255),
                clamp((ng + m) * 255),
                clamp((nb + m) * 255)
        };
    }

    private static int clamp(double value) {
        return Math.max(0, Math.min(255, (int) Math.round(value)));
    }

    private static double hueDistance(double a, double b) {
        double distance = Math.abs(a - b);
        return Math.min(distance, 360 - distance);
    }
}
