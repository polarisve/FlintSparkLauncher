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
package org.jackhuang.hmcl.ui.main;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXPopup;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.RotateTransition;
import javafx.animation.Timeline;
import javafx.beans.property.*;
import javafx.beans.value.ObservableValue;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.Scene;
import javafx.scene.image.ImageView;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.text.TextFlow;
import javafx.util.Duration;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.setting.DownloadProviders;
import org.jackhuang.hmcl.setting.GameDirectoryManager;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.theme.Themes;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jackhuang.hmcl.ui.animation.ContainerAnimations;
import org.jackhuang.hmcl.ui.animation.TransitionPane;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane;
import org.jackhuang.hmcl.ui.construct.TwoLineListItem;
import org.jackhuang.hmcl.ui.decorator.DecoratorPage;
import org.jackhuang.hmcl.ui.fsl.EmberBackground;
import org.jackhuang.hmcl.ui.fsl.FslHome;
import javafx.scene.layout.Region;
import org.jackhuang.hmcl.ui.instances.GameListPopupMenu;
import org.jackhuang.hmcl.ui.instances.Instances;
import org.jackhuang.hmcl.upgrade.RemoteVersion;
import org.jackhuang.hmcl.upgrade.UpdateChecker;
import org.jackhuang.hmcl.upgrade.UpdateHandler;
import org.jackhuang.hmcl.util.*;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.javafx.BindingMapping;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.Platform;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.UnmodifiableView;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

import static org.jackhuang.hmcl.download.ComponentRemoteVersion.Type.RELEASE;
import static org.jackhuang.hmcl.setting.SettingsManager.state;
import static org.jackhuang.hmcl.ui.FXUtils.SINE;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Displays the launcher home controls for the currently selected game repository.
public final class MainPage extends StackPane implements DecoratorPage {
    private static final String ANNOUNCEMENT = "announcement";

    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>();

    private final ObjectProperty<@Nullable HMCLGameInstance> currentGame = new SimpleObjectProperty<>(this, "currentGame");
    private final BooleanProperty showUpdate = new SimpleBooleanProperty(this, "showUpdate");
    private final BooleanProperty showUpdateDialog = new SimpleBooleanProperty(this, "showUpdateDialog");
    private final ObjectProperty<RemoteVersion> latestVersion = new SimpleObjectProperty<>(this, "latestVersion");
    /// Mutable storage for visible instances from the selected repository's current snapshot.
    private final ObservableList<HMCLGameInstance> mutableInstances = FXCollections.observableArrayList();

    /// Read-only observable view of [#mutableInstances].
    private final @UnmodifiableView ObservableList<HMCLGameInstance> instances =
            FXCollections.unmodifiableObservableList(mutableInstances);

    /// Current snapshot of the repository selected by [GameDirectoryManager].
    private final ObservableValue<HMCLGameRepositorySnapshot> selectedRepositorySnapshot =
            BindingMapping.of(GameDirectoryManager.selectedRepositoryProperty())
                    .flatMap(HMCLGameRepository::snapshotProperty);

    private TransitionPane announcementPane;
    private final StackPane updatePane;
    private final JFXButton menuButton;

    private RemoteVersion lastShownVersion;

