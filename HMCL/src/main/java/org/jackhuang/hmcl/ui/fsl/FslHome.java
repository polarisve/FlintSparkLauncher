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

import javafx.animation.FadeTransition;
import javafx.animation.Interpolator;
import javafx.animation.ParallelTransition;
import javafx.animation.ScaleTransition;
import javafx.animation.TranslateTransition;
import javafx.beans.value.ChangeListener;
import javafx.beans.value.ObservableValue;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.util.Duration;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import javafx.scene.control.Button;
import javafx.scene.control.OverrunStyle;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.RowConstraints;
import javafx.scene.text.TextAlignment;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.fsl.ds.Fsl;
import javafx.geometry.Insets;
import javafx.scene.canvas.Canvas;
import javafx.scene.layout.Priority;
import org.jackhuang.hmcl.game.TexturesLoader;
import org.jackhuang.hmcl.setting.Accounts;
import org.jackhuang.hmcl.ui.instances.Instances;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// Building blocks of the FSL home page: side panel cards, right-side content and launch button effects.
@NotNullByDefault
public final class FslHome {

    private FslHome() {
    }

    /// Creates the account card at the top of the home side panel: large avatar, name and login type.
    ///
    /// Clicking it opens the account page.
    public static VBox createAccountCard() {
        Canvas avatar = new Canvas(64, 64);
        Label name = Fsl.title("");
        name.setStyle("-fx-font-size: 15px;");
        VBox card = new VBox(8, avatar, name);
        card.getStyleClass().add("fsl-account-card");
        card.setAlignment(Pos.CENTER);
        card.setOnMouseClicked(e -> Controllers.navigate(Controllers.getAccountListPage()));

        FXUtils.onChangeAndOperate(Accounts.selectedAccountProperty(), account -> {
            if (account == null) {
                TexturesLoader.unbindAvatar(avatar);
                TexturesLoader.drawAvatar(avatar, TexturesLoader.getDefaultSkinImage());
                name.setText(i18n("account.missing"));
            } else {
                TexturesLoader.bindAvatar(avatar, account);
                String profileName = account.getProfileName();
                name.setText(StringUtils.isBlank(profileName) ? account.getProfileID().toString() : profileName);
            }
        });
        return card;
    }

    /// Creates the right side of the home page: the current instance card.
    ///
    /// @param currentGame the currently selected game instance, or `null` when there is none
    /// @return the content node, already aligned for a [StackPane]
    public static VBox createHero(ObservableValue<@Nullable HMCLGameInstance> currentGame) {
        Label instanceName = Fsl.title("");
        instanceName.setStyle("-fx-font-size: 16px;");
        Label state = Fsl.chip(i18n("fsl.home.ready.chip"));
        HBox nameRow = new HBox(8, instanceName, state);
        nameRow.setAlignment(Pos.CENTER_LEFT);
        Label subtitle = Fsl.muted("");

        Button settings = Fsl.button(i18n("fsl.home.action.settings"), SVG.SETTINGS, Fsl.ButtonKind.SECONDARY);
        settings.setOnAction(e -> {
            @Nullable HMCLGameInstance game = currentGame.getValue();
            if (game != null) {
                Instances.modifyGameSettings(game);
            }
        });
        Button manage = Fsl.button(i18n("fsl.home.action.instances"), SVG.DEPLOYED_CODE, Fsl.ButtonKind.SECONDARY);
        manage.setOnAction(e -> Controllers.navigate(Controllers.getGameListPage()));
        Button importWorld = Fsl.button(i18n("fsl.home.world.import"), SVG.ADD, Fsl.ButtonKind.SECONDARY);
        importWorld.setOnAction(e -> {
            @Nullable HMCLGameInstance game = currentGame.getValue();
            if (game != null) new org.jackhuang.hmcl.ui.instances.WorldListPage(new javafx.beans.property.SimpleObjectProperty<>(HMCLGameInstance.Optional.of(game))).add();
        });
        Button exportWorld = Fsl.button(i18n("fsl.home.world.export"), SVG.OUTPUT, Fsl.ButtonKind.SECONDARY);
        exportWorld.setOnAction(e -> {
            @Nullable HMCLGameInstance game = currentGame.getValue();
            if (game != null) exportWorld(game);
        });
        // A fixed 2x2 grid keeps every action the same standard size, whatever the label length
        // of the active language, and centres the label inside each cell.
        GridPane actions = new GridPane();
        actions.setHgap(12);
        actions.setVgap(8);
        actions.setMaxWidth(Double.MAX_VALUE);
        for (int i = 0; i < 2; i++) {
            ColumnConstraints column = new ColumnConstraints();
            column.setPercentWidth(50);
            column.setHgrow(Priority.ALWAYS);
            column.setFillWidth(true);
            actions.getColumnConstraints().add(column);

            RowConstraints row = new RowConstraints();
            row.setMinHeight(ACTION_HEIGHT);
            row.setPrefHeight(ACTION_HEIGHT);
            row.setVgrow(Priority.NEVER);
            actions.getRowConstraints().add(row);
        }
        actions.add(standardAction(settings), 0, 0);
        actions.add(standardAction(manage), 1, 0);
        actions.add(standardAction(importWorld), 0, 1);
        actions.add(standardAction(exportWorld), 1, 1);

        VBox instanceCard = Fsl.card();
        instanceCard.getStyleClass().add("fsl-card-hero");
        // Spare height (the card matches the account card) goes above the buttons, which sit at the bottom
        Region gap = new Region();
        VBox.setVgrow(gap, Priority.ALWAYS);
        instanceCard.getChildren().addAll(Fsl.muted(i18n("fsl.home.current")), nameRow, subtitle, gap, actions);

        VBox hero = new VBox(12, instanceCard, createVersionNews());
        hero.setPadding(new Insets(4));
        hero.setPickOnBounds(false);
        StackPane.setAlignment(hero, Pos.TOP_LEFT);

        FXUtils.onChangeAndOperate(currentGame, game -> {
            boolean has = game != null;
            instanceName.setText(has ? game.getDisplayName() : i18n("fsl.home.no_instance"));
            subtitle.setText(i18n(has ? "fsl.home.ready" : "fsl.home.no_instance.subtitle"));
            state.setVisible(has);
            settings.setDisable(!has);
            importWorld.setDisable(!has);
            exportWorld.setDisable(!has);
        });

        playEntranceOnce(hero);
        return hero;
    }

