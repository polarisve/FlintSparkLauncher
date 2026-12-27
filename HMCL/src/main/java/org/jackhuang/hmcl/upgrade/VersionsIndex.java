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
package org.jackhuang.hmcl.upgrade;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The published list of every launcher version, as served by `/fsl/versions.json` in the release
/// bucket (see [Metadata#TENCENT_VERSIONS_URL]).
///
/// The manifest is one small JSON document instead of the bucket's folder listing: a listing sorts
/// names as text, which used to put `2.0.4` before `2.0.36`. Every entry is re-sorted here with
/// [VersionNumber], so the order of the document itself never matters.
///
/// The document contains no download URLs elsewhere, so this is the single source of truth for the
/// version history page.
@NotNullByDefault
public final class VersionsIndex {

    /// Kinds of file published for a version. The enum name lower-cased is the JSON key.
    public enum Kind {
        JAR, EXE, ZIP, META;

        /// The key this kind uses inside `files` of the manifest.
        public String jsonKey() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /// One downloadable file of a version.
    ///
    /// A published version may carry a placeholder entry with `size = 0` and a URL that points to
    /// nothing (the publisher trimmed old installers to save quota). Such an entry exists in the
    /// document but cannot be downloaded, which is what [#available()] reports.
    public record Artifact(long size, @Nullable String url) {
        /// Whether this file can actually be downloaded.
        public boolean available() {
            return size > 0 && url != null && !url.isBlank();
        }
    }

    /// One version of the launcher and the files published for it.
    public record Entry(String version, Map<Kind, Artifact> files) {

        /// The file of `kind`, or `null` when the manifest does not mention it at all.
        public @Nullable Artifact get(Kind kind) {
            return files.get(kind);
        }

        /// Whether `kind` is present and downloadable.
        public boolean has(Kind kind) {
            Artifact artifact = files.get(kind);
            return artifact != null && artifact.available();
        }
    }

    private static final Comparator<Entry> NEWEST_FIRST =
            (a, b) -> VersionNumber.compare(b.version(), a.version());

    /// Guards [#CACHE], so a page opened twice does not fetch the manifest twice at once.
    private static final Object CACHE_LOCK = new Object();

    /// The last successfully parsed manifest; the page renders it while refreshing in background.
    private static volatile @Nullable VersionsIndex cache;

    private final @Nullable String latest;
    private final int count;
    private final long totalBytes;
    private final @Nullable String generatedAt;
    private final List<Entry> versions;

    private VersionsIndex(@Nullable String latest, int count, long totalBytes,
                          @Nullable String generatedAt, List<Entry> versions) {
        this.latest = latest;
        this.count = count;
        this.totalBytes = totalBytes;
        this.generatedAt = generatedAt;
        this.versions = List.copyOf(versions);
    }

    /// The newest published version, or `null` when the manifest does not say (and is empty).
    public @Nullable String latest() {
        return latest;
    }

    /// The number of versions in the manifest.
    public int count() {
        return count;
    }

    /// The sum of every published file, as reported by the manifest.
    public long totalBytes() {
        return totalBytes;
    }

    /// When the manifest was generated, as the raw ISO-8601 text of the publisher.
    public @Nullable String generatedAt() {
        return generatedAt;
    }

    /// Every version, newest first.
    public List<Entry> versions() {
        return versions;
    }

    /// Whether this manifest lists no version at all.
    public boolean isEmpty() {
        return versions.isEmpty();
    }

    /// The cached manifest, or `null` when nothing has been fetched yet.
    public static @Nullable VersionsIndex cached() {
        return cache;
    }

    /// Parses a manifest.
    ///
    /// Every field is read defensively: the publisher may omit `totalBytes` or `generatedAt`, and a
    /// damaged entry is skipped instead of failing the whole page.
    ///
    /// @throws IOException when the text is not a JSON object
    public static VersionsIndex parse(String json) throws IOException {
        JsonObject root;
        try {
            root = JsonUtils.fromNonNullJson(json, JsonObject.class);
        } catch (JsonParseException e) {
            throw new IOException("Malformed versions.json", e);
        }

        String latest = JsonUtils.getString(root, "latest");
        // Sum of every file, several GiB, so it does not fit an int and JsonUtils only reads ints.
        long totalBytes = 0;
        JsonElement totalBytesElement = root.get("totalBytes");
        if (totalBytesElement != null && totalBytesElement.isJsonPrimitive()) {
            try {
                totalBytes = totalBytesElement.getAsLong();
            } catch (NumberFormatException e) {
                LOG.warning("versions.json has an unreadable totalBytes: " + totalBytesElement);
            }
        }
        String generatedAt = JsonUtils.getString(root, "generatedAt");

        List<Entry> entries = new ArrayList<>();
        JsonElement versionsElement = root.get("versions");
        if (versionsElement != null && versionsElement.isJsonArray()) {
            for (JsonElement element : versionsElement.getAsJsonArray()) {
                if (!element.isJsonObject()) {
                    LOG.warning("Skipping a versions.json entry that is not an object: " + element);
                    continue;
                }
                JsonObject object = element.getAsJsonObject();
                String version = JsonUtils.getString(object, "version");
                if (version == null || version.isBlank()) {
                    LOG.warning("Skipping a versions.json entry without a version: " + object);
                    continue;
                }

                Map<Kind, Artifact> files = new EnumMap<>(Kind.class);
                JsonElement filesElement = object.get("files");
                if (filesElement != null && filesElement.isJsonObject()) {
                    JsonObject filesObject = filesElement.getAsJsonObject();
                    for (Kind kind : Kind.values()) {
                        JsonElement fileElement = filesObject.get(kind.jsonKey());
                        if (fileElement == null || !fileElement.isJsonObject()) {
                            continue;
                        }
                        JsonObject file = fileElement.getAsJsonObject();
                        files.put(kind, new Artifact(
                                JsonUtils.getInt(file, "size", 0),
                                JsonUtils.getString(file, "url")));
                    }
                } else {
                    LOG.warning("versions.json entry " + version + " has no files object");
                }

                entries.add(new Entry(version, files));
            }
        } else {
            LOG.warning("versions.json has no versions array");
        }

        // The publisher already sorts numerically, but sorting here keeps the page correct even if a
        // future generator sorts textually again.
        entries.sort(NEWEST_FIRST);

        if (totalBytes <= 0) {
            long sum = 0;
            for (Entry entry : entries) {
                for (Artifact artifact : entry.files().values()) {
                    if (artifact.size() > 0) {
                        sum += artifact.size();
                    }
                }
            }
            totalBytes = sum;
        }

        if (latest == null || latest.isBlank()) {
            latest = entries.isEmpty() ? null : entries.get(0).version();
        }

        int count = JsonUtils.getInt(root, "count", 0);
        if (count <= 0) {
            count = entries.size();
        }

        return new VersionsIndex(latest, count, totalBytes, generatedAt, entries);
    }

    /// Downloads and parses the manifest.
    ///
    /// Runs on the IO scheduler; the returned future completes on the same thread, so callers on the
    /// JavaFX thread must hop back with [Schedulers#javafx()].
    public static CompletableFuture<VersionsIndex> fetchAsync() {
        return CompletableFuture.supplyAsync(() -> {
            String url = Metadata.TENCENT_VERSIONS_URL;
            if (url.isEmpty()) {
                throw new IllegalStateException("No release bucket is configured");
            }
            try {
                VersionsIndex index = parse(NetworkUtils.doGet(url));
                synchronized (CACHE_LOCK) {
                    cache = index;
                }
                return index;
            } catch (IOException e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }, Schedulers.io());
    }
}