    {
        HBox titleNode = new HBox(8);
        titleNode.setPadding(new Insets(0, 0, 0, 2));
        titleNode.setAlignment(Pos.CENTER_LEFT);

        // FSL: render the title icon at the screen's exact pixel size from the 256px source, so that
        // fractional scaling (e.g. 150%) doesn't resample the 48px @2x file and blur it.
        ImageView titleIcon = new ImageView();
        titleIcon.setFitWidth(24);
        titleIcon.setFitHeight(24);
        titleIcon.setSmooth(false);
        double[] iconScale = {0};
        Runnable updateIcon = () -> {
            Scene scene = titleIcon.getScene();
            double scale = scene != null && scene.getWindow() != null
                    ? scene.getWindow().getRenderScaleX()
                    : javafx.stage.Screen.getPrimary().getOutputScaleX();
            scale = Math.max(1, scale);
            if (scale != iconScale[0]) {
                iconScale[0] = scale;
                titleIcon.setImage(renderTitleIcon((int) Math.round(24 * scale)));
            }
            // Snap to whole physical pixels; at 150% a logical x of 13 lands on pixel 19.5 and blurs.
            if (scene != null) {
                javafx.geometry.Point2D p = titleIcon.localToScene(-titleIcon.getTranslateX(), -titleIcon.getTranslateY());
                titleIcon.setTranslateX((Math.round(p.getX() * scale) - p.getX() * scale) / scale);
                titleIcon.setTranslateY((Math.round(p.getY() * scale) - p.getY() * scale) / scale);
            }
        };
        titleIcon.sceneProperty().addListener((o, a, b) -> updateIcon.run());
        titleIcon.localToSceneTransformProperty().addListener((o, a, b) -> updateIcon.run());
        updateIcon.run();
        Label titleLabel = new Label(Metadata.NAME);
        if (I18n.isUpsideDown()) {
            titleIcon.setRotate(180);
            titleLabel.setRotate(180);
        }
        titleLabel.getStyleClass().add("jfx-decorator-title");
        titleLabel.textFillProperty().bind(Themes.titleFillProperty());
        titleNode.getChildren().setAll(titleIcon, titleLabel);

        state.setValue(new State(null, titleNode, false, false, true));

        setPadding(new Insets(20));

        // FSL: animated ember backdrop behind the whole home page. The negative margin cancels both this
        // page's 20px padding and .fsl-page-content's 4/6px padding, same as the side column below.
        EmberBackground emberBackground = new EmberBackground();
        StackPane.setMargin(emberBackground, new Insets(-24, -26, -24, -26));
        getChildren().add(emberBackground);

        // FSL: the upstream preview-channel notice points users to HMCL's own channels, so it stays off
        // until FSL has its own release channels.
        if (false && (Metadata.isNightly() || (Metadata.isDev() && !Objects.equals(Metadata.VERSION, state().getShownTips().get(ANNOUNCEMENT))))) {
            String title;
            String content;
            if (Metadata.isNightly()) {
                title = i18n("update.channel.nightly.title");
                content = i18n("update.channel.nightly.hint");
            } else {
                title = i18n("update.channel.dev.title");
                content = i18n("update.channel.dev.hint");
            }

            VBox announcementCard = new VBox();

            BorderPane titleBar = new BorderPane();
            titleBar.getStyleClass().add("title");
            titleBar.setLeft(new Label(title));

            JFXButton btnHide = new JFXButton();
            btnHide.setOnAction(e -> {
                announcementPane.setContent(new StackPane(), ContainerAnimations.FADE);
                if (Metadata.isDev()) {
                    state().getShownTips().put(ANNOUNCEMENT, Metadata.VERSION);
                }
            });
            btnHide.getStyleClass().add("announcement-close-button");
            btnHide.setGraphic(SVG.CLOSE.createIcon(20));
            titleBar.setRight(btnHide);

            TextFlow body = FXUtils.segmentToTextFlow(content, Controllers::onHyperlinkAction);
            body.setLineSpacing(4);

            announcementCard.getChildren().setAll(titleBar, body);
            announcementCard.setSpacing(16);
            announcementCard.getStyleClass().addAll("card", "announcement");

            VBox announcementBox = new VBox(16);
            announcementBox.setPadding(new Insets(15));
            announcementBox.getChildren().add(announcementCard);

            announcementPane = new TransitionPane();
            announcementPane.setContent(announcementBox, ContainerAnimations.NONE);

            StackPane.setMargin(announcementPane, new Insets(-15));
            getChildren().add(announcementPane);
        }

        updatePane = new StackPane();
        updatePane.setVisible(false);
        updatePane.getStyleClass().add("bubble");
        FXUtils.setLimitWidth(updatePane, 230);
        FXUtils.setLimitHeight(updatePane, 55);
        StackPane.setAlignment(updatePane, Pos.TOP_RIGHT);
        FXUtils.onClicked(updatePane, this::onUpgrade);
        updatePane.setCursor(Cursor.HAND);
        FXUtils.onChange(showUpdateProperty(), this::doAnimation);
        FXUtils.onChange(showUpdateDialogProperty(), this::showUpdateDialog);

        {
            HBox hBox = new HBox();
            hBox.setSpacing(12);
            hBox.setAlignment(Pos.CENTER_LEFT);
            StackPane.setAlignment(hBox, Pos.CENTER_LEFT);
            StackPane.setMargin(hBox, new Insets(9, 12, 9, 16));
            {
                TwoLineListItem prompt = new TwoLineListItem();
                prompt.setSubtitle(i18n("update.bubble.subtitle"));
                prompt.setPickOnBounds(false);
                prompt.titleProperty().bind(BindingMapping.of(latestVersionProperty()).map(latestVersion ->
                        latestVersion == null ? "" : i18n("update.bubble.title", latestVersion.version())));

                hBox.getChildren().setAll(SVG.UPDATE.createIcon(20), prompt);
            }

            JFXButton closeUpdateButton = new JFXButton();
            closeUpdateButton.setGraphic(SVG.CLOSE.createIcon(10));
            StackPane.setAlignment(closeUpdateButton, Pos.TOP_RIGHT);
            closeUpdateButton.getStyleClass().add("toggle-icon-tiny");
            StackPane.setMargin(closeUpdateButton, new Insets(5));
            closeUpdateButton.setOnAction(e -> closeUpdateBubble());

            updatePane.getChildren().setAll(hBox, closeUpdateButton);
        }

        HBox launchPane = new HBox();
        launchPane.getStyleClass().add("launch-pane");
        FXUtils.onChangeAndOperate(selectedRepositorySnapshot, ignored -> mutableInstances.setAll(GameDirectoryManager.getSelectedRepository().getDisplayInstances().toList()));
        FXUtils.onScroll(launchPane, instances, list -> {
            @Nullable HMCLGameInstance currentGame = getCurrentGame();
            @Nullable GameInstanceID currentId = currentGame != null ? currentGame.getId() : null;
            return Lang.indexWhere(list, instance -> instance.getId().equals(currentId));
        }, instance -> instance.getRepository().setSelectedInstance(instance));

        StackPane.setAlignment(launchPane, Pos.BOTTOM_RIGHT);
        {
            JFXButton launchButton = new JFXButton();
            launchButton.getStyleClass().add("launch-button");
            launchButton.setDefaultButton(true);
            {
                VBox graphic = new VBox();
                graphic.setAlignment(Pos.CENTER);
                Label launchLabel = new Label();
                launchLabel.setStyle("-fx-font-size: 16px;");
                Label currentLabel = new Label();
                currentLabel.setStyle("-fx-font-size: 12px;");

                FXUtils.onChangeAndOperate(currentGameProperty(), new Consumer<>() {
                    private Tooltip tooltip;

                    @Override
                    public void accept(@Nullable HMCLGameInstance currentGame) {
                        if (currentGame == null) {
                            launchLabel.setText(i18n("instance.launch.empty"));
                            currentLabel.setText(null);
                            graphic.getChildren().setAll(launchLabel);
                            FXUtils.setOnActionWithCooldown(launchButton, MainPage.this::launchNoGame);
                            if (tooltip == null)
                                tooltip = new Tooltip(i18n("instance.launch.empty.tooltip"));
                            FXUtils.installFastTooltip(launchButton, tooltip);
                        } else {
                            launchLabel.setText(i18n("instance.launch"));
                            currentLabel.setText(currentGame.getDisplayName());
                            graphic.getChildren().setAll(launchLabel, currentLabel);
                            FXUtils.setOnActionWithCooldown(launchButton, MainPage.this::launch);
                            if (tooltip != null)
                                Tooltip.uninstall(launchButton, tooltip);
                        }
                    }
                });

                launchButton.setGraphic(graphic);
            }

            menuButton = new JFXButton();
            menuButton.getStyleClass().add("menu-button");
            menuButton.setOnAction(e -> {
                if (GameListPopupMenu.hideShowing(launchPane)) {
                    return;
                }

                // FSL: open above the launch button, starting at its left edge so the list stays inside
                // the window (aligning to the small triangle pushed it past the left edge when maximized)
                JFXPopup popup = GameListPopupMenu.showAndGetPopup(
                        launchPane,
                        JFXPopup.PopupVPosition.BOTTOM,
                        JFXPopup.PopupHPosition.LEFT,
                        0,
                        -launchPane.getHeight() - 8,
                        instances
                );
                popup.getStyleClass().add("fsl-version-popup");

                Node graphic = menuButton.getGraphic();
                if (graphic != null) {
                    if (AnimationUtils.isAnimationEnabled()) {
                        Duration duration = Duration.millis(200);
                        RotateTransition rotateOpen = new RotateTransition(duration, graphic);
                        rotateOpen.setToAngle(-180);
                        FXUtils.playAnimation(graphic, "arrow-rotation", rotateOpen);

                        popup.setOnHidden(windowEvent -> {
                            RotateTransition rotateClose = new RotateTransition(duration, graphic);
                            rotateClose.setToAngle(0);
                            FXUtils.playAnimation(graphic, "arrow-rotation", rotateClose);
                        });
                    } else {
                        graphic.setRotate(-180);
                        popup.setOnHidden(windowEvent -> graphic.setRotate(0));
                    }
                }
            });
            FXUtils.installFastTooltip(menuButton, i18n("instance.switch"));
            menuButton.setGraphic(SVG.ARROW_DROP_UP.createIcon(30));

            EventHandler<MouseEvent> secondaryClickHandle = event -> {
                if (event.getButton() == MouseButton.SECONDARY && event.getClickCount() == 1) {
                    menuButton.fire();
                    event.consume();
                }
            };
            launchButton.addEventHandler(MouseEvent.MOUSE_CLICKED, secondaryClickHandle);
            menuButton.addEventHandler(MouseEvent.MOUSE_CLICKED, secondaryClickHandle);

            launchPane.getChildren().setAll(launchButton, menuButton);
        }

        // FSL: launcher-style home. Left: account, current version and the launch button.
        // Right: the current instance, shortcuts and a tip.
        VBox hero = FslHome.createHero(currentGameProperty());
        FslHome.installLaunchEffects(launchPane);

        // FSL: like PCL, launching shows the launch card in the middle, account stays at top, button disappears
        Node accountCard = FslHome.createAccountCard();
        // The instance card on the right is exactly as tall as the account card, so both edges line up
        ((Region) hero.getChildren().get(0)).minHeightProperty().bind(((Region) accountCard).heightProperty());
        Region sideColumn = (Region) org.jackhuang.hmcl.ui.fsl.FslLaunchCard.wrap(accountCard, launchPane);
        // The inner column already carries fsl-home-side; adding it here too drew a second,
        // inset background and left a step at the top-left corner.
        FXUtils.setLimitWidth(sideColumn, 246);
        StackPane.setAlignment(sideColumn, Pos.CENTER_LEFT);
        // Cancel this page's padding (20) plus the root content padding (.fsl-page-content: 4 6)
        // so the panel touches the window edges and lines up with the title bar
        StackPane.setMargin(sideColumn, new Insets(-24, 0, -24, -26));
        // -14 lines the instance card up with the top of the account card on the left
        StackPane.setMargin(hero, new Insets(-14, 0, 0, 236));
        getChildren().addAll(sideColumn, hero, updatePane);

    }

