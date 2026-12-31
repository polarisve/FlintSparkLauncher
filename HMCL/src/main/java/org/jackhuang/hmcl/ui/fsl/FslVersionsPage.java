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

import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.ui.fsl.ds.Fsl;
import org.jackhuang.hmcl.ui.fsl.ds.FslTabs;
import org.jackhuang.hmcl.ui.fsl.ds.FslUpdateCard;
import org.jackhuang.hmcl.ui.fsl.ds.FslVersionRow;
import org.jackhuang.hmcl.upgrade.VersionsIndex;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// The in-launcher list of every published launcher version.
///
/// Previously the only way to see old versions was to open the release bucket in a browser and read
/// its folder listing. This page renders the same information inside the launcher, straight from
/// `versions.json`, and offers the published file of each version for download.
///
/// The page keeps working while offline: the manifest parsed during this session is reused, so coming
/// back to the page does not blank it out while a refresh runs in the background.
@NotNullByDefault
public final class FslVersionsPage extends StackPane implements DecoratorPage {
    /// The artifact kinds the user can filter by. [#ALL] shows every version.
    public enum Filter {
        ALL, JAR, EXE, ZIP
    }

    /// Formats `generatedAt` for the header; anything unparsable is shown as published.
    private static final DateTimeFormatter GENERATED_AT_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>(this, "state");
    private final FslUpdateCard header =
            new FslUpdateCard(i18n("fsl.versions.title"), SVG.LIST.createIcon(18));
    private final FslTabs<Filter> tabs = new FslTabs<>();

    /// The rows themselves; rebuilt whole whenever the manifest or the filter changes.
    private final VBox rows = new VBox(8);

    /// Shown in the middle of the list area while loading, after a failure, or when nothing matches.
    private final Label hint = Fsl.muted("");

    private final Button refreshButton =
            Fsl.button(i18n("fsl.versions.refresh"), SVG.REFRESH, Fsl.ButtonKind.GHOST);

    /// The manifest currently on screen, or `null` before the first successful load.
    private @Nullable VersionsIndex index;

    /// Whether a fetch is in flight, which keeps [#refreshButton] disabled.
    private boolean loading;

    /// Opens the page, replacing whatever is currently shown.
    public static void open() {
        Controllers.navigate(new FslVersionsPage());
    }

    private FslVersionsPage() {
        state.set(State.fromTitle(i18n("fsl.versions.title")));
        getStyleClass().add("gray-background");

        header.trailing().setSpacing(8);
        header.trailing().setPadding(new Insets(0, 16, 0, 0));
        header.trailing().getChildren().add(refreshButton);
        refreshButton.setOnAction(e -> reload());

        tabs.addItem(Filter.ALL, SVG.LIST, i18n("fsl.versions.filter.all"));
        tabs.addItem(Filter.JAR, SVG.DOWNLOAD, i18n("fsl.versions.filter.jar"));
        tabs.addItem(Filter.EXE, SVG.DOWNLOAD, i18n("fsl.versions.filter.exe"));
        tabs.addItem(Filter.ZIP, SVG.DOWNLOAD, i18n("fsl.versions.filter.zip"));
        // FslTabs only reports the click; selecting is up to the page.
        tabs.setOnActivate(key -> tabs.selectedProperty().set(key));
        tabs.selectedProperty().addListener((o, oldFilter, newFilter) -> rebuild());
        tabs.selectedProperty().set(Filter.ALL);

        HBox filterRow = new HBox(tabs);
        filterRow.setAlignment(Pos.CENTER_LEFT);
        filterRow.setPadding(new Insets(0, 12, 0, 12));

        ScrollPane scroll = new ScrollPane(rows);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.getStyleClass().add("fsl-versions-scroll");

        rows.setPadding(new Insets(10, 12, 12, 12));

        hint.setAlignment(Pos.CENTER);
        hint.setMaxWidth(Double.MAX_VALUE);
        hint.setVisible(false);

        StackPane body = new StackPane(scroll, hint);
        VBox.setVgrow(body, Priority.ALWAYS);

        VBox root = new VBox(10, header, filterRow, body);
        root.setPadding(new Insets(10, 0, 0, 0));
        getChildren().add(root);

        @Nullable VersionsIndex cached = VersionsIndex.cached();
        if (cached != null) {
            // Something was fetched earlier in this session: show it at once, refresh behind it.
            index = cached;
            apply(cached);
        } else {
            setHint(i18n("fsl.versions.loading"));
            header.setStatus(i18n("fsl.versions.loading"), FslUpdateCard.Tone.BUSY);
        }

        reload();
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state.getReadOnlyProperty();
    }

