/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2021  huangyuhui <huanghongxun2008@126.com> and contributors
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
package org.jackhuang.hmcl.addon;

import org.jackhuang.hmcl.addon.repository.CurseForgeRemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public record RemoteAddon(String slug, String author, String title, String description, List<String> categories,
                          String pageUrl, String iconUrl, IAddon data, @Nullable Type type) {

    public static final RemoteAddon BROKEN = new RemoteAddon("", "", "RemoteAddon.BROKEN", "", Collections.emptyList(), "", "", new IAddon() {
        @Override
        public List<RemoteAddon> loadDependencies(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException {
            throw new IOException();
        }

        @Override
        public Stream<Version> loadVersions(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException {
            throw new IOException();
        }
    }, Type.MOD);

    public enum VersionType {
        Release,
        Beta,
        Alpha
    }

    public enum DependencyType {
        REQUIRED,
        OPTIONAL,
        EMBEDDED,
        INCOMPATIBLE,
        BROKEN
    }

    public static final class Dependency {
        private static Dependency BROKEN_DEPENDENCY = null;

        private final DependencyType type;

        private final @Nullable Source source;

        private final @Nullable String id;

        /// FSL: the exact version of the dependency the depending file was built against
        /// (Modrinth's `version_id`). When it is known, that version must be used instead of
        /// picking the newest file of the dependency project.
        private final @Nullable String versionId;

        /// FSL: the version range declared for the dependency (e.g. `>=1.2 <1.3`, `1.2.x`), used
        /// when the depending file only names the project but constrains its version.
        private final @Nullable String versionRange;

        private transient RemoteAddon remoteAddon = null;

        private Dependency(DependencyType type, @Nullable Source source, @Nullable String id,
                           @Nullable String versionId, @Nullable String versionRange) {
            this.type = type;
            this.source = source;
            this.id = id;
            this.versionId = versionId == null || versionId.isBlank() ? null : versionId.trim();
            this.versionRange = versionRange == null || versionRange.isBlank() ? null : versionRange.trim();
        }

        public static Dependency ofGeneral(DependencyType type, Source source, String id) {
            return ofVersioned(type, source, id, null, null);
        }

        /// FSL: a dependency that also carries the version (or version range) the depending
        /// file declared for it.
        public static Dependency ofVersioned(DependencyType type, Source source, String id,
                                             @Nullable String versionId, @Nullable String versionRange) {
            if (type == DependencyType.BROKEN) {
                return ofBroken();
            } else {
                return new Dependency(type, source, id, versionId, versionRange);
            }
        }

        public static Dependency ofBroken() {
            if (BROKEN_DEPENDENCY == null) {
                BROKEN_DEPENDENCY = new Dependency(DependencyType.BROKEN, null, null, null, null);
            }
            return BROKEN_DEPENDENCY;
        }

        public DependencyType getType() {
            return this.type;
        }

        @Nullable
        public Source getSource() {
            return this.source;
        }

        @Nullable
        public String getId() {
            return this.id;
        }

        /// FSL: the exact version declared for this dependency, or null when only the project is named.
        @Nullable
        public String getVersionId() {
            return this.versionId;
        }

        /// FSL: the version range declared for this dependency, or null when nothing is declared.
        @Nullable
        public String getVersionRange() {
            return this.versionRange;
        }

        /// FSL: whether the depending file says anything about which version it needs.
        public boolean hasVersionConstraint() {
            return this.versionId != null || this.versionRange != null;
        }

        public RemoteAddon load(DownloadProvider downloadProvider) throws IOException {
            if (this.remoteAddon == null) {
                if (this.type == DependencyType.BROKEN) {
                    this.remoteAddon = RemoteAddon.BROKEN;
                } else {
                    this.remoteAddon = this.source.getRepository().resolveDependency(downloadProvider, this.id);
                }
            }
            return this.remoteAddon;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;

            Dependency that = (Dependency) o;

            if (type != that.type) return false;
            if (source != that.source) return false;
            return id.equals(that.id);
        }

        @Override
        public int hashCode() {
            int result = type.hashCode();
            result = 31 * result + source.hashCode();
            result = 31 * result + id.hashCode();
            return result;
        }
    }

    public enum Source {
        CURSEFORGE(CurseForgeRemoteAddonRepository.getInstance()),
        MODRINTH(ModrinthRemoteAddonRepository.getInstance());

        private final RemoteAddonRepository repo;

        @NotNull
        public RemoteAddonRepository getRepository() {
            return repo;
        }

        Source(RemoteAddonRepository repo) {
            this.repo = repo;
        }
    }

    public enum Type {
        MOD,
        MODPACK,
        RESOURCE_PACK,
        SHADER_PACK,
        WORLD,
        /// FSL: data packs, installed into a world's `datapacks` folder
        DATAPACK,
        CUSTOMIZATION
    }

    public interface IAddon {
        List<RemoteAddon> loadDependencies(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException;

        Stream<Version> loadVersions(RemoteAddonRepository repo, DownloadProvider downloadProvider) throws IOException;
    }

    public record Version(RemoteAddon.Source source, String versionId, String projectId, String name, String version,
                          Instant datePublished, VersionType versionType, File file, List<Dependency> dependencies,
                          List<String> gameVersions, List<AddonLoader> loaders) {
    }

    public record File(Map<String, String> hashes, String url, String filename) {

        public FileDownloadTask.IntegrityCheck getIntegrityCheck() {
            if (hashes.containsKey("md5")) {
                return new FileDownloadTask.IntegrityCheck("MD5", hashes.get("md5"));
            } else if (hashes.containsKey("sha1")) {
                return new FileDownloadTask.IntegrityCheck("SHA-1", hashes.get("sha1"));
            } else if (hashes.containsKey("sha256")) {
                return new FileDownloadTask.IntegrityCheck("SHA-256", hashes.get("sha256"));
            } else if (hashes.containsKey("sha512")) {
                return new FileDownloadTask.IntegrityCheck("SHA-512", hashes.get("sha512"));
            } else {
                return null;
            }
        }
    }
}