    private void showUpdateDialog(boolean show) {
        if (show && !org.jackhuang.hmcl.upgrade.UpdateHandler.isUpdating()
                && getLatestVersion() != null && !Objects.equals(getLatestVersion(), lastShownVersion)
                && !Objects.equals(state().getPromptedVersion(), getLatestVersion().version())
        ) {
            lastShownVersion = getLatestVersion();
            Controllers.dialogLater(new MessageDialogPane.Builder("", i18n("update.bubble.title", getLatestVersion().version()), MessageDialogPane.MessageType.INFO)
                    .addAction(i18n("button.view"), () -> {
                        state().setPromptedVersion(getLatestVersion().version());
                        onUpgrade();
                    })
                    .addCancel(null)
                    .build());
        }
    }

    private void doAnimation(boolean show) {
        if (AnimationUtils.isAnimationEnabled()) {
            Duration duration = Duration.millis(320);
            Timeline nowAnimation = new Timeline();
            nowAnimation.getKeyFrames().addAll(
                    new KeyFrame(Duration.ZERO,
                            new KeyValue(updatePane.translateXProperty(), show ? 260 : 0, SINE)),
                    new KeyFrame(duration,
                            new KeyValue(updatePane.translateXProperty(), show ? 0 : 260, SINE)));
            if (show) nowAnimation.getKeyFrames().add(
                    new KeyFrame(Duration.ZERO, e -> updatePane.setVisible(true)));
            else nowAnimation.getKeyFrames().add(
                    new KeyFrame(duration, e -> updatePane.setVisible(false)));
            nowAnimation.play();
        } else {
            updatePane.setVisible(show);
        }
    }

