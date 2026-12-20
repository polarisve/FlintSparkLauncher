/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2026 huangyuhui <huanghongxun2008@126.com> and contributors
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

import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Pins the effective launcher visibility for a brand new profile and for profiles that already stored a value.
///
/// A profile that has never stored `launcherVisibility` must keep the launcher visible after the game starts,
/// while a profile that already stored a value keeps that stored value after upgrading.
@NotNullByDefault
public final class LauncherVisibilityDefaultTest {
    /// Builds a fresh preset with a fixed identifier.
    private static GameSettings.Preset newPreset() {
        return new GameSettings.Preset(
                GameSettingsPresetID.parse("game-settings-preset:123e4567-e89b-12d3-a456-426614174000"));
    }

    /// A profile that has never stored anything keeps the launcher visible after the game starts.
    @Test
    public void freshProfileDefaultsToKeep() {
        GameSettings.Preset preset = newPreset();

        assertEquals(LauncherVisibility.KEEP, GameSettings.resolve(preset, new GameSettings.Instance())
                .getInheritable(GameSettings::launcherVisibilityProperty));
    }

    /// A profile without an instance keeps the launcher visible after the game starts.
    @Test
    public void freshProfileWithoutInstanceDefaultsToKeep() {
        GameSettings.Preset preset = newPreset();

        assertEquals(LauncherVisibility.KEEP, GameSettings.resolve(preset, null)
                .getInheritable(GameSettings::launcherVisibilityProperty));
    }

    /// A profile that already stored HIDE keeps hiding the launcher after an upgrade.
    @Test
    public void storedHideIsPreserved() {
        GameSettings.Preset preset = newPreset();
        preset.launcherVisibilityProperty().setValue(LauncherVisibility.HIDE);

        GameSettings.Preset reloaded = JsonUtils.GSON.fromJson(
                JsonUtils.GSON.toJson(preset, GameSettings.Preset.class), GameSettings.Preset.class);

        assertEquals(LauncherVisibility.HIDE, GameSettings.resolve(reloaded, new GameSettings.Instance())
                .getInheritable(GameSettings::launcherVisibilityProperty));
    }

    /// An instance-level override keeps winning over the preset value.
    @Test
    public void instanceOverrideWins() {
        GameSettings.Preset preset = newPreset();
        GameSettings.Instance instance = new GameSettings.Instance();
        instance.launcherVisibilityProperty().setValue(LauncherVisibility.HIDE);
        instance.getOverrideProperties().add(GameSettings.PROPERTY_LAUNCHER_VISIBILITY);

        assertEquals(LauncherVisibility.HIDE, GameSettings.resolve(preset, instance)
                .getInheritable(GameSettings::launcherVisibilityProperty));
    }
}
