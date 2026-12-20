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
package org.jackhuang.hmcl.ui.account;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXRadioButton;
import javafx.beans.binding.Bindings;
import javafx.beans.value.ChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.canvas.Canvas;
import javafx.scene.control.Label;
import javafx.scene.control.SkinBase;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.auth.Account;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorAccount;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorServer;
import org.jackhuang.hmcl.auth.microsoft.MicrosoftAccount;
import org.jackhuang.hmcl.game.TexturesLoader;
import org.jackhuang.hmcl.setting.Accounts;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.construct.SpinnerPane;
import org.jackhuang.hmcl.util.javafx.BindingMapping;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

public final class AccountListItemSkin extends SkinBase<AccountListItem> {

    private ChangeListener<Boolean> portableListener;

    public AccountListItemSkin(AccountListItem skinnable) {
        super(skinnable);

        BorderPane root = new BorderPane();
        root.setCursor(Cursor.HAND);
        // FSL: rounded card; the selected account gets a purple outline instead of a radio dot
        skinnable.getStyleClass().add("fsl-account-row");
        root.getStyleClass().add("fsl-account-item");
        FXUtils.onClicked(root, skinnable::fire);

        JFXRadioButton chkSelected = new JFXRadioButton();
        chkSelected.setMouseTransparent(true);
        // FSL: the selected account is marked by a plain radio dot in front of the row,
        // exactly like the upstream launcher, instead of a "in use" chip next to the name.
        // Upstream pins the dot to the left edge of the card, outside the HBox, so the
        // spacing below it stays identical to the upstream launcher.
        chkSelected.getStyleClass().add("fsl-account-radio");
        chkSelected.selectedProperty().bind(skinnable.selectedProperty());
        BorderPane.setAlignment(chkSelected, Pos.CENTER);
        root.setLeft(chkSelected);

        HBox center = new HBox();
        center.setSpacing(8);
        center.setAlignment(Pos.CENTER_LEFT);

        Canvas canvas = new Canvas(36, 36);
        TexturesLoader.bindAvatar(canvas, skinnable.getAccount());

        Label title = new Label();
        title.getStyleClass().add("title");
        title.textProperty().bind(skinnable.titleProperty());
        Label subtitle = new Label();
        subtitle.getStyleClass().add("subtitle");
        Account acc0 = skinnable.getAccount();
        subtitle.setText(acc0 instanceof AuthlibInjectorAccount
                ? ((AuthlibInjectorAccount) acc0).getServer().getName()
                : Accounts.getLocalizedLoginTypeName(Accounts.getAccountFactory(acc0)));
        VBox item = new VBox(title, subtitle);
        item.getStyleClass().add("two-line-list-item");
        BorderPane.setAlignment(item, Pos.CENTER);

        StackPane avatar = new StackPane(canvas);
        avatar.getStyleClass().add("fsl-account-avatar");

        center.getChildren().setAll(avatar, item);
        root.setCenter(center);
        BorderPane.setMargin(center, new Insets(0, 0, 0, 8));

        HBox right = new HBox(6);
        right.setAlignment(Pos.CENTER_RIGHT);
        right.getStyleClass().add("fsl-account-actions");

        JFXButton btnMove = new JFXButton();
        SpinnerPane spinnerMove = new SpinnerPane();
        spinnerMove.getStyleClass().add("small-spinner-pane");
        btnMove.setOnAction(e -> {
            Account account = skinnable.getAccount();
            if (!Accounts.canMoveAccount(account)) {
                Controllers.confirmBackupAndOverwrite(i18n("account.storage.read_only"), () -> {
                    Accounts.forceOverwriteAccountFiles();
                    moveAccount(skinnable);
                });
                return;
            }

            moveAccount(skinnable);
        });
        btnMove.getStyleClass().add("toggle-icon4");
        // FSL: keep the move button in sync with the account instead of relying on the row being rebuilt,
        // so switching between global and local account files no longer recreates the row (which reloaded
        // the avatar and dropped the selection).
        Tooltip moveTooltip = new Tooltip();
        FXUtils.installFastTooltip(btnMove, moveTooltip);
        updateMoveButton(btnMove, moveTooltip, skinnable.getAccount());
        portableListener = (o, oldValue, newValue) -> updateMoveButton(btnMove, moveTooltip, skinnable.getAccount());
        skinnable.getAccount().portableProperty().addListener(portableListener);
        spinnerMove.setContent(btnMove);
        right.getChildren().add(spinnerMove);

        JFXButton btnRefresh = FXUtils.newToggleButton4(SVG.REFRESH);
        SpinnerPane spinnerRefresh = new SpinnerPane();
        spinnerRefresh.getStyleClass().setAll("small-spinner-pane");
        spinnerRefresh.setPrefSize(30.0, 30.0);
        if (skinnable.getAccount() instanceof MicrosoftAccount && Accounts.OAUTH_CALLBACK.getClientId().isEmpty()) {
            btnRefresh.setDisable(true);
            FXUtils.installFastTooltip(spinnerRefresh, i18n("account.methods.microsoft.snapshot.tooltip"));
        }
        btnRefresh.setOnAction(e -> {
            spinnerRefresh.showSpinner();
            skinnable.refreshAsync()
                    .whenComplete(Schedulers.javafx(), ex -> {
                        spinnerRefresh.hideSpinner();

                        if (ex != null) {
                            Controllers.showToast(Accounts.localizeErrorMessage(ex));
                        }
                    })
                    .start();
        });
        FXUtils.installFastTooltip(btnRefresh, i18n("button.refresh"));
        spinnerRefresh.setContent(btnRefresh);
        right.getChildren().add(spinnerRefresh);

        JFXButton btnUpload = FXUtils.newToggleButton4(SVG.CHECKROOM);
        SpinnerPane spinnerUpload = new SpinnerPane();
        btnUpload.setOnAction(e -> {
            Task<?> uploadTask = skinnable.uploadSkin();
            if (uploadTask != null) {
                spinnerUpload.showSpinner();
                uploadTask
                        .whenComplete(Schedulers.javafx(), ex -> spinnerUpload.hideSpinner())
                        .start();
            }
        });
        FXUtils.installFastTooltip(btnUpload, i18n("account.skin.upload"));
        btnUpload.disableProperty().bind(Bindings.not(skinnable.canUploadSkin()));
        spinnerUpload.setContent(btnUpload);
        spinnerUpload.getStyleClass().add("small-spinner-pane");
        right.getChildren().add(spinnerUpload);

        JFXButton btnCopyUUID = FXUtils.newToggleButton4(SVG.CONTENT_COPY);
        btnCopyUUID.setOnAction(e -> FXUtils.copyText(skinnable.getAccount().getProfileID().toString()));
        FXUtils.installFastTooltip(btnCopyUUID, i18n("account.copy_uuid"));
        right.getChildren().add(btnCopyUUID);

        JFXButton btnRemove = FXUtils.newToggleButton4(SVG.DELETE_FOREVER);
        btnRemove.getStyleClass().add("fsl-icon-danger");
        btnRemove.setOnAction(e -> Controllers.confirm(i18n("button.remove.confirm"), i18n("button.remove"), skinnable::remove, null));
        BorderPane.setAlignment(btnRemove, Pos.CENTER);
        FXUtils.installFastTooltip(btnRemove, i18n("button.delete"));
        right.getChildren().add(btnRemove);
        root.setRight(right);


        getChildren().setAll(root);
    }

    /// Moves the account between local and user account files.
    private static void moveAccount(AccountListItem skinnable) {
        Accounts.moveAccount(skinnable.getAccount());
    }

    /// Reflects the portability flag on the move button (icon and tooltip).
    private static void updateMoveButton(JFXButton button, Tooltip tooltip, Account account) {
        boolean portable = account.isPortable();
        button.setGraphic(portable ? SVG.PUBLIC.createIcon() : SVG.OUTPUT.createIcon());
        tooltip.setText(i18n(portable ? "account.move_to_global" : "account.move_to_portable"));
    }

    @Override
    public void dispose() {
        if (portableListener != null) {
            getSkinnable().getAccount().portableProperty().removeListener(portableListener);
            portableListener = null;
        }
        super.dispose();
    }
}
