/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2020  huangyuhui <huanghongxun2008@126.com> and contributors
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
import org.jackhuang.hmcl.task.FileDownloadTask.IntegrityCheck;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public record RemoteVersion(UpdateChannel channel, String version, List<String> urls, Type type, @Nullable IntegrityCheck integrityCheck,
                            boolean preview, boolean force, @Nullable String changelog, @Nullable String page,
                            String source,
                            /// FSL: what each update source declares for this version, keyed by site name.
                            /// Kept apart so the check can pick one source afterwards instead of shuffling
                            /// every URL into one list with the winner on top.
                            Map<String, List<String>> urlsBySite) {

    /// FSL: a version that already knows its download list only; no per-site view.
    public RemoteVersion(UpdateChannel channel, String version, List<String> urls, Type type, @Nullable IntegrityCheck integrityCheck,
                         boolean preview, boolean force, @Nullable String changelog, @Nullable String page,
                         String source) {
        this(channel, version, urls, type, integrityCheck, preview, force, changelog, page, source, Map.of());
    }

    public RemoteVersion {
        urls = List.copyOf(urls);
        Map<String, List<String>> copy = new LinkedHashMap<>();
        urlsBySite.forEach((site, siteUrls) -> copy.put(site, List.copyOf(siteUrls)));
        urlsBySite = java.util.Collections.unmodifiableMap(copy);
    }

    /// FSL: what a real SHA-1 looks like; anything else is a placeholder.
    private static final Pattern SHA1_PATTERN = Pattern.compile("[0-9a-fA-F]{40}");

    /// FSL: asks every source (Gitee and GitHub) at the same time on each check.
    /// The newest version found wins; download URLs from every source that offers
    /// that same jar are merged, so the download can use either side.
    public static RemoteVersion fetch(UpdateChannel channel, boolean preview, List<String> sources) throws IOException {
        List<CompletableFuture<RemoteVersion>> futures = sources.stream()
                .map(source -> CompletableFuture.supplyAsync(() -> {
                    try {
                        return parse(channel, preview, NetworkUtils.doGet(source), sourceName(source));
                    } catch (IOException e) {
                        throw new CompletionException(new IOException("Update source " + source + " failed", e));
                    }
                }, Schedulers.io()))
                .toList();

        List<RemoteVersion> found = new ArrayList<>();
        IOException failure = null;
        // FSL: every site is asked at the same time and they are all awaited together. The old
        // loop waited for them one after another against a single deadline, so a slow site could
        // eat the whole budget and the sites queued behind it were reported as unreachable
        // without ever being looked at.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FETCH_DEADLINE_MILLIS);
        CompletableFuture<Void> allSources = CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]));
        try {
            allSources.get(Math.max(deadline - System.nanoTime(), 0), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            LOG.warning("Update sources did not all answer within " + FETCH_DEADLINE_MILLIS + " ms");
        } catch (InterruptedException e) {
            futures.forEach(future -> future.cancel(true));
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while checking for update", e);
        } catch (ExecutionException e) {
            // A failed site is reported below, one by one.
        }

        for (CompletableFuture<RemoteVersion> future : futures) {
            if (!future.isDone() || future.isCancelled()) {
                future.cancel(true);
                LOG.warning("Update source did not answer within " + FETCH_DEADLINE_MILLIS + " ms");
                if (failure == null) failure = new IOException("All update sources failed");
                continue;
            }
            try {
                found.add(future.join());
            } catch (CompletionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                if (cause instanceof CompletionException && cause.getCause() != null) {
                    cause = cause.getCause();
                }
                if (!(cause instanceof IOException)) {
                    cause = e;
                }
                LOG.warning("Failed to check one update source", cause);
                if (failure == null) failure = new IOException("All update sources failed");
                failure.addSuppressed(cause);
            }
        }
        if (found.isEmpty()) {
            throw failure != null ? failure : new IOException("No update source");
        }

        RemoteVersion newest = found.get(0);
        for (RemoteVersion v : found) {
            if (VersionNumber.compare(v.version(), newest.version()) > 0) newest = v;
        }

        // FSL: every source keeps its own download list. The merged list stays as a fallback for
        // the case where no network test can run; the source actually used is picked afterwards as
        // a whole, instead of splicing the fastest site's URL to the front of a mixed list.
        Map<String, List<String>> urlsBySite = new LinkedHashMap<>();
        List<String> urls = new ArrayList<>();
        for (RemoteVersion v : found) {
            if (!v.version().equals(newest.version()) || !Objects.equals(v.integrityCheck(), newest.integrityCheck())) {
                continue;
            }
            urlsBySite.put(v.source(), List.copyOf(v.urls()));
            for (String u : v.urls()) {
                if (!urls.contains(u)) urls.add(u);
            }
        }
        return new RemoteVersion(newest.channel(), newest.version(), urls, newest.type(), newest.integrityCheck(),
                newest.preview(), newest.force(), newest.changelog(), newest.page(),
                urls.isEmpty() ? newest.source() : sourceName(urls.get(0)), urlsBySite);
    }

    /// Sites ("Gitee", "GitHub", ...) this version can be downloaded from, in download order.
    public List<String> sources() {
        List<String> names = new ArrayList<>();
        for (String u : urls) {
            String name = sourceName(u);
            if (!names.contains(name)) names.add(name);
        }
        return List.copyOf(names);
    }

    /// The same version, downloaded from `chosen` first (the other site is only a backup if it fails).
    public RemoteVersion withSource(String chosen) {
        return new RemoteVersion(channel, version, orderUrls(urls, chosen), type, integrityCheck,
                preview, force, changelog, page, chosen, urlsBySite);
    }

    /// FSL: one probe per site that can really serve this jar, never one per URL. A site that only
    /// publishes metadata — Gitee, whose releases carry no jar any more — is not a download source
    /// and does not take part in the test; once it ships a jar of its own it shows up here by itself.
    private Map<String, String> probeTargets() {
        Map<String, String> targets = new LinkedHashMap<>();
        urlsBySite.forEach((site, siteUrls) -> {
            for (String url : siteUrls) {
                if (sourceName(url).equals(site)) {
                    targets.put(site, url);
                    break;
                }
            }
        });
        for (String url : urls) {
            targets.putIfAbsent(sourceName(url), url);
        }
        return targets;
    }

    /// FSL: the sites are tested at the same time, and the winner is then used as the update
    /// source — one site, with the download list that site declares for this version. Nothing is
    /// put in front of anything else: the site that measured fastest is the only site downloaded
    /// from, so what the settings page shows and where the jar comes from cannot drift apart.
    public RemoteVersion withFastestSource() {
        Map<String, String> targets = probeTargets();
        if (targets.size() < 2) return this;

        List<String> sites = new ArrayList<>(targets.keySet());
        List<CompletableFuture<Probe>> probes = new ArrayList<>(sites.size());
        for (String site : sites) {
            String url = targets.get(site);
            probes.add(CompletableFuture.supplyAsync(() -> probeSpeed(url), Schedulers.io()));
        }

        // FSL: waiting for the probes costs about as long as the slowest of them, never more than
        // PROBE_DEADLINE_MILLIS; a site still silent when the budget runs out is dropped on its own.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROBE_DEADLINE_MILLIS);
        CompletableFuture<Void> allProbes = CompletableFuture.allOf(probes.toArray(new CompletableFuture<?>[0]));
        try {
            allProbes.get(Math.max(deadline - System.nanoTime(), 0), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            LOG.info("Network test stopped waiting after " + PROBE_DEADLINE_MILLIS + " ms");
        } catch (InterruptedException e) {
            probes.forEach(probe -> probe.cancel(true));
            Thread.currentThread().interrupt();
            return this;
        } catch (ExecutionException e) {
            // probeSpeed never throws; a site that cannot be reached simply reports 0 bytes/s.
        }

        String fastest = null;
        double fastestSpeed = 0;
        for (int i = 0; i < sites.size(); i++) {
            String site = sites.get(i);
            CompletableFuture<Probe> probe = probes.get(i);
            Probe result;
            if (probe.isDone() && !probe.isCancelled() && !probe.isCompletedExceptionally()) {
                result = probe.getNow(Probe.UNREACHABLE);
            } else {
                probe.cancel(true);
                result = Probe.UNREACHABLE;
            }
            if (result == null) result = Probe.UNREACHABLE;

            LOG.info("Network test for " + site + ": " + Math.round(result.speed()) + " bytes/s"
                    + (result.firstByteMillis() >= 0 ? ", first byte in " + result.firstByteMillis() + " ms" : "")
                    + " (" + targets.get(site) + ")" + result.trace());
            if (result.speed() > fastestSpeed) {
                fastestSpeed = result.speed();
                fastest = site;
            }
        }

        if (fastest == null) {
            LOG.warning("No update source answered the network test, keeping " + source);
            return this;
        }

        List<String> chosen = downloadUrlsOf(fastest);
        if (chosen.isEmpty()) {
            LOG.warning("Network test picked " + fastest + " but it declares no download for " + version
                    + ", keeping " + source);
            return this;
        }

        LOG.info("Network test chose update source " + fastest + " (" + Math.round(fastestSpeed)
                + " bytes/s, " + targets.get(fastest) + "), downloading from " + chosen);
        return new RemoteVersion(channel, version, chosen, type, integrityCheck,
                preview, force, changelog, page, fastest, urlsBySite);
    }

    /// FSL: the download list of one site — its own URLs for this jar first, then the rest of what
    /// that site declares for it (mirrors of the same jar). No other site is mixed in.
    private List<String> downloadUrlsOf(String site) {
        List<String> own = new ArrayList<>();
        List<String> declared = urlsBySite.get(site);
        if (declared != null) {
            for (String url : declared) {
                if (sourceName(url).equals(site) && !own.contains(url)) own.add(url);
            }
        }
        for (String url : urls) {
            if (sourceName(url).equals(site) && !own.contains(url)) own.add(url);
        }
        if (own.isEmpty() && declared != null) {
            own.addAll(declared);
        }
        return List.copyOf(own);
    }

    /// FSL: one speed measurement: bytes per second, when the first byte of the payload arrived
    /// (counted from the start of the probe, redirects included) and the redirect chain walked.
    private record Probe(double speed, long firstByteMillis, String trace) {
        static final Probe UNREACHABLE = new Probe(0, -1, "");
    }

    /// FSL: the network test only has to tell the sites apart, so a small sample is enough.
    private static final int PROBE_BYTES = 8 * 1024;
    /// FSL: budget of a single connection inside a probe, and of the whole redirect chain.
    private static final long PROBE_MILLIS = 3000;
    private static final long PROBE_DEADLINE_MILLIS = 6000;
    /// FSL: GitHub and Gitee answer with a redirect to their CDN; walking it is part of the cost.
    private static final int MAX_PROBE_REDIRECTS = 5;
    /// FSL: hard budget for fetching every update JSON; sites still silent by then are dropped.
    // FSL: GitHub answers the update JSON through two redirects and regularly needs 2.5–3 s from
    // mainland China and from a proxied overseas exit; a 5 s budget quietly dropped it and left
    // only the Tencent COS mirror in the update card.
    private static final long FETCH_DEADLINE_MILLIS = 8000;

    /// Bytes per second while reading the start of `url`; 0 if the site cannot be reached.
    /// FSL: redirects are walked by hand instead of through NetworkUtils.resolveConnection, which
    /// resets the timeouts to its own 10 s default and made a single probe wait far longer than
    /// the budget above.
    private static Probe probeSpeed(String url) {
        long start = System.nanoTime();
        StringBuilder trace = new StringBuilder();
        String current = url;
        for (int hop = 0; hop <= MAX_PROBE_REDIRECTS; hop++) {
            if (elapsedMillis(start) > PROBE_DEADLINE_MILLIS) {
                trace.append(" | budget spent before the body arrived");
                return new Probe(0, -1, trace.toString());
            }
            HttpURLConnection conn = null;
            try {
                conn = NetworkUtils.createHttpConnection(current);
                conn.setConnectTimeout((int) PROBE_MILLIS);
                conn.setReadTimeout((int) PROBE_MILLIS);
                int code = conn.getResponseCode();
                trace.append(" | ").append(code).append(' ').append(URI.create(current).getHost())
                        .append(" @").append(elapsedMillis(start)).append("ms");
                if (code / 100 == 3) {
                    String location = conn.getHeaderField("Location");
                    if (location == null) return new Probe(0, -1, trace.append(" (no Location)").toString());
                    current = URI.create(current).resolve(location).toString();
                    continue;
                }
                if (code / 100 != 2) return new Probe(0, -1, trace.append(" (not 2xx)").toString());

                long firstByte = -1;
                long read = 0;
                byte[] buffer = new byte[8192];
                try (InputStream in = conn.getInputStream()) {
                    int n;
                    while (read < PROBE_BYTES && (n = in.read(buffer)) != -1) {
                        if (firstByte < 0) firstByte = elapsedMillis(start);
                        read += n;
                        if (elapsedMillis(start) > PROBE_DEADLINE_MILLIS) break;
                    }
                }
                double seconds = Math.max((System.nanoTime() - start) / 1e9, 0.001);
                return new Probe(read / seconds, firstByte, trace.append(" | bytes=").append(read).toString());
            } catch (IOException | RuntimeException e) {
                String reason = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
                trace.append(" | ").append(reason).append(" @").append(elapsedMillis(start)).append("ms");
                LOG.warning("Network test failed for " + current + " (" + reason + ")");
                return new Probe(0, -1, trace.toString());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return new Probe(0, -1, trace.append(" (too many redirects)").toString());
    }

    private static long elapsedMillis(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    /// Moves the download URLs hosted on `preferred` (e.g. "GitHub") to the front, keeping the rest in order.
    static List<String> orderUrls(List<String> urls, String preferred) {
        List<String> ordered = new ArrayList<>(urls.size());
        for (String u : urls) {
            if (sourceName(u).equals(preferred)) ordered.add(u);
        }
        for (String u : urls) {
            if (!sourceName(u).equals(preferred)) ordered.add(u);
        }
        return List.copyOf(ordered);
    }

    /// Readable name of an update source: "Gitee", "GitHub", or the host.
    public static String sourceName(String url) {
        String host;
        try {
            host = Objects.requireNonNullElse(URI.create(url).getHost(), "");
        } catch (IllegalArgumentException e) {
            host = "";
        }
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.equals("gitee.com") || lower.endsWith(".gitee.com")) return "Gitee";
        if (lower.equals("github.com") || lower.endsWith(".github.com")) return "GitHub";
        // FSL: releases are mirrored on Tencent COS as well; keep a readable name instead of the
        // bare bucket host in the update dialog and the settings page.
        if (lower.endsWith(".myqcloud.com")) return "Tencent COS";
        // FSL: GitHub accelerators are still GitHub releases; show them as "GitHub" instead of the
        // proxy host name in the settings page.
        if (lower.endsWith("ghfast.top") || lower.endsWith("gh-proxy.com") || lower.endsWith("ghproxy.net"))
            return "GitHub";
        return host.isEmpty() ? url : host;
    }

    private static RemoteVersion parse(UpdateChannel channel, boolean preview, String text, String source) throws IOException {
        try {
            JsonObject response = JsonUtils.fromNonNullJson(text, JsonObject.class);
            String version = Optional.ofNullable(response.get("version")).map(JsonElement::getAsString).orElseThrow(() -> new IOException("version is missing"));
            String jarUrl = Optional.ofNullable(response.get("jar")).map(JsonElement::getAsString).orElse(null);
            String jarHash = Optional.ofNullable(response.get("jarsha1")).map(JsonElement::getAsString).orElse(null);
            // FSL: a sha1 that is empty, all zeros or not 40 hex chars is a placeholder left behind
            // by a release script. Quietly downgrading it to "no checksum" would let the launcher
            // download and run an unverified jar, so the metadata of this source is rejected and the
            // other update source (or the next check) is used instead.
            if (jarHash != null && !isUsableSha1(jarHash)) {
                throw new IOException("Malformed jarsha1 '" + jarHash + "' from " + source);
            }
            boolean force = Optional.ofNullable(response.get("force")).map(JsonElement::getAsBoolean).orElse(false);
            // FSL: release notes and release page are carried in the update JSON itself
            String changelog = Optional.ofNullable(response.get("changelog")).map(JsonElement::getAsString).orElse(null);
            String page = Optional.ofNullable(response.get("page")).map(JsonElement::getAsString).orElse(null);
            if (jarUrl != null) {
                // FSL: "mirrors" lists other download URLs for the same jar
                List<String> urls = new ArrayList<>();
                urls.add(jarUrl);
                JsonElement mirrors = response.get("mirrors");
                if (mirrors != null && mirrors.isJsonArray()) {
                    for (JsonElement mirror : mirrors.getAsJsonArray()) {
                        String m = mirror.getAsString();
                        if (!urls.contains(m)) urls.add(m);
                    }
                }
                IntegrityCheck check = jarHash == null ? null
                        : new IntegrityCheck("SHA-1", jarHash.toLowerCase(Locale.ROOT));
                return new RemoteVersion(channel, version, List.copyOf(urls), Type.JAR, check, preview, force, changelog, page, source);
            } else {
                throw new IOException("No download url is available");
            }
        } catch (JsonParseException | IllegalStateException | UnsupportedOperationException e) {
            throw new IOException("Malformed response", e);
        }
    }

    /// FSL: SHA-1 values that actually carry information, as opposed to release-script placeholders.
    private static boolean isUsableSha1(String hash) {
        if (!SHA1_PATTERN.matcher(hash).matches()) {
            return false;
        }
        return !hash.chars().allMatch(c -> c == '0');
    }

    @Override
    public @NotNull String toString() {
        return "[" + version + " from " + source + ", " + urls + "]";
    }

    public enum Type {
        JAR
    }
}