    private void launch() {
        HMCLGameRepository repository = GameDirectoryManager.getSelectedRepository();
        Instances.launch(repository.getSelectedInstance());
    }

    private void launchNoGame() {
        DownloadProvider downloadProvider = DownloadProviders.getDownloadProvider();

        Holder<GameInstanceID> instanceHolder = new Holder<>();
        Task<?> task = downloadProvider.getVersionsAsync(GameComponentType.GAME, null, false)
                .thenApplyAsync(versions -> versions.stream()
                        .filter(it -> it.getVersionType() == RELEASE)
                        .filter(it -> NativePatcher.checkSupportedStatus(it.getGameVersion(), Platform.SYSTEM_PLATFORM, OperatingSystem.SYSTEM_VERSION) != NativePatcher.SupportStatus.UNSUPPORTED)
                        .sorted()
                        .findFirst()
                        .orElseThrow(() -> new IOException("No versions found")))
                .thenComposeAsync(version -> {
                    HMCLGameRepository repository = GameDirectoryManager.getSelectedRepository();
                    HMCLDependencyManager dependency = repository.getDependency();

                    String gameVersion = version.getGameVersion().toString();
                    GameInstanceID instanceId = new GameInstanceID(gameVersion);

                    instanceHolder.value = instanceId;

                    try (HMCLGameBuilder builder = dependency.newGameBuilder(instanceId)) {
                        return builder
                                .component(GameComponentType.GAME, gameVersion)
                                .buildAsync();
                    }
                })
                .whenComplete(Schedulers.javafx(), (result, exception) -> {
                    if (exception == null) {
                        HMCLGameRepository repository = GameDirectoryManager.getSelectedRepository();
                        repository.setSelectedInstance(repository.getInstance(instanceHolder.value));
                        launch();
                    } else if (!(exception instanceof CancellationException)) {
                        LOG.warning("Failed to install game", exception);
                        Controllers.dialog(StringUtils.getStackTrace(exception),
                                i18n("install.failed"),
                                MessageDialogPane.MessageType.WARNING);
                    }
                });
        Controllers.taskDialog(task, i18n("instance.launch.empty.installing"), TaskCancellationAction.NORMAL);
    }