    /// Re-fetches the manifest. The decorator may call this, hence the override.
    @Override
    public void refresh() {
        reload();
    }

    private void reload() {
        if (loading) {
            return;
        }
        loading = true;
        refreshButton.setDisable(true);

        if (index == null) {
            setHint(i18n("fsl.versions.loading"));
        }
        header.setStatus(i18n("fsl.versions.loading"), FslUpdateCard.Tone.BUSY);

        VersionsIndex.fetchAsync().whenComplete((fetched, error) ->
                // Hop back to the JavaFX thread before touching any node.
                Schedulers.javafx().execute(() -> onFetched(fetched, error)));
    }

    /// Applies the result of [#reload()] on the JavaFX thread.
    private void onFetched(@Nullable VersionsIndex fetched, @Nullable Throwable error) {
        loading = false;
        refreshButton.setDisable(false);

        if (error != null || fetched == null) {
            Throwable cause = error instanceof java.util.concurrent.CompletionException
                    && error.getCause() != null
                    ? error.getCause()
                    : error;
            if (index == null) {
                // Nothing to show: replace the list with the failure and a way to retry.
                setHint(i18n("fsl.versions.failed",
                        cause == null ? "" : String.valueOf(cause.getMessage())));
                header.setStatus(i18n("fsl.versions.failed", ""), FslUpdateCard.Tone.ERROR);
            } else {
                // Keep the list from the previous load; only the status line reports the failure.
                header.setStatus(i18n("fsl.versions.failed_stale"), FslUpdateCard.Tone.ERROR);
            }
            return;
        }

        index = fetched;
        apply(fetched);
    }

    /// Puts a freshly loaded manifest on screen.
    private void apply(VersionsIndex loaded) {
        String generated = formatGeneratedAt(loaded.generatedAt());
        String summary = i18n("fsl.versions.summary",
                loaded.latest() == null ? "" : loaded.latest(),
                loaded.count(),
                FileUtils.parseFileSize(loaded.totalBytes()));
        header.setStatus(generated.isEmpty()
                        ? summary
                        : summary + " " + i18n("fsl.versions.generated", generated),
                FslUpdateCard.Tone.NORMAL);

        rebuild();
    }

    /// Rebuilds the rows for the current filter.
    private void rebuild() {
        rows.getChildren().clear();

        @Nullable VersionsIndex loaded = index;
        if (loaded == null) {
            return;
        }

        List<VersionsIndex.Entry> shown = new ArrayList<>();
        Filter filter = tabs.selectedProperty().get() == null ? Filter.ALL : tabs.selectedProperty().get();
        for (VersionsIndex.Entry entry : loaded.versions()) {
            if (filter == Filter.ALL || entry.has(VersionsIndex.Kind.valueOf(filter.name()))) {
                shown.add(entry);
            }
        }

        if (shown.isEmpty()) {
            rows.setVisible(false);
            setHint(i18n(loaded.isEmpty() ? "fsl.versions.empty" : "fsl.versions.empty_filter"));
            return;
        }

        rows.setVisible(true);
        hint.setVisible(false);
        hint.setManaged(false);

        for (VersionsIndex.Entry entry : shown) {
            rows.getChildren().add(new FslVersionRow(loaded, entry));
        }
    }

    /// Shows `text` in place of the rows.
    private void setHint(String text) {
        hint.setText(text);
        hint.setVisible(true);
        hint.setManaged(true);
        rows.setVisible(false);
    }

    /// Renders `generatedAt` (ISO-8601 with offset) as `yyyy-MM-dd HH:mm`, or `""` when unreadable.
    private static String formatGeneratedAt(@Nullable String generatedAt) {
        if (generatedAt == null || generatedAt.isBlank()) {
            return "";
        }
        try {
            return OffsetDateTime.parse(generatedAt).format(GENERATED_AT_FORMAT);
        } catch (DateTimeParseException e) {
            return "";
        }
    }
}