    /// Exports a world of `game`: directly when it has one, otherwise after picking it from a list.
    private static void exportWorld(HMCLGameInstance game) {
        org.jackhuang.hmcl.task.Task.supplyAsync(() -> org.jackhuang.hmcl.game.World.getWorlds(game.getSavesDirectory()))
                .whenComplete(org.jackhuang.hmcl.task.Schedulers.javafx(), (worlds, error) -> {
                    if (error != null || worlds == null || worlds.isEmpty()) {
                        Controllers.dialog(i18n("fsl.home.world.none"));
                    } else if (worlds.size() == 1) {
                        org.jackhuang.hmcl.ui.instances.WorldManageUIUtils.export(worlds.get(0));
                    } else {
                        VBox list = Fsl.card(i18n("fsl.home.world.pick"));
                        list.setMinWidth(360);
                        for (var world : worlds) {
                            Button pick = Fsl.button(world.getWorldName(), SVG.PUBLIC, Fsl.ButtonKind.SECONDARY);
                            pick.setMaxWidth(Double.MAX_VALUE);
                            pick.setOnAction(e -> {
                                pick.fireEvent(new org.jackhuang.hmcl.ui.construct.DialogCloseEvent());
                                org.jackhuang.hmcl.ui.instances.WorldManageUIUtils.export(world);
                            });
                            list.getChildren().add(pick);
                        }
                        Button cancel = Fsl.button(i18n("button.cancel"), Fsl.ButtonKind.SECONDARY);
                        cancel.setOnAction(e -> cancel.fireEvent(new org.jackhuang.hmcl.ui.construct.DialogCloseEvent()));
                        list.getChildren().add(cancel);
                        Controllers.dialog(list);
                    }
                }).start();
    }

    /// Standard height of the home page action buttons.
    private static final double ACTION_HEIGHT = 34;

    /// Gives a home page action the standard size: it fills its grid cell width, keeps a fixed
    /// height and centres its label, so all four actions look identical in every language.
    private static Button standardAction(Button button) {
        button.setMinWidth(0);
        button.setMinHeight(ACTION_HEIGHT);
        button.setPrefHeight(ACTION_HEIGHT);
        button.setMaxHeight(ACTION_HEIGHT);
        button.setMaxWidth(Double.MAX_VALUE);
        button.setAlignment(Pos.CENTER);
        button.setTextAlignment(TextAlignment.CENTER);
        button.setTextOverrun(OverrunStyle.ELLIPSIS);
        return button;
    }

