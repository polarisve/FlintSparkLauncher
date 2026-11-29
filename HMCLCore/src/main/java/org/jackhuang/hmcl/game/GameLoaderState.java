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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/// Keeps the installed mod-loader patches of an instance in a side-car file next to the version
/// json, so the loader survives a rewrite of the version json by another launcher.
///
/// FSL stores installed mod loaders as `patches` inside `versions/<id>/<id>.json`. That file is
/// shared with the official launcher, which re-generates the metadata of the versions it manages
/// (the 26.x generation does so with `jre_manifest.json` / `default-user-jvm` arguments) and
/// therefore silently drops the `patches` section. Without a second source of truth the instance
/// looks like a plain vanilla instance after a restart and the loader has to be reinstalled.
///
/// The record written here contains only the loader patches plus the Minecraft version needed to
/// rebuild the game patch, so it stays valid for every game version format (`1.x` and `26.x`).
@NotNullByDefault
public final class GameLoaderState {

    private static final Logger LOG = Logger.getLogger(GameLoaderState.class.getName());

    /// Name of the side-car file stored in the instance directory.
    public static final String FILE_NAME = "fsl-loader-state.json";

    /// Version of the side-car file format.
    public static final int SCHEMA_VERSION = 1;

    private GameLoaderState() {
    }

    /// Returns the side-car file belonging to the given version json.
    public static Path getStateFile(Path manifestFile) {
        return manifestFile.resolveSibling(FILE_NAME);
    }

    /// Returns the mod loader patches stored in the given manifest.
    public static List<GameInstancePatch> getLoaderPatches(GameInstanceManifest manifest) {
        List<GameInstancePatch> result = new ArrayList<>();
        for (GameInstancePatch patch : manifest.getPatches()) {
            @Nullable String patchId = patch.id();
            if (patchId == null) {
                continue;
            }

            @Nullable GameComponentType type = GameComponentType.fromPatchId(patchId);
            if (type != null && type.isModLoader()) {
                result.add(patch);
            }
        }
        return result;
    }

    /// Writes (or removes) the side-car record for the given manifest.
    ///
    /// Failures are only logged: persisting the version json itself must never fail because of an
    /// optional redundancy record.
    public static void write(Path manifestFile, GameInstanceManifest manifest) {
        try {
            Path stateFile = getStateFile(manifestFile);
            List<GameInstancePatch> loaderPatches = getLoaderPatches(manifest);
            if (loaderPatches.isEmpty()) {
                Files.deleteIfExists(stateFile);
                if (Files.exists(stateFile)) {
                    // Some file systems keep the directory entry of a just-written file alive while
                    // another process (usually a virus scanner) still holds a handle to it. The
                    // deletion then only takes effect later, so overwrite the record with an empty
                    // patch list to make sure the uninstalled loader is not resurrected.
                    writeRecord(stateFile, manifest, List.of());
                }
                return;
            }

            writeRecord(stateFile, manifest, loaderPatches);
        } catch (Throwable e) {
            LOG.log(Level.WARNING, "Failed to persist mod loader state for " + manifestFile, e);
        }
    }

    private static void writeRecord(Path stateFile, GameInstanceManifest manifest,
                                    List<GameInstancePatch> loaderPatches) throws IOException {
        JsonObject json = new JsonObject();
        json.addProperty("schema", SCHEMA_VERSION);

        @Nullable GameInstancePatch gamePatch = manifest.findPatch(GameComponentType.GAME);
        if (gamePatch != null && gamePatch.version() != null) {
            json.addProperty("gameVersion", gamePatch.version());
        }

        JsonArray patches = new JsonArray();
        for (GameInstancePatch patch : loaderPatches) {
            patches.add(patch.toJsonObject());
        }
        json.add("patches", patches);

        Files.writeString(stateFile, JsonUtils.GSON.toJson(json));
    }

    /// Restores the mod loader patches of the given manifest from the side-car record.
    ///
    /// The manifest is returned unchanged when it already carries a loader patch, when no readable
    /// side-car record exists, or when the record cannot be applied to this instance.
    public static GameInstanceManifest restore(Path manifestFile, GameInstanceManifest manifest) {
        try {
            if (!getLoaderPatches(manifest).isEmpty()) {
                return manifest;
            }

            Path stateFile = getStateFile(manifestFile);
            if (!Files.isRegularFile(stateFile)) {
                return manifest;
            }

            JsonObject json = JsonUtils.GSON.fromJson(Files.readString(stateFile), JsonObject.class);
            if (json == null || !json.has("patches") || !json.get("patches").isJsonArray()) {
                return manifest;
            }

            @Nullable String gameVersion = null;
            JsonElement versionElement = json.get("gameVersion");
            if (versionElement != null && versionElement.isJsonPrimitive()) {
                gameVersion = versionElement.getAsString();
            }

            // A mod loader can only be attached to a root manifest that owns a game patch.
            GameInstanceManifest working = manifest.isModifiable() ? manifest : manifest.asModifiable(gameVersion);
            if (!working.isModifiable()) {
                return manifest;
            }

            List<GameInstancePatch> restored = new ArrayList<>();
            for (JsonElement element : json.getAsJsonArray("patches")) {
                if (!element.isJsonObject()) {
                    continue;
                }

                GameInstancePatch patch = GameInstancePatch.fromJson(element.getAsJsonObject());
                @Nullable String patchId = patch.id();
                if (patchId == null) {
                    continue;
                }

                @Nullable GameComponentType type = GameComponentType.fromPatchId(patchId);
                if (type == null || !type.isModLoader() || working.findPatch(type) != null) {
                    continue;
                }

                restored.add(patch);
            }

            if (restored.isEmpty()) {
                return manifest;
            }

            GameInstanceManifest result = working;
            for (GameInstancePatch patch : restored) {
                result = result.addPatch(patch);
            }

            return result.reconstructByPatches();
        } catch (Throwable e) {
            LOG.log(Level.WARNING, "Failed to restore mod loader state for " + manifestFile, e);
            return manifest;
        }
    }
}