    private void onUpgrade() {
        RemoteVersion target = UpdateChecker.getLatestVersion();
        if (target == null) {
            return;
        }
        UpdateHandler.updateFrom(target);
    }

    private void closeUpdateBubble() {
        showUpdate.unbind();
        showUpdate.set(false);
    }

    @Override
    public ReadOnlyObjectWrapper<State> stateProperty() {
        return state;
    }

    /// Returns the instance shown by the launch controls.
    ///
    /// @return the current instance, or `null` when no instance is selected
    public @Nullable HMCLGameInstance getCurrentGame() {
        return currentGame.get();
    }

    /// Returns the property for the instance shown by the launch controls.
    ///
    /// @return the current-instance property
    public ObjectProperty<@Nullable HMCLGameInstance> currentGameProperty() {
        return currentGame;
    }

    /// Sets the instance shown by the launch controls.
    ///
    /// @param currentGame the instance to show, or `null` to show the empty state
    public void setCurrentGame(@Nullable HMCLGameInstance currentGame) {
        this.currentGame.set(currentGame);
    }

    /// Returns the observable instances displayed by launch-selection controls.
    ///
    /// The list is updated from the selected repository's published snapshot and contains no hidden
    /// instances. The returned view cannot be mutated.
    ///
    /// @return the observable launch-menu instances
    public @UnmodifiableView ObservableList<HMCLGameInstance> getInstances() {
        return instances;
    }