    /// Card with the newest Minecraft release and snapshot from the version manifest. Each row has an
    /// install button, or shows "installed" when an instance with that name already exists.
    private static VBox createVersionNews() {
        VBox card = Fsl.card();

        // FSL: the title row also carries the way into the version history, which used to be a folder
        // listing opened in a browser. It is an HBox like the news rows below, so rebuild() skips it
        // by style class instead of by node type.
        Label newsTitle = Fsl.title(i18n("fsl.home.news.title"));
        Button versionsEntry = Fsl.button(i18n("fsl.versions.entry"), SVG.LIST, Fsl.ButtonKind.GHOST);
        versionsEntry.setOnAction(e -> FslVersionsPage.open());
        Region titleSpacer = new Region();
        HBox.setHgrow(titleSpacer, Priority.ALWAYS);
        HBox titleRow = new HBox(8, newsTitle, titleSpacer, versionsEntry);
        titleRow.getStyleClass().add("fsl-news-title-row");
        titleRow.setAlignment(Pos.CENTER_LEFT);
        card.getChildren().add(titleRow);

        Label status = Fsl.muted(i18n("fsl.home.news.loading"));
        card.getChildren().add(status);

        org.jackhuang.hmcl.download.game.GameRemoteVersion.fetchAsync(
                        org.jackhuang.hmcl.setting.DownloadProviders.getDownloadProvider())
                .whenComplete(org.jackhuang.hmcl.task.Schedulers.javafx(), (list, error) -> {
                    if (error != null || list == null) {
                        status.setText(i18n("fsl.home.news.failed"));
                        return;
                    }
                    org.jackhuang.hmcl.download.game.GameRemoteVersion release = null, snapshot = null;
                    for (var version : list) { // newest first
                        var type = version.getType();
                        if (release == null && type == org.jackhuang.hmcl.game.ReleaseType.RELEASE) release = version;
                        if (snapshot == null && type == org.jackhuang.hmcl.game.ReleaseType.SNAPSHOT) snapshot = version;
                        if (release != null && snapshot != null) break;
                    }
                    card.getChildren().remove(status);

                    // FSL: the rows used to be built once, so removing the installed instance kept the
                    // "installed" chip until the launcher restarted. They are now rebuilt whenever the
                    // selected repository publishes a new snapshot (instance added or removed) or the
                    // selected game directory switches.
                    final org.jackhuang.hmcl.download.game.GameRemoteVersion releaseVersion = release;
                    final org.jackhuang.hmcl.download.game.GameRemoteVersion snapshotVersion = snapshot;
                    Runnable rebuild = () -> {
                        card.getChildren().removeIf(node -> node instanceof javafx.scene.layout.HBox
                                && !node.getStyleClass().contains("fsl-news-title-row"));
                        if (releaseVersion != null)
                            card.getChildren().add(newsRow(i18n("fsl.home.news.release"), releaseVersion));
                        // A snapshot older than the release is not news
                        if (snapshotVersion != null && (releaseVersion == null
                                || snapshotVersion.getReleaseDate().isAfter(releaseVersion.getReleaseDate())))
                            card.getChildren().add(newsRow(i18n("fsl.home.news.snapshot"), snapshotVersion));

                        // FSL: diagnostics for the "installed chip survives instance removal" report.
                        org.jackhuang.hmcl.game.HMCLGameRepository currentRepository =
                                org.jackhuang.hmcl.setting.GameDirectoryManager.getSelectedRepository();
                        org.jackhuang.hmcl.util.logging.Logger.LOG.info("[FSL] version news rebuilt: repository="
                                + System.identityHashCode(currentRepository)
                                + ", loaded=" + (currentRepository != null && currentRepository.isLoaded())
                                + ", release=" + (releaseVersion == null ? "-" : releaseVersion.getSelfVersion())
                                + ", installed=" + (currentRepository != null && releaseVersion != null
                                        && currentRepository.isLoaded()
                                        && currentRepository.hasInstance(new org.jackhuang.hmcl.game.GameInstanceID(releaseVersion.getSelfVersion())))
                                + ", inScene=" + (card.getScene() != null));
                    };

                    final ChangeListener<org.jackhuang.hmcl.game.HMCLGameRepositorySnapshot> snapshotListener =
                            (observable, oldSnapshot, newSnapshot) -> rebuild.run();
                    final ChangeListener<@Nullable HMCLGameInstance> instanceListener =
                            (observable, oldInstance, newInstance) -> rebuild.run();
                    final ChangeListener<org.jackhuang.hmcl.game.HMCLGameRepository> repositoryListener =
                            (observable, oldRepository, newRepository) -> {
                                if (oldRepository != null) {
                                    oldRepository.snapshotProperty().removeListener(snapshotListener);
                                    oldRepository.selectedInstanceProperty().removeListener(instanceListener);
                                }
                                if (newRepository != null) {
                                    newRepository.snapshotProperty().addListener(snapshotListener);
                                    newRepository.selectedInstanceProperty().addListener(instanceListener);
                                }
                                rebuild.run();
                            };

                    org.jackhuang.hmcl.game.HMCLGameRepository repository =
                            org.jackhuang.hmcl.setting.GameDirectoryManager.getSelectedRepository();
                    if (repository != null) {
                        repository.snapshotProperty().addListener(snapshotListener);
                        repository.selectedInstanceProperty().addListener(instanceListener);
                    }
                    org.jackhuang.hmcl.setting.GameDirectoryManager.selectedRepositoryProperty()
                            .addListener(repositoryListener);
                    rebuild.run();

                    // FSL: the framework keeps the home page alive, so a dropped repository event used to
                    // leave a stale "installed" chip until the launcher restarted. Rebuild whenever the card
                    // becomes visible again to recover from such a missed event.
                    card.visibleProperty().addListener((observable, wasVisible, isVisible) -> {
                        if (Boolean.TRUE.equals(isVisible))
                            rebuild.run();
                    });
                }).start();
        return card;
    }

