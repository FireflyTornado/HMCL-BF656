// SPDX-FileCopyrightText: Copyright (C) 2021 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.main;

import javafx.scene.control.ScrollPane;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.bf656.BF656Metadata;
import org.jackhuang.hmcl.theme.Themes;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.ScrollUtils;
import org.jackhuang.hmcl.ui.WeakListenerHolder;
import org.jackhuang.hmcl.ui.construct.ComponentList;
import org.jackhuang.hmcl.ui.construct.ImageContainer;
import org.jackhuang.hmcl.ui.construct.LineButton;
import org.jackhuang.hmcl.ui.construct.SpinnerPane;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;

/// Displays the BF656 community and issue tracker without upstream contact fallbacks.
public class FeedbackPage extends SpinnerPane {

    /// Retains the theme listener used to switch the GitHub icon.
    private final WeakListenerHolder holder = new WeakListenerHolder();

    /// Creates the project contacts, using a copy action when only a QQ group number is supplied.
    public FeedbackPage() {
        VBox content = new VBox();
        content.getStyleClass().add("spinner-pane-content");
        ScrollPane scrollPane = new ScrollPane(content);
        scrollPane.setFitToWidth(true);
        ScrollUtils.installSmoothScrolling(scrollPane);
        setContent(scrollPane);

        ComponentList groups = new ComponentList();
        {
            boolean available = !BF656Metadata.QQ_GROUP_URL.isEmpty();
            var users = available ? LineButton.createExternalLinkButton(BF656Metadata.QQ_GROUP_URL) : new LineButton();
            var groupImage = new ImageContainer(32, 32);
            groupImage.setImage(FXUtils.newBuiltinImage("/assets/img/bf656-group.jpg"));
            groupImage.setMouseTransparent(true);
            users.setLargeTitle(true);
            users.setLeading(groupImage);
            users.setTitle(i18n("contact.chat.qq_group"));
            users.setSubtitle(i18n(available ? "contact.chat.qq_group.statement" : "bf656.contact.unavailable"));
            users.setDisable(!available);
            if (!available && !BF656Metadata.QQ_GROUP_NUMBER.isEmpty()) {
                users.setDisable(false);
                users.setSubtitle(i18n("bf656.contact.qq_group.copy"));
                users.setTrailingIcon(SVG.CONTENT_COPY);
                users.setOnAction(event -> FXUtils.copyText(BF656Metadata.QQ_GROUP_NUMBER));
            }

            groups.getContent().setAll(users);
        }

        ComponentList feedback = new ComponentList();
        {
            boolean available = !BF656Metadata.FEEDBACK_URL.isEmpty();
            var github = available ? LineButton.createExternalLinkButton(BF656Metadata.FEEDBACK_URL) : new LineButton();
            github.setLargeTitle(true);
            github.setTitle(i18n("contact.feedback.github"));
            github.setSubtitle(i18n(available ? "contact.feedback.github.statement" : "bf656.contact.unavailable"));
            github.setDisable(!available);

            holder.add(FXUtils.onWeakChangeAndOperate(Themes.darkModeProperty(), darkMode -> {
                github.setLeading(darkMode
                        ? FXUtils.newBuiltinImage("/assets/img/github-white.png")
                        : FXUtils.newBuiltinImage("/assets/img/github.png"));
            }));

            feedback.getContent().setAll(github);
        }

        content.getChildren().addAll(
                ComponentList.createComponentListTitle(i18n("contact.chat")),
                groups,
                ComponentList.createComponentListTitle(i18n("contact.feedback")),
                feedback
        );
    }
}
