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
package org.jackhuang.hmcl.game;

import com.google.gson.JsonObject;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests the mod loader side-car record that keeps a loader alive across version json rewrites.
@NotNullByDefault
public final class GameLoaderStateTest {

    /// A rewritten vanilla metadata file, as produced by a launcher that does not know FSL patches.
    private static final String VANILLA_26_2 = """
            {"id":"26.2","root":true,"type":"release","mainClass":"net.minecraft.client.main.Main",
             "patches":[{"id":"game","version":"26.2","priority":0}]}
            """;

    private static final String FABRIC_PATCH = """
            {"id":"fabric","version":"0.20.1","priority":30000,
             "mainClass":"net.fabricmc.loader.impl.launch.knot.KnotClient"}
            """;

    private static GameInstanceManifest parse(String json) {
        GameInstanceManifest manifest = JsonUtils.fromJson(json, GameInstanceManifest.class);
        assertNotNull(manifest);
        return manifest;
    }

    /// Restores the installed loader after another launcher replaced the version json.
    @Test
    public void testRestoresLoaderAfterExternalRewrite(@TempDir Path tempDirectory) throws IOException {
        Path json = tempDirectory.resolve("26.2.json");
        Files.writeString(json, VANILLA_26_2);

        GameInstanceManifest vanilla = parse(VANILLA_26_2);
        GameInstancePatch fabric = GameInstancePatch.fromJson(
                Objects.requireNonNull(JsonUtils.fromJson(FABRIC_PATCH, JsonObject.class)));
        GameInstanceManifest installed = vanilla.addPatch(fabric).reconstructByPatches();
        assertNotNull(installed.findPatch(GameComponentType.FABRIC));

        GameLoaderState.write(json, installed);
        assertTrue(Files.isRegularFile(GameLoaderState.getStateFile(json)));

        // The shared version json is rewritten by another launcher, dropping the patches section.
        Files.writeString(json, VANILLA_26_2);

        GameInstanceManifest reloaded = GameLoaderState.restore(json, parse(Files.readString(json)));
        GameInstancePatch restored = reloaded.findPatch(GameComponentType.FABRIC);
        assertNotNull(restored);
        assertEquals("0.20.1", restored.version());
        assertEquals("26.2", reloaded.id().id());
        assertNotNull(reloaded.findPatch(GameComponentType.GAME));
    }

    /// Removes the side-car record once the loader is uninstalled on purpose.
    @Test
    public void testRemovesStateWhenLoaderUninstalled(@TempDir Path tempDirectory) throws IOException {
        Path json = tempDirectory.resolve("1.21.1.json");
        Files.writeString(json, VANILLA_26_2);

        GameInstanceManifest vanilla = parse(VANILLA_26_2);
        GameLoaderState.write(json, vanilla.addPatch(GameInstancePatch.fromJson(
                Objects.requireNonNull(JsonUtils.fromJson(FABRIC_PATCH, JsonObject.class)))).reconstructByPatches());
        assertTrue(Files.isRegularFile(GameLoaderState.getStateFile(json)));

        GameLoaderState.write(json, vanilla);

        // Uninstalling the loader must not resurrect it on the next start. Some file systems keep
        // the directory entry alive for a moment after the deletion, so the record is additionally
        // overwritten with an empty patch list; both paths must leave nothing to restore.
        assertTrue(GameLoaderState.getLoaderPatches(vanilla).isEmpty());
        assertNull(GameLoaderState.restore(json, parse(VANILLA_26_2)).findPatch(GameComponentType.FABRIC));
    }

    /// Keeps the manifest untouched when no side-car record exists.
    @Test
    public void testRestoreWithoutStateIsNoop(@TempDir Path tempDirectory) throws IOException {
        Path json = tempDirectory.resolve("26.3.json");
        Files.writeString(json, VANILLA_26_2);

        GameInstanceManifest restored = GameLoaderState.restore(json, parse(VANILLA_26_2));
        assertNull(restored.findPatch(GameComponentType.FABRIC));
        assertEquals("26.2", restored.id().id());
    }
}