    public boolean isShowUpdate() {
        return showUpdate.get();
    }

    public BooleanProperty showUpdateProperty() {
        return showUpdate;
    }

    public void setShowUpdate(boolean showUpdate) {
        this.showUpdate.set(showUpdate);
    }

    public boolean isShowUpdateDialog() {
        return showUpdateDialog.get();
    }

    public BooleanProperty showUpdateDialogProperty() {
        return showUpdateDialog;
    }

    public void setShowUpdateDialog(boolean showUpdateDialog) {
        this.showUpdateDialog.set(showUpdateDialog);
    }

    public RemoteVersion getLatestVersion() {
        return latestVersion.get();
    }

    public ObjectProperty<RemoteVersion> latestVersionProperty() {
        return latestVersion;
    }

    public void setLatestVersion(RemoteVersion latestVersion) {
        this.latestVersion.set(latestVersion);
    }

    /// Downscales the 256px icon to exactly {@code px} pixels with area averaging (in linear alpha-premultiplied
    /// space), which keeps edges crisper than JavaFX's built-in resampling.
    private static javafx.scene.image.Image renderTitleIcon(int px) {
        try (var in = MainPage.class.getResourceAsStream("/assets/img/icon@8x.png")) {
            java.awt.image.BufferedImage src = javax.imageio.ImageIO.read(in);
            int sw = src.getWidth(), sh = src.getHeight();
            var out = new javafx.scene.image.WritableImage(px, px);
            var writer = out.getPixelWriter();
            for (int y = 0; y < px; y++) {
                for (int x = 0; x < px; x++) {
                    double x0 = x * (double) sw / px, x1 = (x + 1) * (double) sw / px;
                    double y0 = y * (double) sh / px, y1 = (y + 1) * (double) sh / px;
                    double a = 0, r = 0, g = 0, b = 0, total = 0;
                    for (int sy = (int) y0; sy < Math.min(sh, Math.ceil(y1)); sy++) {
                        double wy = Math.min(sy + 1, y1) - Math.max(sy, y0);
                        for (int sx = (int) x0; sx < Math.min(sw, Math.ceil(x1)); sx++) {
                            double w = wy * (Math.min(sx + 1, x1) - Math.max(sx, x0));
                            int argb = src.getRGB(sx, sy);
                            double pa = ((argb >>> 24) / 255.0) * w;
                            a += pa;
                            r += ((argb >> 16) & 0xFF) * pa;
                            g += ((argb >> 8) & 0xFF) * pa;
                            b += (argb & 0xFF) * pa;
                            total += w;
                        }
                    }
                    int argb = 0;
                    if (a > 0) {
                        argb = ((int) Math.round(a / total * 255) << 24)
                                | ((int) Math.round(r / a) << 16)
                                | ((int) Math.round(g / a) << 8)
                                | (int) Math.round(b / a);
                    }
                    writer.setArgb(x, y, argb);
                }
            }
            return out;
        } catch (Exception e) {
            return FXUtils.newBuiltinImage("/assets/img/icon-title.png");
        }
    }

}
