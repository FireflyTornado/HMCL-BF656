// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.remote;

import javafx.beans.binding.Bindings;
import javafx.beans.binding.DoubleBinding;
import javafx.css.PseudoClass;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.ScrollUtils;
import org.jackhuang.hmcl.util.MathUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.List;

/// Scrolls a single list of announcement cards with interactive headers that can pin to the viewport.
@NotNullByDefault
final class AnnouncementFeed extends ScrollPane {
    /// Gives a translated header an opaque surface while it overlaps the scrolling body.
    private static final PseudoClass STICKY = PseudoClass.getPseudoClass("sticky");

    /// Creates the scrollable list and binds each header to the viewport and to the following header.
    AnnouncementFeed(VBox entries, @Unmodifiable List<Section> sections) {
        super(entries);
        setId("bf656-announcement-feed");
        setFitToWidth(true);
        setHbarPolicy(ScrollBarPolicy.NEVER);
        setMinSize(0, 0);
        setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
        ScrollUtils.installSmoothScrolling(this);

        DoubleBinding offset = Bindings.createDoubleBinding(() -> scrollOffset(entries),
                entries.heightProperty(), viewportBoundsProperty(), vvalueProperty(), vminProperty(), vmaxProperty());
        for (int i = 0; i < sections.size(); i++) {
            Section section = sections.get(i);
            @Nullable Section next = i + 1 < sections.size() ? sections.get(i + 1) : null;
            bindHeader(section, next, offset);
        }
    }

    /// Returns the viewport's top in list coordinates, using the scroll pane's pixel snapping.
    private double scrollOffset(VBox entries) {
        double range = getVmax() - getVmin();
        if (range <= 0)
            return 0;
        double fraction = MathUtils.clamp((getVvalue() - getVmin()) / range, 0, 1);
        double overflow = Math.max(0, entries.getHeight() - getViewportBounds().getHeight());
        return -snapPositionY(-fraction * overflow);
    }

    /// Moves the original control without changing its layout slot or duplicating its event handlers.
    private void bindHeader(Section section, @Nullable Section next, DoubleBinding offset) {
        HBox header = section.header();
        DoubleBinding top = section.top();
        DoubleBinding end = next == null
                ? section.card().layoutYProperty().add(section.card().heightProperty())
                : next.top();
        header.getStyleClass().add("announcement-header");
        header.setViewOrder(-1);
        header.translateYProperty().bind(Bindings.createDoubleBinding(() -> {
            double viewportTop = offset.get();
            double sectionEnd = end.get();
            if (viewportTop >= sectionEnd)
                return 0.0;
            // The following title pushes this one out as it reaches the pinned row.
            return Math.max(0, Math.min(viewportTop, sectionEnd - header.getHeight()) - top.get());
        }, offset, top, end, header.heightProperty()));
        FXUtils.onChangeAndOperate(header.translateYProperty(), translation -> {
            boolean pinned = translation.doubleValue() > 0;
            header.pseudoClassStateChanged(STICKY, pinned);
            section.card().setViewOrder(pinned ? -1 : 0);
        });
    }

    /// A card and the header shared by its normal and pinned positions.
    /// @param card card containing the title and disclosure body
    /// @param header title row with the original collapse control
    @NotNullByDefault
    record Section(VBox card, HBox header) {
        /// Returns the header's untransformed top in the scrollable list.
        DoubleBinding top() {
            return card.layoutYProperty().add(header.layoutYProperty());
        }
    }
}
