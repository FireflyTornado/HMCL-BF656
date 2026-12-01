// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.game;

import com.jfoenix.controls.JFXCheckBox;
import javafx.scene.control.Tooltip;
import org.jackhuang.hmcl.game.JavaCompatibilityWarnings;
import org.jackhuang.hmcl.setting.GameSettings;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// Builds the optional Java-advice confirmation with an instance-local, default-checked remember choice.
@NotNullByDefault
public final class JavaCompatibilityWarningDialog {
    /// Utility class.
    private JavaCompatibilityWarningDialog() {
    }

    /// Saves only on Continue with Remember selected; Cancel and window close never save the preference.
    public static MessageDialogPane create(String message, GameSettings.@Nullable Instance instance,
                                           boolean writable, Runnable proceed, Runnable cancel) {
        var remember = new JFXCheckBox(i18n("launch.java_warning.remember"));
        remember.setId("remember-java-warning");
        remember.setSelected(true);
        remember.setDisable(!writable || instance == null || !instance.isSavable());
        remember.setTooltip(new Tooltip(i18n("launch.java_warning.remember.subtitle")));
        return new MessageDialogPane.Builder(message, i18n("message.warning"), MessageDialogPane.MessageType.WARNING)
                .addBodyNode(remember)
                .addAction(i18n("launch.java_warning.continue"), () -> {
                    JavaCompatibilityWarnings.remember(instance, !remember.isDisabled() && remember.isSelected());
                    proceed.run();
                })
                .addCancel(cancel)
                .build();
    }
}
