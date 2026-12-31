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
package org.jackhuang.hmcl.ui.fsl.ds;

import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.upgrade.VersionsIndex;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.NotNullByDefault;

import java.util.List;
import java.util.regex.Pattern;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// One line of the version history page: the version number with its badges on the left, one button
/// per published file on the right.
///
/// A version whose file was trimmed from the bucket still appears, but that file is shown as a faded
/// "not available" tag instead of a button, so nothing on the line can be clicked into a 404.
@NotNullByDefault
public final class FslVersionRow extends HBox {

    /// The launcher version looks like `2.0.39`; a development build reports `@develop@` instead and
    /// must not be compared as a version number.
    private static final Pattern NUMERIC_VERSION = Pattern.compile("\\d+(\\.\\d+)*");

    /// The files offered on this line, in the order users look for them.
    private static final List<VersionsIndex.Kind> ARTIFACTS =
            List.of(VersionsIndex.Kind.JAR, VersionsIndex.Kind.EXE, VersionsIndex.Kind.ZIP);

    public FslVersionRow(VersionsIndex index, VersionsIndex.Entry entry) {
        getStyleClass().add("fsl-version-row");
        setSpacing(12);
        setAlignment(Pos.CENTER_LEFT);

        Label number = Fsl.title("v" + entry.version());
        number.getStyleClass().add("fsl-version-number");

        HBox tags = new HBox(6);
        tags.getStyleClass().add("fsl-version-tags");
        tags.setAlignment(Pos.CENTER_LEFT);
        addTag(tags, index, entry);

        VBox text = new VBox(4, number, tags);
        text.setAlignment(Pos.CENTER_LEFT);
        text.setMinWidth(0);
        HBox.setHgrow(text, Priority.ALWAYS);

        HBox artifacts = new HBox(8);
        artifacts.getStyleClass().add("fsl-version-artifacts");
        artifacts.setAlignment(Pos.CENTER_RIGHT);
        artifacts.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        for (VersionsIndex.Kind kind : ARTIFACTS) {
            artifacts.getChildren().add(artifact(entry, kind));
        }

        getChildren().addAll(text, artifacts);
    }

    /// Adds the "latest" / "current" badges, skipping the ones that do not apply.
    private static void addTag(HBox tags, VersionsIndex index, VersionsIndex.Entry entry) {
        String latest = index.latest();
        if (latest != null && VersionNumber.compare(entry.version(), latest) == 0) {
            Label chip = Fsl.chip(i18n("fsl.versions.latest"));
            chip.getStyleClass().add("fsl-version-tag-latest");
            tags.getChildren().add(chip);
        }

        String running = Metadata.VERSION;
        if (NUMERIC_VERSION.matcher(running).matches()
                && VersionNumber.compare(entry.version(), running) == 0) {
            Label chip = Fsl.chip(i18n("fsl.versions.current"));
            chip.getStyleClass().add("fsl-version-tag-current");
            tags.getChildren().add(chip);
        }

        long size = 0;
        for (VersionsIndex.Artifact artifact : entry.files().values()) {
            if (artifact.available()) {
                size += artifact.size();
            }
        }
        Label total = Fsl.muted(i18n("fsl.versions.row_size", FileUtils.parseFileSize(size)));
        total.getStyleClass().add("fsl-version-size");
        tags.getChildren().add(total);
    }

    /// A download button for `kind`, or a faded tag when the publisher did not upload it.
    private static javafx.scene.Node artifact(VersionsIndex.Entry entry, VersionsIndex.Kind kind) {
        String name = kind.name();
        VersionsIndex.Artifact artifact = entry.get(kind);
        if (artifact == null || !artifact.available()) {
            Label missing = Fsl.chip(i18n("fsl.versions.unavailable", name));
            missing.getStyleClass().add("fsl-version-missing");
            missing.setOpacity(0.5);
            return missing;
        }

        Button button = Fsl.button(
                i18n("fsl.versions.download", name, FileUtils.parseFileSize(artifact.size())),
                SVG.DOWNLOAD, Fsl.ButtonKind.SECONDARY);
        String url = artifact.url();
        button.setOnAction(e -> FXUtils.openLink(url));
        return button;
    }
}
