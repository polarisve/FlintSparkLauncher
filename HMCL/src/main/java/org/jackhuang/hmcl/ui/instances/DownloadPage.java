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
package org.jackhuang.hmcl.ui.instances;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXDialogLayout;
import javafx.beans.binding.Bindings;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import org.jackhuang.hmcl.addon.AddonLoader;
import org.jackhuang.hmcl.addon.AddonProjectInfo;
import org.jackhuang.hmcl.addon.AddonProjectInfoRegistry;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.addon.mod.ModLoaderType;
import org.jackhuang.hmcl.addon.RemoteAddon;
import org.jackhuang.hmcl.addon.RemoteAddonRepository;
import org.jackhuang.hmcl.addon.repository.ModrinthRemoteAddonRepository;
import org.jackhuang.hmcl.task.FileDownloadTask;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.SVGContainer;
import org.jackhuang.hmcl.ui.construct.*;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.util.*;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.versioning.GameVersionNumber;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.ui.FXUtils.onEscPressed;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public class DownloadPage extends Control implements DecoratorPage {

    /// FSL: upper bound of mods a single one-click install is allowed to pull in.
    private static final int MAX_AUTO_DEPENDENCIES = 30;
    /// FSL: upper bound of how many levels of "dependency of a dependency" are walked. It is a pure
    /// safety net -- a declaration loop is already impossible (every project is looked at once) and
    /// the count bound above stops the walk far earlier. Reaching it is reported all the same, so
    /// nothing is dropped without a word.
    private static final int MAX_DEPENDENCY_DEPTH = 32;
    /// FSL: links to other projects inside an author's description, used only as a hint.
    private static final Pattern MODRINTH_PROJECT_LINK =
            Pattern.compile("modrinth\\.com/(?:mod|plugin|datapack|shader|resourcepack)/([A-Za-z0-9_\\-]+)");

    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>();
    private final BooleanProperty loaded = new SimpleBooleanProperty(false);
    private final BooleanProperty loading = new SimpleBooleanProperty(false);
    private final BooleanProperty failed = new SimpleBooleanProperty(false);
    private final RemoteAddonRepository repository;
    private final RemoteAddon addon;
    /// Localized project metadata, or null when no registry or matching project is available.
    private final @Nullable AddonProjectInfo mod;
    private final HMCLGameInstance.Optional instanceReference;
    private final DownloadCallback callback;
    private final DownloadListPage page;
    private final RemoteAddon.Type type;
    /// FSL: the version constraint the requiring mod declared for this addon, set when this page
    /// was opened from a dependency link of another mod; null for a normal addon page.
    private final @Nullable DependencyConstraint dependencyConstraint;

    private SimpleMultimap<String, RemoteAddon.Version, List<RemoteAddon.Version>> versions;

    public DownloadPage(DownloadListPage page, RemoteAddon addon, HMCLGameInstance.Optional instanceReference, @Nullable DownloadCallback callback) {
        this(page, addon, instanceReference, callback, null);
    }

    public DownloadPage(DownloadListPage page, RemoteAddon addon, HMCLGameInstance.Optional instanceReference,
                        @Nullable DownloadCallback callback, @Nullable DependencyConstraint dependencyConstraint) {
        this.page = page;
        this.repository = page.repository;
        this.addon = addon;
        // FSL: in the data pack list, Modrinth often reports a project as "mod" (it ships both);
        // keep treating it as a data pack so the right files and install target are used
        this.type = page.type == RemoteAddon.Type.DATAPACK
                ? RemoteAddon.Type.DATAPACK
                : Objects.requireNonNullElse(addon.type(), page.type);
        @Nullable AddonProjectInfoRegistry<?> registry = AddonProjectInfoRegistry.getByAddonType(this.type);
        this.mod = registry != null ? registry.getInfoByCurseForgeId(addon.slug()) : null;
        this.instanceReference = instanceReference;
        this.callback = callback;
        this.dependencyConstraint = dependencyConstraint;
        loadAddonVersions();

        this.state.set(State.fromTitle(addon.title()));
    }

    private void loadAddonVersions() {
        setLoading(true);
        setFailed(false);

        Task.supplyAsync(() -> {
            Stream<RemoteAddon.Version> versions = addon.data().loadVersions(repository, page.getDownloadProvider());
            if (type == RemoteAddon.Type.DATAPACK) {
                // FSL: projects that ship a mod and a data pack: only list the data pack files
                versions = versions.filter(version -> version.source() != RemoteAddon.Source.MODRINTH
                        || version.loaders().stream().anyMatch(loader -> "datapack".equalsIgnoreCase(loader.name())));
            }
            return sortVersions(versions);
        }).whenComplete(Schedulers.javafx(), (result, exception) -> {
            if (exception == null) {
                this.versions = result;

                loaded.set(true);
                setFailed(false);
            } else {
                setFailed(true);
            }
            setLoading(false);
        }).start();
    }

    private SimpleMultimap<String, RemoteAddon.Version, List<RemoteAddon.Version>> sortVersions(Stream<RemoteAddon.Version> versions) {
        SimpleMultimap<String, RemoteAddon.Version, List<RemoteAddon.Version>> classifiedVersions
                = new SimpleMultimap<>(HashMap::new, ArrayList::new);
        versions.forEach(version -> {
            for (String gameVersion : version.gameVersions()) {
                classifiedVersions.put(gameVersion, version);
            }
        });

        for (String gameVersion : classifiedVersions.keys()) {
            List<RemoteAddon.Version> versionList = classifiedVersions.get(gameVersion);
            versionList.sort(Comparator.comparing(RemoteAddon.Version::datePublished).reversed());
        }
        return classifiedVersions;
    }

    public RemoteAddon getAddon() {
        return addon;
    }

    public HMCLGameInstance.Optional getInstanceOptional() {
        return instanceReference;
    }

    public boolean isLoading() {
        return loading.get();
    }

    public BooleanProperty loadingProperty() {
        return loading;
    }

    public void setLoading(boolean loading) {
        this.loading.set(loading);
    }

    public boolean isFailed() {
        return failed.get();
    }

    public BooleanProperty failedProperty() {
        return failed;
    }

    public void setFailed(boolean failed) {
        this.failed.set(failed);
    }

    public void download(RemoteAddon addon, RemoteAddon.Version file) {
        if (this.callback == null) {
            saveAs(file);
        } else {
            this.callback.download(page.getDownloadProvider(), instanceReference.repository(), instanceReference.instanceId(), addon, file);
        }
    }

    /// FSL: the Minecraft version of the instance this page installs into, `null` when unknown.
    private @Nullable GameVersionNumber targetGameVersion() {
        HMCLGameInstance instance = instanceReference.instance();
        if (instance == null) {
            return null;
        }
        GameVersionNumber version = instance.getVersion();
        return GameVersionNumber.unknown().equals(version) ? null : version;
    }

    /// FSL: the mod loaders of the instance this page installs into.
    private Set<ModLoaderType> targetModLoaders() {
        HMCLGameInstance instance = instanceReference.instance();
        return instance != null ? instance.getModLoaders() : Collections.emptySet();
    }

    /// FSL: strict game version check. A file is only usable when it explicitly supports the target
    /// Minecraft version, so a file published for 26.2 is never used for a 26.1 instance.
    static boolean supportsGameVersion(RemoteAddon.Version version, @Nullable GameVersionNumber gameVersion) {
        if (gameVersion == null) {
            return true;
        }
        String target = gameVersion.toString();
        for (String candidate : version.gameVersions()) {
            if (candidate == null || candidate.isEmpty()) {
                continue;
            }
            if (candidate.equalsIgnoreCase(target) || GameVersionNumber.asGameVersion(candidate).equals(gameVersion)) {
                return true;
            }
        }
        return false;
    }

    /// FSL: the file has to support one of the mod loaders of the instance.
    static boolean supportsModLoaders(RemoteAddon.Version version, Set<ModLoaderType> modLoaders) {
        if (modLoaders == null || modLoaders.isEmpty() || version.loaders().isEmpty()) {
            return true;
        }
        for (AddonLoader loader : version.loaders()) {
            if (loader.type() instanceof ModLoaderType modLoaderType && modLoaders.contains(modLoaderType)) {
                return true;
            }
        }
        return false;
    }

    /// FSL: the newest file of `addon` that supports the given game version and mod loaders,
    /// preferring release builds over beta/alpha ones.
    private static VersionChoice pickCompatibleVersion(
            RemoteAddon addon, RemoteAddonRepository repository, DownloadProvider provider,
            @Nullable GameVersionNumber gameVersion, Set<ModLoaderType> modLoaders,
            @Nullable DependencyConstraint constraint,
            @Nullable Instant requiringPublishedAt, boolean inferByPublishTime) throws IOException {
        List<RemoteAddon.Version> all = addon.data()
                .loadVersions(repository, provider)
                .filter(version -> version.file() != null && StringUtils.isNotBlank(version.file().url()))
                .toList();

        // FSL: the requiring mod named the exact version it was built against -- install that one
        // even when newer files of the same project exist. Picking the newest file is exactly what
        // made freshly installed mods report "incompatible" at runtime.
        if (constraint != null && constraint.isPinned()) {
            for (RemoteAddon.Version version : all) {
                if (constraint.matches(version)) {
                    List<String> problems = new ArrayList<>();
                    if (gameVersion != null && !supportsGameVersion(version, gameVersion)) {
                        problems.add(i18n("fsl.mods.dependency.warn.game_version",
                                addon.title(), version.version(), gameVersion));
                    }
                    if (!supportsModLoaders(version, modLoaders)) {
                        problems.add(i18n("fsl.mods.dependency.warn.loaders", addon.title(), version.version()));
                    }
                    return new VersionChoice(version, problems.isEmpty() ? null : String.join("\n", problems));
                }
            }
            return new VersionChoice(null, i18n("fsl.mods.dependency.warn.missing_pinned",
                    addon.title(), constraint.describe()));
        }

        List<RemoteAddon.Version> candidates = all.stream()
                .filter(version -> supportsGameVersion(version, gameVersion))
                .filter(version -> supportsModLoaders(version, modLoaders))
                .sorted(Comparator.comparing(RemoteAddon.Version::datePublished,
                        Comparator.nullsFirst(Comparator.<Instant>naturalOrder())).reversed())
                .toList();

        // FSL: only a version range was declared -- the newest file *inside* the range, never a
        // newer file outside of it.
        if (constraint != null) {
            List<RemoteAddon.Version> inRange = candidates.stream()
                    .filter(constraint::matches)
                    .toList();
            if (inRange.isEmpty()) {
                return new VersionChoice(null, candidates.isEmpty() ? null
                        : i18n("fsl.mods.dependency.warn.out_of_range",
                        addon.title(), constraint.describe(), candidates.get(0).version()));
            }
            return new VersionChoice(preferRelease(inRange), null);
        }

        if (candidates.isEmpty()) {
            return new VersionChoice(null, null);
        }

        // FSL: CurseForge never tells us which version of the dependency is required -- only the
        // project id and the relation type. Taking the newest file then picks versions published
        // after the file that requires them, which cannot be the ones their author built against,
        // and that is what made freshly installed mods report "incompatible". So fall back to
        // publish time: prefer files published no later than the requiring file, and when every
        // candidate is newer, take the closest one instead of the newest.
        if (inferByPublishTime && requiringPublishedAt != null) {
            List<RemoteAddon.Version> notAfter = candidates.stream()
                    .filter(version -> version.datePublished() != null
                            && !version.datePublished().isAfter(requiringPublishedAt))
                    .toList();
            RemoteAddon.Version newest = preferRelease(candidates);
            if (!notAfter.isEmpty()) {
                RemoteAddon.Version chosen = preferRelease(notAfter);
                return new VersionChoice(chosen, chosen == newest ? null
                        : i18n("fsl.mods.dependency.warn.inferred", addon.title(), chosen.version()));
            }
            RemoteAddon.Version closest = candidates.stream()
                    .filter(version -> version.datePublished() != null)
                    .min(Comparator.comparing(RemoteAddon.Version::datePublished))
                    .orElse(newest);
            return new VersionChoice(closest,
                    i18n("fsl.mods.dependency.warn.inferred", addon.title(), closest.version()));
        }

        return new VersionChoice(preferRelease(candidates), null);
    }

    private static RemoteAddon.Version preferRelease(List<RemoteAddon.Version> candidates) {
        for (RemoteAddon.Version candidate : candidates) {
            if (candidate.versionType() == RemoteAddon.VersionType.Release) {
                return candidate;
            }
        }
        return candidates.get(0);
    }

    /// FSL: the version the requiring mod declared for one of its dependencies, and the rules to
    /// tell whether a given file satisfies it.
    public static final class DependencyConstraint {
        private static final Pattern RANGE_BOUND =
                Pattern.compile("(>=|<=|>|<|=|~|\\^)?\\s*([0-9][0-9A-Za-z.\\-+_]*|[xX*])");

        /// Exact version id declared by the depending file (Modrinth `version_id`), if any.
        private final @Nullable String versionId;
        /// Version range / version number declared by the depending file, if any.
        private final @Nullable String versionRange;
        /// Name of the file that declares the constraint, used in messages.
        private final String declaredBy;

        private DependencyConstraint(@Nullable String versionId, @Nullable String versionRange, String declaredBy) {
            this.versionId = versionId != null && !versionId.isBlank() ? versionId.trim() : null;
            this.versionRange = versionRange != null && !versionRange.isBlank() ? versionRange.trim() : null;
            this.declaredBy = declaredBy;
        }

        /// FSL: `null` when the dependency does not constrain the version at all.
        public static @Nullable DependencyConstraint of(RemoteAddon.Dependency dependency, String declaredBy) {
            if (dependency.getVersionId() == null && dependency.getVersionRange() == null) {
                return null;
            }
            return new DependencyConstraint(dependency.getVersionId(), dependency.getVersionRange(), declaredBy);
        }

        public boolean isPinned() {
            return versionId != null;
        }

        @Nullable
        public String getVersionId() {
            return versionId;
        }

        public String getDeclaredBy() {
            return declaredBy;
        }

        /// The constraint as shown to the user, e.g. a version number or `>=1.2 <1.3`.
        public String describe() {
            if (versionId != null) {
                return versionId;
            }
            return versionRange != null ? versionRange : "*";
        }

        /// Whether `version` satisfies what the depending mod declared.
        public boolean matches(RemoteAddon.Version version) {
            if (versionId != null) {
                return versionId.equals(version.versionId());
            }
            return versionRange == null || matchesRange(versionRange, version.version())
                    || matchesRange(versionRange, version.name());
        }

        /// Matches a declared range such as `>=1.2 <1.3`, `1.2.x`, `1.20.1` or `1.2,1.3`
        /// against a version number. Unparsable ranges are treated as satisfied, so a strange
        /// constraint never blocks an install silently -- the caller still warns the player.
        static boolean matchesRange(String range, @Nullable String rawVersion) {
            if (rawVersion == null || rawVersion.isBlank()) {
                return false;
            }
            String version = normalizeVersion(rawVersion);
            if (version.isEmpty()) {
                return false;
            }

            String spec = range.trim();
            if (spec.isEmpty() || "*".equals(spec) || "x".equalsIgnoreCase(spec)) {
                return true;
            }

            Matcher matcher = RANGE_BOUND.matcher(spec);
            boolean anyBound = false;
            boolean allMatched = true;
            while (matcher.find()) {
                anyBound = true;
                String operator = matcher.group(1) == null ? "" : matcher.group(1);
                String bound = matcher.group(2);
                if (!matchesBound(operator, bound, version)) {
                    allMatched = false;
                    break;
                }
            }
            if (anyBound) {
                return allMatched;
            }
            // No operator at all: `1.2`, `1.2.x`, `1.20.1` -- a prefix match.
            return matchesPrefix(spec, version);
        }

        private static boolean matchesBound(String operator, String bound, String version) {
            if (bound.indexOf('x') >= 0 || bound.indexOf('X') >= 0 || bound.indexOf('*') >= 0) {
                return matchesPrefix(bound, version);
            }
            int comparison = compareVersions(version, bound);
            return switch (operator) {
                case ">=" -> comparison >= 0;
                case ">" -> comparison > 0;
                case "<=" -> comparison <= 0;
                case "<" -> comparison < 0;
                case "~", "^" -> matchesPrefix(bound, version);
                case "=" -> comparison == 0;
                default -> comparison == 0 || matchesPrefix(bound, version);
            };
        }

        private static boolean matchesPrefix(String pattern, String version) {
            String[] patternParts = normalizeVersion(pattern).split("\\.");
            String[] versionParts = normalizeVersion(version).split("\\.");
            for (int i = 0; i < patternParts.length; i++) {
                String part = patternParts[i];
                if (part.isEmpty()) {
                    continue;
                }
                if ("x".equalsIgnoreCase(part) || "*".equals(part)) {
                    return true;
                }
                if (i >= versionParts.length) {
                    return false;
                }
                if (!part.equalsIgnoreCase(versionParts[i])) {
                    return false;
                }
            }
            return true;
        }

        private static int compareVersions(String left, String right) {
            String[] leftParts = normalizeVersion(left).split("[.\\-_+]");
            String[] rightParts = normalizeVersion(right).split("[.\\-_+]");
            int length = Math.max(leftParts.length, rightParts.length);
            for (int i = 0; i < length; i++) {
                String leftPart = i < leftParts.length ? leftParts[i] : "0";
                String rightPart = i < rightParts.length ? rightParts[i] : "0";
                int comparison;
                if (isNumeric(leftPart) && isNumeric(rightPart)) {
                    comparison = Long.compare(Long.parseLong(leftPart), Long.parseLong(rightPart));
                } else {
                    comparison = leftPart.compareToIgnoreCase(rightPart);
                }
                if (comparison != 0) {
                    return comparison;
                }
            }
            return 0;
        }

        private static boolean isNumeric(String value) {
            if (value.isEmpty() || value.length() > 18) {
                return false;
            }
            for (int i = 0; i < value.length(); i++) {
                if (!Character.isDigit(value.charAt(i))) {
                    return false;
                }
            }
            return true;
        }

        private static String normalizeVersion(String version) {
            String trimmed = version.trim();
            int start = 0;
            while (start < trimmed.length()
                    && (trimmed.charAt(start) == 'v' || trimmed.charAt(start) == 'V')) {
                start++;
            }
            StringBuilder builder = new StringBuilder(trimmed.length());
            for (int i = start; i < trimmed.length(); i++) {
                char ch = trimmed.charAt(i);
                if (Character.isLetterOrDigit(ch) || ch == '.' || ch == '-' || ch == '+' || ch == '_') {
                    builder.append(Character.toLowerCase(ch));
                }
            }
            return builder.toString();
        }
    }

    /// FSL: the file chosen for a dependency, plus the reason it cannot honour the declared
    /// constraint (null when it does).
    private record VersionChoice(@Nullable RemoteAddon.Version version, @Nullable String problem) {
    }

    /// FSL: the files a one-click install downloads together with the file the player picked.
    private static final class DependencyPlan {
        private final List<Pair<RemoteAddon, RemoteAddon.Version>> files = new ArrayList<>();
        private final List<String> unavailable = new ArrayList<>();
        /// FSL: dependencies that could only be resolved with a version that does not fully match
        /// what the requiring mod declared -- shown to the player instead of installing silently.
        private final List<String> constraintWarnings = new ArrayList<>();
        /// FSL: dependencies the author declared as optional -- installed together with the required
        /// ones, counted so the closing message can say how many of them were optional.
        private final List<Pair<RemoteAddon, RemoteAddon.Version>> optionalFiles = new ArrayList<>();
        /// FSL: required mods that already sit in the mods folder, so they are not downloaded again.
        private final List<String> alreadyPresent = new ArrayList<>();
        /// FSL: other projects the author links in the description. A mention is not a dependency
        /// declaration, so it is reported to the player and never installed.
        private final List<String> mentioned = new ArrayList<>();
        /// FSL: dependency entries carrying no usable project reference, which cannot be looked up.
        private int unresolvedDeclarations;
        /// FSL: set when this file declared nothing and the project level declaration was consulted
        /// instead, so the final message can state what was actually checked.
        private boolean projectLevelChecked;
        /// FSL: declarations that could not be read from the mod site at all, listed so a failed
        /// lookup is never mistaken for "this mod needs nothing".
        private final List<String> failed = new ArrayList<>();
        /// FSL: set when the safety bounds stopped the walk, so the missing deeper requirements are
        /// reported instead of disappearing without a word.
        private boolean limited;
    }

    /// FSL: collects the mods `file` requires (and what those require). For every dependency the
    /// newest file matching the instance's game version and mod loaders is chosen -- never blindly
    /// the newest file of the dependency. Ones already present in the mods folder are skipped.
    private DependencyPlan resolveDependencies(RemoteAddon addon, RemoteAddon.Version file) {
        DownloadProvider provider = page.getDownloadProvider();
        @Nullable GameVersionNumber gameVersion = targetGameVersion();
        Set<ModLoaderType> modLoaders = targetModLoaders();
        HMCLGameInstance instance = instanceReference.instance();
        @Nullable Path modsDir = instance != null ? instance.getRunDirectory().resolve("mods") : null;

        DependencyPlan plan = new DependencyPlan();
        // FSL: a project id is only unique inside one site, so the key remembered here carries the
        // source as well -- the same id may be a CurseForge project and a Modrinth project at once.
        Set<String> visited = new HashSet<>();
        visited.add(dependencyKey(file.source(), file.projectId()));
        List<RemoteAddon.Version> level = List.of(file);
        int depth = 0;
        while (!level.isEmpty()) {
            // FSL: both bounds are safety nets only -- they keep a pathological declaration chain
            // from running forever, and whatever they cut off is reported to the player.
            if (depth >= MAX_DEPENDENCY_DEPTH || plan.files.size() >= MAX_AUTO_DEPENDENCIES) {
                plan.limited = true;
                break;
            }
            depth++;

            List<PendingDependency> pendings = new ArrayList<>();
            for (RemoteAddon.Version current : level) {
                for (RemoteAddon.Dependency dependency : declaredDependencies(current, plan)) {
                    RemoteAddon.DependencyType type = dependency.getType();
                    // FSL: a declaration whose project cannot be identified any more used to be dropped
                    // without a trace, which from the player's side looked like "this mod needs nothing".
                    if (type == RemoteAddon.DependencyType.BROKEN) {
                        plan.unavailable.add(dependency.getId() != null
                                ? dependency.getId() : i18n("fsl.mods.dependencies.unknown"));
                        continue;
                    }
                    // FSL: optional dependencies are recognised and offered as well -- the author
                    // declared them, so the launcher must not pretend it saw nothing.
                    if (type != RemoteAddon.DependencyType.REQUIRED && type != RemoteAddon.DependencyType.OPTIONAL) {
                        continue;
                    }
                    if (dependency.getSource() == null || dependency.getId() == null) {
                        plan.unresolvedDeclarations++;
                        continue;
                    }
                    if (!visited.add(dependencyKey(dependency.getSource(), dependency.getId()))) continue;
                    // FSL: honour what this very dependency entry declares -- either the exact version
                    // the author built against or a version range -- instead of always taking the newest
                    // file of the dependency project. A declaration whose range cannot be parsed falls
                    // back to "no constraint" instead of taking the whole install down with it.
                    @Nullable DependencyConstraint constraint;
                    try {
                        constraint = DependencyConstraint.of(dependency, current.name());
                    } catch (Exception e) {
                        LOG.warning("Failed to read the version constraint of " + dependency.getId(), e);
                        constraint = null;
                    }
                    // FSL: CurseForge dependencies carry no version information at all, so the publish
                    // time of the requiring file is the only hint available.
                    pendings.add(new PendingDependency(dependency, type, current, constraint,
                            dependency.getSource() == RemoteAddon.Source.CURSEFORGE));
                }
            }
            if (pendings.isEmpty()) break;

            // FSL: all declarations of one level are looked up at the same time and the next level is
            // only walked once this one is known. Every declaration costs a project lookup plus a
            // version listing, so resolving them one after another meant one click waited for the
            // sum of all those round trips -- seconds of nothing on screen -- before the first file
            // was even requested.
            List<CompletableFuture<DependencyOutcome>> lookups = new ArrayList<>(pendings.size());
            for (PendingDependency pending : pendings) {
                lookups.add(CompletableFuture.supplyAsync(
                        () -> lookupDependency(pending, provider, gameVersion, modLoaders), Schedulers.io()));
            }

            List<RemoteAddon.Version> nextLevel = new ArrayList<>();
            for (int i = 0; i < pendings.size(); i++) {
                PendingDependency pending = pendings.get(i);
                DependencyOutcome outcome;
                try {
                    outcome = lookups.get(i).join();
                } catch (CompletionException e) {
                    LOG.warning("Failed to resolve dependency " + pending.dependency().getId(), e.getCause());
                    plan.failed.add(pending.dependency().getId());
                    continue;
                }
                if (outcome.failure() != null) {
                    plan.failed.add(outcome.failure());
                    continue;
                }
                RemoteAddon resolved = outcome.resolved();
                if (resolved == null || resolved == RemoteAddon.BROKEN) {
                    // FSL: the dependency project could not be looked up at all. Report it rather
                    // than dropping it silently, which hid missing required mods completely.
                    plan.unavailable.add(pending.dependency().getId());
                    continue;
                }
                VersionChoice choice = outcome.choice();
                if (choice == null) {
                    plan.unavailable.add(resolved.title());
                    continue;
                }
                if (pending.type() == RemoteAddon.DependencyType.OPTIONAL) {
                    // An optional mod without a matching file cannot break the game, so it is
                    // skipped instead of being reported as a missing requirement.
                    if (choice.version() == null) continue;
                    // FSL: optional dependencies the author declared are installed together with the
                    // required ones -- one click installs the whole declared set, and their own
                    // required mods are pulled in as well.
                    plan.optionalFiles.add(Pair.pair(resolved, choice.version()));
                    if (!present(modsDir, choice.version())) {
                        plan.files.add(Pair.pair(resolved, choice.version()));
                    }
                    nextLevel.add(choice.version());
                    continue;
                }
                if (choice.problem() != null) {
                    plan.constraintWarnings.add(choice.problem());
                }
                if (choice.version() == null) {
                    plan.unavailable.add(pending.constraint() != null && pending.constraint().isPinned()
                            ? resolved.title() + " (" + pending.constraint().describe() + ")"
                            : resolved.title());
                    continue;
                }
                if (present(modsDir, choice.version())) {
                    plan.alreadyPresent.add(resolved.title());
                } else {
                    plan.files.add(Pair.pair(resolved, choice.version()));
                }
                nextLevel.add(choice.version());
            }
            level = nextLevel;
        }

        // FSL: this file declares nothing -- check what the project declares as a whole and what the
        // author wrote in the description before claiming there is nothing to install.
        if (plan.files.isEmpty() && plan.optionalFiles.isEmpty() && plan.unavailable.isEmpty()
                && plan.alreadyPresent.isEmpty()) {
            collectDeclaredByProject(addon, file, plan, provider, gameVersion, modLoaders, modsDir);
        }
        return plan;
    }

    /// FSL: the lookup key remembered while walking the declaration graph.
    private static String dependencyKey(RemoteAddon.Source source, String id) {
        return source.name() + ":" + id;
    }

    /// FSL: the declarations of one file. A file whose metadata cannot be read is reported instead of
    /// aborting the whole walk -- the requirements found so far still get installed, and the player is
    /// told that one link of the chain could not be checked.
    private static List<RemoteAddon.Dependency> declaredDependencies(RemoteAddon.Version file, DependencyPlan plan) {
        try {
            return file.dependencies();
        } catch (Exception e) {
            LOG.warning("Failed to read the dependency declarations of " + file.name(), e);
            plan.failed.add(file.name());
            return List.of();
        }
    }

    /// FSL: one dependency declaration waiting to be looked up on the mod site.
    private record PendingDependency(RemoteAddon.Dependency dependency, RemoteAddon.DependencyType type,
                                     RemoteAddon.Version requiring, @Nullable DependencyConstraint constraint,
                                     boolean inferByPublishTime) {
    }

    /// FSL: what looking one declaration up produced -- either the project together with the file
    /// chosen for it, or the reference that could not be read at all.
    private record DependencyOutcome(@Nullable RemoteAddon resolved, @Nullable VersionChoice choice,
                                     @Nullable String failure) {
    }

    /// FSL: resolves one declaration: the project behind it and the file matching the instance.
    private DependencyOutcome lookupDependency(PendingDependency pending, DownloadProvider provider,
                                               @Nullable GameVersionNumber gameVersion, Set<ModLoaderType> modLoaders) {
        RemoteAddon.Dependency dependency = pending.dependency();
        try {
            RemoteAddon resolved = dependency.load(provider);
            if (resolved == RemoteAddon.BROKEN) {
                return new DependencyOutcome(resolved, null, null);
            }
            return new DependencyOutcome(resolved,
                    pickCompatibleVersion(resolved, dependency.getSource().getRepository(), provider, gameVersion,
                            modLoaders, pending.constraint(), pending.requiring().datePublished(),
                            pending.inferByPublishTime),
                    null);
        } catch (Exception e) {
            LOG.warning("Failed to resolve dependency " + dependency.getId(), e);
            return new DependencyOutcome(null, null, dependency.getId());
        }
    }

    /// FSL: fallback for files whose own dependency list is empty. The project level declaration and
    /// the links in the author's description are consulted, so the launcher either finds the
    /// requirement or can tell the player honestly where it looked.
    private void collectDeclaredByProject(RemoteAddon addon, RemoteAddon.Version file, DependencyPlan plan,
                                          DownloadProvider provider, @Nullable GameVersionNumber gameVersion,
                                          Set<ModLoaderType> modLoaders, @Nullable Path modsDir) {
        plan.projectLevelChecked = true;
        RemoteAddonRepository repository = file.source().getRepository();
        try {
            for (RemoteAddon declared : projectLevelRequired(addon, repository, provider)) {
                if (declared == RemoteAddon.BROKEN || declared.slug() == null
                        || declared.slug().equalsIgnoreCase(addon.slug())) {
                    continue;
                }
                VersionChoice choice = pickCompatibleVersion(declared, repository, provider,
                        gameVersion, modLoaders, null, null, false);
                // FSL: this declaration comes from the project as a whole, not from the picked file,
                // so a dependency that does not fit this game version is passed over quietly instead
                // of being reported as a missing required mod.
                if (choice.version() == null) {
                    continue;
                } else if (present(modsDir, choice.version())) {
                    plan.alreadyPresent.add(declared.title());
                } else {
                    plan.files.add(Pair.pair(declared, choice.version()));
                }
            }
        } catch (Exception e) {
            LOG.warning("Failed to read the project level dependencies of " + addon.title(), e);
        }

        if (plan.files.isEmpty() && plan.alreadyPresent.isEmpty() && plan.unavailable.isEmpty()) {
            plan.mentioned.addAll(mentionedInDescription(addon));
        }
    }

    /// FSL: what a project declares as required across all of its files. Modrinth's own aggregate
    /// mixes optional and embedded entries in, so the types are filtered here -- an embedded
    /// front-end mod already ships inside the jar and must not be downloaded a second time.
    private static List<RemoteAddon> projectLevelRequired(RemoteAddon addon, RemoteAddonRepository repository,
                                                          DownloadProvider provider) throws IOException {
        if (addon.data() == null) {
            return List.of();
        }
        if (!(addon.data() instanceof ModrinthRemoteAddonRepository.Project project)) {
            return addon.data().loadDependencies(repository, provider);
        }
        Map<String, RemoteAddon.Dependency> required = new LinkedHashMap<>();
        repository.getRemoteVersionsById(provider, project.id())
                .flatMap(version -> version.dependencies().stream())
                .filter(dependency -> dependency.getType() == RemoteAddon.DependencyType.REQUIRED
                        && dependency.getSource() != null && dependency.getId() != null)
                .forEach(dependency -> required.putIfAbsent(dependency.getId(), dependency));
        List<RemoteAddon> addons = new ArrayList<>();
        for (RemoteAddon.Dependency dependency : required.values()) {
            addons.add(dependency.load(provider));
        }
        return addons;
    }

    /// FSL: other projects the author links in the description. Only a hint -- a link is not a
    /// dependency declaration, so nothing is installed from it.
    private static List<String> mentionedInDescription(RemoteAddon addon) {
        if (!(addon.data() instanceof ModrinthRemoteAddonRepository.Project project)
                || StringUtils.isBlank(project.body())) {
            return List.of();
        }
        Set<String> slugs = new LinkedHashSet<>();
        Matcher matcher = MODRINTH_PROJECT_LINK.matcher(project.body());
        while (matcher.find()) {
            String slug = matcher.group(1);
            if (!slug.equalsIgnoreCase(addon.slug())) {
                slugs.add(slug);
            }
        }
        return new ArrayList<>(slugs);
    }

    /// FSL: whether this file already sits in the target mods folder.
    private static boolean present(@Nullable Path modsDir, RemoteAddon.Version version) {
        return modsDir != null && version.file() != null
                && Files.exists(modsDir.resolve(version.file().filename()));
    }

    /// FSL: "one-click install" -- download the picked file plus every mod it requires, all in one
    /// task, so nothing is left half installed.
    public void installWithDependencies(RemoteAddon addon, RemoteAddon.Version file) {
        if (this.callback == null) {
            saveAs(file);
            return;
        }
        @Nullable GameVersionNumber gameVersion = targetGameVersion();
        if (addon.type() == RemoteAddon.Type.MOD && gameVersion != null && !supportsGameVersion(file, gameVersion)) {
            Controllers.dialog(i18n("fsl.mods.install.incompatible", gameVersion),
                    i18n("mods.install"), MessageDialogPane.MessageType.WARNING);
            return;
        }
        // FSL: this page may have been opened from a dependency link -- when the picked file does
        // not satisfy what the requiring mod declared, say so instead of installing it silently.
        @Nullable String selectionWarning = dependencySelectionWarning(file);
        if (selectionWarning != null) {
            Controllers.confirm(selectionWarning, i18n("mods.install"), MessageDialogPane.MessageType.WARNING,
                    () -> doInstallWithDependencies(addon, file), null);
            return;
        }
        doInstallWithDependencies(addon, file);
    }

    private void doInstallWithDependencies(RemoteAddon addon, RemoteAddon.Version file) {
        HMCLGameInstance instance = instanceReference.instance();
        // FSL: without a target instance the dependencies cannot be resolved at all. Saying so beats
        // quietly installing the single file, which looked like "the required mods were dropped".
        if (instance == null) {
            Controllers.confirm(i18n("fsl.mods.install.no_instance"),
                    i18n("mods.install"), MessageDialogPane.MessageType.WARNING,
                    () -> download(addon, file), null);
            return;
        }
        if (addon.type() != RemoteAddon.Type.MOD) {
            download(addon, file);
            return;
        }
        DownloadProvider provider = page.getDownloadProvider();
        Path modsDir = instance.getRunDirectory().resolve("mods");

        // FSL: the picked file is queued for download right away and the dependency lookup runs next
        // to it; whatever it turns up joins the very same batch. Resolving everything first and only
        // then opening the download dialog made one click wait for seconds with nothing on screen,
        // which felt exactly like the click had been ignored.
        OneClickInstall install = new OneClickInstall();
        Controllers.taskDialog(
                Task.composeAsync(Schedulers.io(), () -> install.prepare(provider, modsDir, addon, file))
                        .whenComplete(Schedulers.javafx(), exception -> install.report(addon, exception)),
                i18n("message.downloading"), TaskCancellationAction.NORMAL);
    }

    /// FSL: state of a single "install with dependencies" run. The picked file is queued for download
    /// before the dependency lookup starts and the files it turns up join the very same batch, so the
    /// player sees the download begin immediately instead of watching an empty dialog for seconds.
    private final class OneClickInstall {
        private final Object lock = new Object();
        private final List<Path> targets = new ArrayList<>();
        private final List<String> filenames = new ArrayList<>();
        private @Nullable DependencyPlan plan;
        private @Nullable Throwable dependencyFailure;

        private Task<?> prepare(DownloadProvider provider, Path modsDir, RemoteAddon addon, RemoteAddon.Version file) {
            return Task.composeAsync(Schedulers.io(), () -> {
                Files.createDirectories(modsDir);
                FileNameSet existing = listModsDirectory(modsDir);

                FileDownloadTask mainTask = new FileDownloadTask(
                        provider.getDownloadCandidates(file.file().url()),
                        addTarget(modsDir, existing, file),
                        file.file().getIntegrityCheck());
                mainTask.setName(file.name());

                Task<List<Void>> dependencyTasks = Task
                        .supplyAsync(Schedulers.io(), () -> lookupDependencies(addon, file))
                        .thenComposeAsync(Schedulers.io(), resolvedPlan -> {
                            this.plan = resolvedPlan;
                            if (resolvedPlan == null) {
                                return Task.completed(List.<Void>of());
                            }
                            List<Task<Void>> tasks = new ArrayList<>();
                            for (Pair<RemoteAddon, RemoteAddon.Version> dependency : resolvedPlan.files) {
                                FileDownloadTask task = new FileDownloadTask(
                                        provider.getDownloadCandidates(dependency.value().file().url()),
                                        addTarget(modsDir, existing, dependency.value()),
                                        dependency.value().file().getIntegrityCheck());
                                task.setName(dependency.value().name());
                                tasks.add(task);
                            }
                            return Task.allOf(tasks);
                        });

                return Task.allOf(List.<Task<?>>of(mainTask, dependencyTasks));
            });
        }

        private static FileNameSet listModsDirectory(Path modsDir) {
            try {
                return FileNameSet.list(modsDir, null);
            } catch (IOException e) {
                // FSL: an unreadable mods folder must not stop the download -- falling back to a
                // case-insensitive name set only costs an extra rename, never an overwritten file.
                LOG.warning("Failed to list " + modsDir, e);
                return new FileNameSet(false);
            }
        }

        private @Nullable DependencyPlan lookupDependencies(RemoteAddon addon, RemoteAddon.Version file) {
            try {
                return resolveDependencies(addon, file);
            } catch (Exception e) {
                // FSL: a failing lookup must never cancel the download that is already running -- the
                // picked file is installed and the gap is reported once the batch has finished.
                this.dependencyFailure = e;
                return null;
            }
        }

        private Path addTarget(Path modsDir, FileNameSet existing, RemoteAddon.Version version) {
            // FSL: two mods can ship a file of the same name, so reserving the target name and queuing
            // the download have to happen under one lock -- otherwise both would pick the same path.
            synchronized (lock) {
                Path target = modsDir.resolve(uniqueFileName(existing, version.file().filename()));
                targets.add(target);
                filenames.add(version.file().filename());
                return target;
            }
        }

        private void report(RemoteAddon addon, @Nullable Throwable exception) {
            if (exception != null) {
                if (exception instanceof CancellationException) {
                    return;
                }
                // FSL: one broken URL used to abort the whole batch with a bare error, leaving a
                // half-installed set without saying which files are missing. Report the gaps
                // explicitly -- the next attempt only fetches what is still absent.
                List<String> missing = new ArrayList<>();
                synchronized (lock) {
                    for (int i = 0; i < targets.size(); i++) {
                        if (!Files.exists(targets.get(i))) {
                            missing.add(filenames.get(i));
                        }
                    }
                }
                if (missing.isEmpty()) {
                    Controllers.dialog(I18n.localizeErrorMessage(exception),
                            i18n("install.failed.downloading"), MessageDialogPane.MessageType.ERROR);
                } else {
                    Controllers.dialog(i18n("fsl.mods.dependencies.partial", String.join(", ", missing)),
                            i18n("install.failed.downloading"), MessageDialogPane.MessageType.ERROR);
                }
                return;
            }

            DependencyPlan plan = this.plan;
            if (plan == null) {
                // FSL: the picked file is already on disk at this point, so the message must no longer
                // ask whether to install it alone -- it only states that its requirements are missing.
                LOG.warning("Failed to resolve the dependencies of " + addon.title(), dependencyFailure);
                Controllers.dialog(i18n("fsl.mods.dependencies.resolve_failed_installed", addon.title()),
                        i18n("mods.install"), MessageDialogPane.MessageType.WARNING);
                return;
            }
            // FSL: the closing message states what was actually looked at -- a bare "nothing to
            // install" made the player believe the launcher had never read the declaration.
            if (!plan.unavailable.isEmpty()) {
                Controllers.dialog(i18n("fsl.mods.dependencies.missing", String.join(", ", plan.unavailable)),
                        i18n("mods.install"), MessageDialogPane.MessageType.WARNING);
            } else if (!plan.failed.isEmpty()) {
                Controllers.dialog(i18n("fsl.mods.dependencies.failed", String.join(", ", plan.failed)),
                        i18n("mods.install"), MessageDialogPane.MessageType.WARNING);
            } else if (!plan.files.isEmpty()) {
                // FSL: optional dependencies are downloaded along with the required ones, so the
                // closing message says how many of the fetched files the author had marked optional.
                Controllers.showToast(plan.optionalFiles.isEmpty()
                        ? i18n("fsl.mods.dependencies.auto", plan.files.size())
                        : i18n("fsl.mods.dependencies.auto_with_optional",
                                plan.files.size(), plan.optionalFiles.size()));
            } else if (!plan.optionalFiles.isEmpty()) {
                Controllers.showToast(i18n("fsl.mods.dependencies.optional_skipped", plan.optionalFiles.size()));
            } else if (!plan.alreadyPresent.isEmpty()) {
                Controllers.showToast(i18n("fsl.mods.dependencies.present",
                        plan.alreadyPresent.size(), String.join(", ", plan.alreadyPresent)));
            } else if (!plan.mentioned.isEmpty()) {
                Controllers.showToast(i18n("fsl.mods.dependencies.mentioned", String.join(", ", plan.mentioned)));
            } else if (plan.unresolvedDeclarations > 0) {
                Controllers.showToast(i18n("fsl.mods.dependencies.unreadable", plan.unresolvedDeclarations));
            } else if (plan.projectLevelChecked) {
                Controllers.showToast(i18n("fsl.mods.dependencies.none_declared"));
            } else {
                Controllers.showToast(i18n("fsl.mods.dependencies.none"));
            }
            // FSL: declared versions that could not be honoured are reported once the files are in
            // place, so the install itself is never interrupted by a prompt.
            if (!plan.constraintWarnings.isEmpty()) {
                Controllers.dialog(i18n("fsl.mods.dependency.warn.installed",
                                String.join("\n\n", plan.constraintWarnings)),
                        i18n("mods.install"), MessageDialogPane.MessageType.WARNING);
            }
            // FSL: when the safety bounds stopped the walk, say so instead of leaving deeper
            // requirements silently uninstalled.
            if (plan.limited) {
                Controllers.showToast(i18n("fsl.mods.dependencies.limited",
                        MAX_AUTO_DEPENDENCIES, MAX_DEPENDENCY_DEPTH));
            }
        }
    }

    /// FSL: warns when a file picked on a dependency page does not satisfy what the requiring mod
    /// declared for it, instead of installing it quietly.
    private @Nullable String dependencySelectionWarning(RemoteAddon.Version file) {
        @Nullable DependencyConstraint constraint = this.dependencyConstraint;
        if (constraint == null || constraint.matches(file)) {
            return null;
        }
        return i18n("fsl.mods.dependency.warn.selection",
                file.name(), constraint.getDeclaredBy(), constraint.describe());
    }

    /// FSL: a file name that is not used in the target folder yet, so nothing gets overwritten.
    private static String uniqueFileName(FileNameSet existing, String filename) {
        if (existing.add(filename)) {
            return filename;
        }
        int dot = filename.lastIndexOf('.');
        String base = dot > 0 ? filename.substring(0, dot) : filename;
        String suffix = dot > 0 ? filename.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            String candidate = base + " (" + i + ")" + suffix;
            if (existing.add(candidate)) {
                return candidate;
            }
        }
        return filename;
    }

    public void saveAs(RemoteAddon.Version file) {
        String extension = StringUtils.substringAfterLast(file.file().filename(), '.');

        FileChooser fileChooser = new FileChooser();
        fileChooser.setTitle(i18n("button.save_as"));
        fileChooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(i18n("file"), "*." + extension));
        fileChooser.setInitialFileName(file.file().filename());
        Path dest = Controllers.showSaveDialog(fileChooser);
        if (dest == null) {
            return;
        }

        Controllers.taskDialog(
                Task.composeAsync(() -> {
                    var task = new FileDownloadTask(file.file().url(), dest, file.file().getIntegrityCheck());
                    task.setName(file.name());
                    return task;
                }),
                i18n("message.downloading"),
                TaskCancellationAction.NORMAL);
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state.getReadOnlyProperty();
    }

    @Override
    protected Skin<?> createDefaultSkin() {
        return new DownloadPageSkin(this);
    }

    private static class DownloadPageSkin extends SkinBase<DownloadPage> {

        protected DownloadPageSkin(DownloadPage control) {
            super(control);

            VBox pane = new VBox(8);
            pane.getStyleClass().add("gray-background");
            pane.setPadding(new Insets(10));
            // FSL: never let long descriptions/tags make the page wider than the window
            // (it used to overflow and get cut off on both sides)
            pane.setMinWidth(0);

            HBox descriptionPane = new HBox(8);
            descriptionPane.setMinHeight(Region.USE_PREF_SIZE);
            descriptionPane.setMinWidth(0);
            descriptionPane.setAlignment(Pos.CENTER);
            pane.getChildren().add(descriptionPane);
            descriptionPane.getStyleClass().add("card-non-transparent");
            {
                var imageContainer = new ImageContainer(40);
                if (StringUtils.isNotBlank(getSkinnable().addon.iconUrl())) {
                    imageContainer.imageProperty().bind(FXUtils.newRemoteImage(getSkinnable().addon.iconUrl(), 80, 80, true, true));
                }
                descriptionPane.getChildren().add(imageContainer);

                TwoLineListItem content = new TwoLineListItem();
                HBox.setHgrow(content, Priority.ALWAYS);
                @Nullable AddonProjectInfo mod = getSkinnable().mod;
                content.setTitle(mod != null && I18n.isUseChinese() ? mod.displayName() : getSkinnable().addon.title());
                content.setSubtitle(getSkinnable().addon.description());
                content.getSubtitleLabel().setWrapText(true);
                getSkinnable().addon.categories().stream()
                        .filter(category -> getSkinnable().page.shouldDisplayCategory(category))
                        .map(category -> getSkinnable().page.getLocalizedCategory(category, null))
                        .forEach(content::addTag);
                content.getFirstLine().setMinWidth(0);
                content.setMinWidth(0);
                content.getSubtitleLabel().setMinWidth(0);
                descriptionPane.getChildren().add(content);

                @Nullable String mcmodUrl = mod != null ? mod.mcmodUrl() : null;
                if (mcmodUrl != null) {
                    JFXHyperlink openMcmodButton = new JFXHyperlink(i18n("mods.mcmod"));
                    openMcmodButton.setExternalLink(mcmodUrl);
                    descriptionPane.getChildren().add(openMcmodButton);
                    openMcmodButton.setMinWidth(Region.USE_PREF_SIZE);
                }

                JFXHyperlink openUrlButton = new JFXHyperlink(control.page.getLocalizedOfficialPage());
                openUrlButton.setExternalLink(getSkinnable().addon.pageUrl());
                descriptionPane.getChildren().add(openUrlButton);
                openUrlButton.setMinWidth(Region.USE_PREF_SIZE);
            }

            SpinnerPane spinnerPane = new SpinnerPane();
            VBox.setVgrow(spinnerPane, Priority.ALWAYS);
            pane.getChildren().add(spinnerPane);
            {
                spinnerPane.loadingProperty().bind(getSkinnable().loadingProperty());
                spinnerPane.failedReasonProperty().bind(Bindings.createStringBinding(() -> {
                    if (getSkinnable().isFailed()) {
                        return i18n("download.failed.refresh");
                    } else {
                        return null;
                    }
                }, getSkinnable().failedProperty()));
                spinnerPane.setOnFailedAction(e -> getSkinnable().loadAddonVersions());

                ComponentList list = new ComponentList();
                ScrollPane scrollPane = new ScrollPane(list);
                FXUtils.smoothScrolling(scrollPane);
                scrollPane.setFitToWidth(true);
                scrollPane.setFitToHeight(true);
                scrollPane.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
                scrollPane.setMinWidth(0);
                list.setMinWidth(0);
                spinnerPane.setMinWidth(0);
                FXUtils.setOverflowHidden(scrollPane, 8);
                StackPane.setAlignment(scrollPane, Pos.TOP_CENTER);
                spinnerPane.setContent(scrollPane);

                FXUtils.onChangeAndOperate(control.loaded, loaded -> {
                    if (control.versions == null) return;

                    @Nullable HMCLGameInstance instance = control.instanceReference.instance();
                    @Nullable GameVersionNumber targetVersion = control.targetGameVersion();
                    // FSL: when this page was opened from a dependency link, only versions the
                    // requiring mod accepts may be recommended -- the newest acceptable one, not
                    // the newest one overall.
                    @Nullable DependencyConstraint constraint = control.dependencyConstraint;
                    if (constraint != null) {
                        list.getContent().add(ComponentList.createComponentListTitle(
                                i18n("fsl.mods.dependency.tip", constraint.getDeclaredBy(), constraint.describe())));
                    }
                    if (instance != null && targetVersion != null) {
                        // FSL: strict recommendation -- only files that really support the instance's
                        // Minecraft version (and, for mods, one of its mod loaders) are offered, so a
                        // file published for 26.2 is never recommended to a 26.1 instance.
                        Set<RemoteAddon.Version> candidates = new LinkedHashSet<>();
                        for (String key : control.versions.keys()) {
                            List<RemoteAddon.Version> addonVersions = control.versions.get(key);
                            if (addonVersions == null) continue;
                            for (RemoteAddon.Version addonVersion : addonVersions) {
                                if (addonVersion.file() == null) continue;
                                if (!supportsGameVersion(addonVersion, targetVersion)) continue;
                                if (getSkinnable().type == RemoteAddon.Type.MOD
                                        && !supportsModLoaders(addonVersion, control.targetModLoaders())) {
                                    continue;
                                }
                                if (constraint != null && !constraint.matches(addonVersion)) continue;
                                candidates.add(addonVersion);
                            }
                        }

                        List<RemoteAddon.Version> recommended = new ArrayList<>(candidates);
                        recommended.sort(Comparator.comparing(RemoteAddon.Version::datePublished,
                                Comparator.nullsFirst(Comparator.<Instant>naturalOrder())).reversed());

                        if (!recommended.isEmpty()) {
                            list.getContent().addAll(
                                    ComponentList.createComponentListTitle(i18n("addon.download.recommend", targetVersion)),
                                    new AddonItem(control.addon, recommended.get(0), control,
                                            constraint != null && constraint.matches(recommended.get(0)))
                            );
                        }
                    } else if (getSkinnable().type == RemoteAddon.Type.MODPACK) {
                        control.versions
                                .keys()
                                .stream()
                                .max(Comparator.comparing(GameVersionNumber::asGameVersion))
                                .flatMap(gameVersion ->
                                        control.versions.get(gameVersion)
                                                .stream()
                                                .max(Comparator.comparing(RemoteAddon.Version::datePublished))
                                                .map(v -> Pair.pair(gameVersion, v))
                                ).ifPresent(pair ->
                                    list.getContent().addAll(
                                            ComponentList.createComponentListTitle(i18n("addon.download.recommend", pair.key())),
                                            new AddonItem(control.addon, pair.value(), control)
                                    )
                                );
                    }

                    final class Versions {
                        static ComponentSublist createSublist(DownloadPage control, String title, List<String> target) {
                            var sublist = new ComponentSublist(() -> {
                                ArrayList<AddonItem> items = new ArrayList<>();
                                @Nullable DependencyConstraint constraint = control.dependencyConstraint;
                                for (String gv : target) {
                                    List<RemoteAddon.Version> versions = control.versions.get(gv);
                                    if (versions != null) {
                                        for (RemoteAddon.Version v : versions) {
                                            items.add(new AddonItem(control.addon, v, control,
                                                    constraint != null && constraint.matches(v)));
                                        }
                                    }
                                }
                                return items;
                            });

                            sublist.setTitle(title);
                            sublist.getStyleClass().add("no-padding");

                            return sublist;
                        }

                        final List<String> releases = new ArrayList<>();
                        final List<String> snapshots = new ArrayList<>();
                    }

                    TreeMap<GameVersionNumber, Versions> map = new TreeMap<>(Collections.reverseOrder());
                    for (String version : control.versions.keys()) {
                        GameVersionNumber gameVersion = GameVersionNumber.asGameVersion(version);
                        GameVersionNumber releaseOfSnapshot = GameVersionNumber.getReleaseOfSnapshot(gameVersion);
                        GameVersionNumber releaseVersion = Objects.requireNonNullElse(releaseOfSnapshot, gameVersion);

                        Versions lists = map.computeIfAbsent(releaseVersion, v -> new Versions());

                        if (releaseOfSnapshot == null) {
                            lists.releases.add(version);
                        } else {
                            lists.snapshots.add(version);
                        }
                    }

                    for (Map.Entry<GameVersionNumber, Versions> entry : map.entrySet()) {
                        GameVersionNumber gameVersion = entry.getKey();
                        Versions versions = entry.getValue();

                        if (!versions.releases.isEmpty())
                            list.getContent().add(Versions.createSublist(control, i18n("addon.download.title.release", gameVersion), versions.releases));

                        if (!versions.snapshots.isEmpty())
                            list.getContent().add(Versions.createSublist(control, i18n("addon.download.title.snapshot", gameVersion), versions.snapshots));
                    }
                });
            }

            getChildren().setAll(pane);
        }
    }

    private static final class DependencyAddonItem extends LineButton {
        public static String translateDependencyType(RemoteAddon.DependencyType dependencyType) {
            return switch (dependencyType) {
                case EMBEDDED -> i18n("addon.dependency.embedded");
                case OPTIONAL -> i18n("addon.dependency.optional");
                case REQUIRED -> i18n("addon.dependency.required");
                default -> dependencyType.name().toLowerCase(Locale.ROOT);
            };
        }

        public final RemoteAddon addon;

        /// FSL: what the requiring mod declared for this addon, carried into the version page so the
        /// recommendation there can respect it.
        private final @Nullable DependencyConstraint dependencyConstraint;

        DependencyAddonItem(DownloadListPage page, RemoteAddon addon, HMCLGameInstance.Optional instanceReference) {
            this(page, addon, instanceReference, null);
        }

        DependencyAddonItem(DownloadListPage page, RemoteAddon addon, HMCLGameInstance.Optional instanceReference,
                            @Nullable DependencyConstraint dependencyConstraint) {
            this.addon = addon;
            this.dependencyConstraint = dependencyConstraint;

            HBox pane = new HBox(8);
            pane.setPadding(new Insets(0, 8, 0, 8));
            pane.setAlignment(Pos.CENTER_LEFT);
            TwoLineListItem content = new TwoLineListItem();
            pane.setMouseTransparent(true);
            HBox.setHgrow(content, Priority.ALWAYS);
            var imageView = new ImageContainer(40);
            pane.getChildren().setAll(imageView, content);
            FXUtils.setLimitHeight(this, 60);

            RemoteAddon.Type type = addon.type();
            DownloadCallback callback = type == null ? null : switch (type) {
                case MOD -> org.jackhuang.hmcl.ui.download.DownloadPage.FOR_MOD;
                case RESOURCE_PACK -> org.jackhuang.hmcl.ui.download.DownloadPage.FOR_RESOURCE_PACK;
                case SHADER_PACK -> org.jackhuang.hmcl.ui.download.DownloadPage.FOR_SHADER;
                default -> null; // Dependencies should not be modpacks, worlds or customized stuff
            };
            setOnAction((e) -> {
                fireEvent(new DialogCloseEvent());
                Controllers.navigate(new DownloadPage(page, addon, instanceReference, callback, dependencyConstraint));
            });
            setNode(IDX_LEADING, pane);

            @Nullable AddonProjectInfoRegistry<?> registry = AddonProjectInfoRegistry.getByAddonType(type);
            @Nullable AddonProjectInfo mod = registry != null ? registry.getInfoByCurseForgeId(addon.slug()) : null;
            content.setTitle(mod != null && I18n.isUseChinese() ? mod.displayName() : addon.title());
            content.setSubtitle(dependencyConstraint != null
                    ? i18n("fsl.mods.dependency.needs",
                            Objects.toString(addon.description(), ""), dependencyConstraint.describe())
                    : addon.description());
            for (String category : addon.categories()) {
                if (page.shouldDisplayCategory(category))
                    content.addTag(page.getLocalizedCategory(category, null));
            }
            if (StringUtils.isNotBlank(addon.iconUrl())) {
                imageView.imageProperty().bind(FXUtils.newRemoteImage(addon.iconUrl(), 80, 80, true, true));
            }
        }
    }

    private static final class AddonItem extends StackPane {

        AddonItem(RemoteAddon mod, RemoteAddon.Version dataItem, DownloadPage selfPage) {
            this(mod, dataItem, selfPage, false);
        }

        /// FSL: `satisfiesDependency` marks the files the requiring mod actually accepts when this
        /// page was reached from a dependency link.
        AddonItem(RemoteAddon mod, RemoteAddon.Version dataItem, DownloadPage selfPage, boolean satisfiesDependency) {
            VBox pane = new VBox(8);
            pane.setPadding(new Insets(8, 0, 8, 0));

            {
                HBox descPane = new HBox(8);
                descPane.setPadding(new Insets(0, 8, 0, 8));
                descPane.setAlignment(Pos.CENTER_LEFT);
                descPane.setMouseTransparent(true);
                descPane.setMinWidth(0);

                {
                    StackPane graphicPane = new StackPane();
                    TwoLineListItem content = new TwoLineListItem();
                    HBox.setHgrow(content, Priority.ALWAYS);
                    content.setTitle(dataItem.name());
                    content.setSubtitle(I18n.formatDateTime(dataItem.datePublished()));
                    content.setMinWidth(0);
                    content.getFirstLine().setMinWidth(0);

                    @Nullable SVG svg = null;
                    @Nullable String styleClass = null;
                    if (dataItem.versionType() != null) {
                        switch (dataItem.versionType()) {
                            case Alpha:
                                content.addTag(i18n("addon.channel.alpha"));
                                svg = SVG.ALPHA_CIRCLE;
                                styleClass = "alpha";
                                break;
                            case Beta:
                                content.addTag(i18n("addon.channel.beta"));
                                svg = SVG.BETA_CIRCLE;
                                styleClass = "beta";
                                break;
                            case Release:
                                content.addTag(i18n("addon.channel.release"));
                                svg = SVG.RELEASE_CIRCLE;
                                styleClass = "release";
                                break;
                            default:
                                styleClass = "";
                                break;
                        }
                    }
                    if (svg != null) {
                        SVGContainer icon = svg.createIcon(24);
                        icon.getStyleClass().addAll("addon-channel-icon", styleClass);
                        graphicPane.getChildren().setAll(icon);
                    }

                    Set<String> tags = new LinkedHashSet<>();
                    for (AddonLoader loader : dataItem.loaders()) {
                        tags.add(I18n.translateLoaderName(loader));
                    }
                    content.addTags(tags);
                    if (satisfiesDependency) {
                        content.addTag(i18n("fsl.mods.version.matches_dependency"));
                    }

                    descPane.getChildren().setAll(graphicPane, content);
                }

                pane.getChildren().add(descPane);
            }

            RipplerContainer container = new RipplerContainer(pane);
            FXUtils.onClicked(container, () -> Controllers.dialog(new AddonVersion(mod, dataItem, selfPage)));
            getChildren().setAll(container);

            // Workaround for https://github.com/HMCL-dev/HMCL/issues/2129
            this.setMinHeight(50);
            pane.setMinWidth(0);
            this.setMinWidth(0);
        }
    }

    private static final class AddonVersion extends JFXDialogLayout {
        public AddonVersion(RemoteAddon mod, RemoteAddon.Version version, DownloadPage selfPage) {
            RemoteAddon.Type type = selfPage.type;

            String title = switch (type) {
                case WORLD -> "world.download.title";
                case MODPACK -> "modpack.download.title";
                case RESOURCE_PACK -> "resourcepack.download.title";
                case SHADER_PACK -> "shaderpack.download.title";
                case DATAPACK -> "fsl.datapack.download.title";
                default -> "mods.download.title";
            };
            this.setHeading(new HBox(new Label(i18n(title, version.name()))));

            VBox box = new VBox(8);
            box.setPadding(new Insets(8));
            var addonItem = new AddonItem(mod, version, selfPage);
            addonItem.setMouseTransparent(true); // Item is displayed for info, clicking shouldn't open the dialog again
            box.getChildren().setAll(addonItem);

            JFXHyperlink changelogButton = new JFXHyperlink(i18n("addon.changelog"));
            changelogButton.setOnAction(__ -> Controllers.dialog(new AddonChangelog(version, selfPage.repository, selfPage.page.getDownloadProvider())));

            JFXHyperlink versionPageBtn = new JFXHyperlink(i18n("mods.url"));
            versionPageBtn.setDisable(true);
            loadVersionPageUrl(version, selfPage.repository, versionPageBtn);

            HBox additionalBox = new HBox(changelogButton, versionPageBtn);
            box.getChildren().add(additionalBox);

            SpinnerPane spinnerPane = new SpinnerPane();
            ScrollPane scrollPane = new ScrollPane();
            ComponentList dependenciesList = new ComponentList();
            loadDependencies(version, selfPage, spinnerPane, dependenciesList);
            spinnerPane.setOnFailedAction(e -> loadDependencies(version, selfPage, spinnerPane, dependenciesList));

            scrollPane.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            scrollPane.setContent(dependenciesList);
            scrollPane.setFitToWidth(true);
            scrollPane.setFitToHeight(true);
            FXUtils.onChangeAndOperate(scrollPane.widthProperty(), d -> FXUtils.setLimitWidth(dependenciesList, d.doubleValue()));
            FXUtils.smoothScrolling(scrollPane);
            FXUtils.setOverflowHidden(scrollPane, 8);
            spinnerPane.setContent(scrollPane);
            box.getChildren().add(spinnerPane);
            VBox.setVgrow(spinnerPane, Priority.SOMETIMES);

            this.setBody(box);

            String installLabel = switch (type) {
                case MODPACK -> i18n("install.modpack");
                case DATAPACK -> i18n("fsl.datapack.install");
                // FSL: the plain install only puts this very file into the mods folder
                case MOD -> i18n("fsl.mods.install_plain");
                default -> i18n("mods.install");
            };

            JFXButton downloadButton = null;
            if (selfPage.callback != null) {
                downloadButton = new JFXButton(installLabel);
                downloadButton.getStyleClass().add("dialog-accept");
                downloadButton.setOnAction(e -> {
                    if (type == RemoteAddon.Type.MODPACK || !spinnerPane.isLoading() && spinnerPane.getFailedReason() == null) {
                        fireEvent(new DialogCloseEvent());
                    }
                    selfPage.download(mod, version);
                });
            }

            // FSL: "one-click install" -- this file plus every mod it requires, with each dependency
            // picked to match the instance's game version and mod loaders
            JFXButton oneClickButton = null;
            if (selfPage.callback != null && type == RemoteAddon.Type.MOD) {
                oneClickButton = new JFXButton(i18n("fsl.mods.install_one_click"));
                oneClickButton.getStyleClass().add("dialog-accept");
                oneClickButton.setOnAction(e -> {
                    if (!spinnerPane.isLoading() && spinnerPane.getFailedReason() == null) {
                        fireEvent(new DialogCloseEvent());
                    }
                    selfPage.installWithDependencies(mod, version);
                });
            }

            JFXButton saveAsButton = new JFXButton(i18n("mods.save_as"));
            saveAsButton.getStyleClass().add("dialog-accept");
            saveAsButton.setOnAction(e -> {
                if (!spinnerPane.isLoading() && spinnerPane.getFailedReason() == null) {
                    fireEvent(new DialogCloseEvent());
                }
                selfPage.saveAs(version);
            });

            JFXButton cancelButton = new JFXButton(i18n("button.cancel"));
            cancelButton.getStyleClass().add("dialog-cancel");
            cancelButton.setOnAction(e -> fireEvent(new DialogCloseEvent()));

            if (oneClickButton != null) {
                this.setActions(oneClickButton, downloadButton, saveAsButton, cancelButton);
            } else if (downloadButton == null) {
                this.setActions(saveAsButton, cancelButton);
            } else {
                this.setActions(downloadButton, saveAsButton, cancelButton);
            }

            this.prefWidthProperty().bind(Controllers.getDecorator().contentWidthProperty().multiply(0.7));
            this.prefHeightProperty().bind(Controllers.getDecorator().contentHeightProperty().multiply(0.8));

            onEscPressed(this, cancelButton::fire);
        }

        private void loadDependencies(RemoteAddon.Version version, DownloadPage selfPage, SpinnerPane spinnerPane, ComponentList dependenciesList) {
            spinnerPane.setLoading(true);
            Task.composeAsync(() -> {
                // TODO: Massive tasks may cause OOM.
                EnumMap<RemoteAddon.DependencyType, Pair<Label, List<DependencyAddonItem>>> dependencies = new EnumMap<>(RemoteAddon.DependencyType.class);
                AtomicBoolean hasBroken = new AtomicBoolean(false);
                List<Task<?>> queue = new ArrayList<>(version.dependencies().size());
                for (RemoteAddon.Dependency dependency : version.dependencies()) {
                    if (dependency.getType() == RemoteAddon.DependencyType.INCOMPATIBLE) continue;
                    if (dependency.getType() == RemoteAddon.DependencyType.BROKEN) {
                        hasBroken.set(true);
                        continue;
                    }

                    if (!dependencies.containsKey(dependency.getType())) {
                        Label title = new Label(DependencyAddonItem.translateDependencyType(dependency.getType()));
                        title.setPadding(new Insets(0, 8, 0, 8));
                        List<DependencyAddonItem> list = new ArrayList<>();
                        dependencies.put(dependency.getType(), Pair.pair(title, list));
                    }

                    queue.add(Task.supplyAsync(Schedulers.io(), () -> dependency.load(selfPage.page.getDownloadProvider()))
                            .setSignificance(Task.TaskSignificance.MINOR)
                            .thenAcceptAsync(Schedulers.javafx(), dep -> {
                                if (dep == RemoteAddon.BROKEN) {
                                    hasBroken.set(true);
                                    return;
                                }
                                DependencyAddonItem dependencyAddonItem = new DependencyAddonItem(selfPage.page, dep,
                                        selfPage.instanceReference, DependencyConstraint.of(dependency, version.name()));
                                var listener = FXUtils.onWeakChangeAndOperate(dependenciesList.widthProperty(), d -> FXUtils.setLimitWidth(dependencyAddonItem, d.doubleValue()));
                                dependencyAddonItem.getProperties().put("DependencyAddonItem.width", listener);
                                dependencies.get(dependency.getType()).value().add(dependencyAddonItem);
                            })
                            .setSignificance(Task.TaskSignificance.MINOR));
                }

                return Task.allOf(queue).thenSupplyAsync(() -> {
                    var dependenciesStream = dependencies.values().stream().flatMap(types -> {
                        if (types.value().isEmpty()) return Stream.empty();
                        return Stream.concat(
                                Stream.of(types.key()),
                                types.value().stream().sorted(Comparator.comparing(item -> item.addon.slug(), String.CASE_INSENSITIVE_ORDER)));
                    });
                    if (!hasBroken.get()) {
                        return dependenciesStream;
                    } else {
                        Label warning = new Label(i18n("addon.dependencies.has_broken"));
                        warning.setWrapText(true);
                        warning.setPadding(new Insets(0, 8, 0, 8));
                        return Stream.concat(
                                Stream.of(warning),
                                dependenciesStream
                        );
                    }
                });
            }).whenComplete(Schedulers.javafx(), (result, exception) -> {
                if (exception == null) {
                    dependenciesList.getContent().setAll(result.toList());
                    spinnerPane.setFailedReason(null);
                } else {
                    dependenciesList.getContent().setAll();
                    spinnerPane.setFailedReason(i18n("download.failed.refresh"));
                }
                spinnerPane.setLoading(false);
            }).start();
        }

        private void loadVersionPageUrl(RemoteAddon.Version version, RemoteAddonRepository repo, JFXHyperlink button) {
            Task.supplyAsync(() -> repo.getVersionPageUrl(version))
                    .whenComplete(Schedulers.javafx(), (result, exception) -> {
                        if (exception == null && StringUtils.isNotBlank(result)) {
                            button.setExternalLink(result);
                            button.setDisable(false);
                        } else {
                            LOG.warning("Failed to load addon version page url", exception);
                        }
                    })
                    .start();
        }
    }

    private static final class AddonChangelog extends JFXDialogLayout {

        public AddonChangelog(RemoteAddon.Version version, RemoteAddonRepository repo, DownloadProvider provider) {
            setHeading(new HBox(new Label(i18n("addon.changelog") + " - " + version.name())));

            VBox box = new VBox(8);
            box.setPadding(new Insets(8));

            SpinnerPane spinnerPane = new SpinnerPane();
            ScrollPane scrollPane = new ScrollPane();
            scrollPane.setFitToWidth(true);
            scrollPane.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            FXUtils.setOverflowHidden(scrollPane, 8);

            loadChangelog(version, repo, provider, spinnerPane, scrollPane);
            spinnerPane.setOnFailedAction(e -> loadChangelog(version, repo, provider, spinnerPane, scrollPane));

            spinnerPane.setContent(scrollPane);
            box.getChildren().add(spinnerPane);
            VBox.setVgrow(spinnerPane, Priority.SOMETIMES);

            this.setBody(box);

            JFXButton closeButton = new JFXButton(i18n("button.ok"));
            closeButton.getStyleClass().add("dialog-accept");
            closeButton.setOnAction(e -> fireEvent(new DialogCloseEvent()));

            setActions(closeButton);

            this.prefWidthProperty().bind(Controllers.getDecorator().contentWidthProperty().multiply(0.7));
            this.prefHeightProperty().bind(Controllers.getDecorator().contentHeightProperty().multiply(0.8));

            onEscPressed(this, closeButton::fire);
        }

        private void loadChangelog(RemoteAddon.Version version, RemoteAddonRepository repo, DownloadProvider provider, SpinnerPane spinnerPane, ScrollPane scrollPane) {
            spinnerPane.setLoading(true);
            Task.supplyAsync(() ->
                    StringUtils.convertToHtml(
                            repo.getAddonChangelog(provider, version.projectId(), version.versionId()),
                            "238222".equals(version.projectId()) // https://github.com/HMCL-dev/HMCL/pull/4828#issuecomment-3791068569 FUCK YOU JEI, FUCK YOU CURSEFORGE
                    )
            ).whenComplete(Schedulers.javafx(), (result, exception) -> {
                if (exception == null) {
                    String changelog = StringUtils.isNotBlank(result) ? result : i18n("addon.changelog.empty");
                    scrollPane.setContent(FXUtils.renderAddonChangelog(changelog, repo.getBaseUrl()));
                    FXUtils.smoothScrolling(scrollPane);
                    spinnerPane.setFailedReason(null);
                } else {
                    spinnerPane.setFailedReason(i18n("download.failed.refresh"));
                }
                spinnerPane.setLoading(false);
            }).start();
        }
    }

    @FunctionalInterface
    public interface DownloadCallback {
        void download(DownloadProvider downloadProvider, HMCLGameRepository repository, @Nullable GameInstanceID instanceId, RemoteAddon addon, RemoteAddon.Version file);
    }
}