    private static HBox newsRow(String kind, org.jackhuang.hmcl.download.game.GameRemoteVersion version) {
        Label kindLabel = Fsl.muted(kind);
        kindLabel.setMinWidth(84);
        Label name = Fsl.title(version.getSelfVersion());
        Label date = Fsl.muted(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd")
                .withZone(java.time.ZoneId.systemDefault()).format(version.getReleaseDate()));
        Region gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);
        HBox row = new HBox(12, kindLabel, name, date, gap);
        row.setAlignment(Pos.CENTER_LEFT);

        var repository = org.jackhuang.hmcl.setting.GameDirectoryManager.getSelectedRepository();
        boolean installed = repository.isLoaded()
                && repository.hasInstance(new org.jackhuang.hmcl.game.GameInstanceID(version.getSelfVersion()));
        if (installed) {
            row.getChildren().add(Fsl.chip(i18n("fsl.home.news.installed")));
        } else {
            Button install = Fsl.button(i18n("fsl.home.news.install"), SVG.DOWNLOAD, Fsl.ButtonKind.SECONDARY);
            install.setOnAction(e -> {
                Controllers.navigate(Controllers.getDownloadPage());
                Controllers.getDownloadPage().installGame(version);
            });
            row.getChildren().add(install);
        }
        return row;
    }

    /// Adds the breathing glow and hover zoom to the launch button group.
    ///
    /// Does nothing when launcher animations are disabled. The glow only animates while the
    /// node is in a scene, so it stops when the home page is not displayed.
    ///
    /// @param launchPane the container holding the launch and instance-menu buttons
    public static void installLaunchEffects(Region launchPane) {
        if (!AnimationUtils.isAnimationEnabled()) {
            return;
        }

        // FSL: a blurred shadow on the card container is applied to every child, text
        // included: the whole pane is rendered offscreen, blurred with a fractional
        // radius and composited back, so the card's labels came out as one soft smudge.
        // The glow is gone; the card's own border and gradient carry the styling.
        launchPane.setEffect(null);

        // The old breathing glow animated the blur radius of the card's shadow, which kept the
        // whole card (text included) inside a blurred offscreen layer for good. Removed.

        // Zoom only while the pointer is on one of the buttons. Listening on the whole row made it
        // grow as soon as the pointer came near (the row and its glow are larger than the buttons).
        ScaleTransition zoom = new ScaleTransition(Duration.millis(120), launchPane);
        zoom.setInterpolator(Interpolator.EASE_OUT);
        launchPane.setPickOnBounds(false);
        javafx.beans.InvalidationListener update = o -> {
            boolean over = launchPane.getChildrenUnmodifiable().stream().anyMatch(Node::isHover);
            double target = over ? 1.04 : 1;
            if (zoom.getToX() == target && launchPane.getScaleX() == target) {
                return;
            }
            zoom.stop();
            zoom.setToX(target);
            zoom.setToY(target);
            zoom.playFromStart();
        };
        for (Node child : launchPane.getChildrenUnmodifiable()) {
            child.hoverProperty().addListener(update);
        }
    }

    /// Slides and fades `node` in from the left the first time it is shown.
    ///
    /// @param node the node to animate
    private static void playEntranceOnce(Node node) {
        if (!AnimationUtils.isAnimationEnabled()) {
            return;
        }
        node.setOpacity(0);
        node.sceneProperty().addListener(new javafx.beans.value.ChangeListener<>() {
            @Override
            public void changed(ObservableValue<? extends javafx.scene.Scene> obs,
                                javafx.scene.@Nullable Scene oldScene, javafx.scene.@Nullable Scene newScene) {
                if (newScene == null) {
                    return;
                }
                obs.removeListener(this);

                FadeTransition fade = new FadeTransition(Duration.millis(300), node);
                fade.setFromValue(0);
                fade.setToValue(1);

                TranslateTransition slide = new TranslateTransition(Duration.millis(300), node);
                slide.setFromX(-36);
                slide.setToX(0);
                slide.setInterpolator(Interpolator.EASE_OUT);

                ParallelTransition entrance = new ParallelTransition(fade, slide);
                entrance.setDelay(Duration.millis(40));
                entrance.play();
            }
        });
    }
}
