// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.remote;

import javafx.beans.binding.Bindings;
import javafx.beans.binding.BooleanBinding;
import javafx.beans.binding.DoubleBinding;
import javafx.css.PseudoClass;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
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
    /// Squares the lower title corners while the card's own body continues below them.
    private static final PseudoClass JOINED = PseudoClass.getPseudoClass("joined");

    /// Creates the scrollable list with one complete header pinned over the scrolling content.
    AnnouncementFeed(VBox entries, @Unmodifiable List<Section> sections, @Nullable Region footer) {
        super(entries);
        setId("bf656-announcement-feed");
        setFitToWidth(true);
        setHbarPolicy(ScrollBarPolicy.NEVER);
        setMinSize(0, 0);
        setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
        ScrollUtils.installSmoothScrolling(this);

        if (sections.isEmpty())
            return;

        DoubleBinding offset = Bindings.createDoubleBinding(() -> scrollOffset(entries),
                entries.heightProperty(), viewportBoundsProperty(), vvalueProperty(), vminProperty(), vmaxProperty());
        Section first = sections.get(0);
        DoubleBinding firstTop = first.top();
        DoubleBinding coveredUntil = Bindings.createDoubleBinding(() -> offset.get() >= firstTop.get()
                        ? offset.get() + first.header().getHeight() : 0.0,
                offset, firstTop, first.header().heightProperty());
        for (int i = 0; i < sections.size(); i++) {
            Section section = sections.get(i);
            @Nullable Section next = i + 1 < sections.size() ? sections.get(i + 1) : null;
            bindHeader(section, next, offset, coveredUntil);
        }
        if (footer != null)
            clipCoveredArea(footer, coveredUntil.subtract(footer.layoutYProperty()));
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

    /// Pins the complete original header until the following header reaches the same position.
    private void bindHeader(Section section, @Nullable Section next, DoubleBinding offset, DoubleBinding coveredUntil) {
        HBox header = section.header();
        DoubleBinding top = section.top();
        BooleanBinding reachedTop = offset.greaterThanOrEqualTo(top);
        BooleanBinding active = next == null ? reachedTop : reachedTop.and(offset.lessThan(next.top()));
        header.setViewOrder(-1);
        header.translateYProperty().bind(Bindings.createDoubleBinding(
                () -> active.get() ? offset.get() - top.get() : 0.0, active, offset, top));
        FXUtils.onChangeAndOperate(active, pinned -> section.card().setViewOrder(pinned ? -1 : 0));

        clipCoveredArea(header, Bindings.createDoubleBinding(
                () -> active.get() ? 0.0 : coveredUntil.get() - top.get(), active, coveredUntil, top));
        AnnouncementBody body = section.body();
        Rectangle bodyClip = clipCoveredArea(body,
                coveredUntil.subtract(section.card().layoutYProperty()).subtract(body.layoutYProperty()));
        Runnable updateJoin = () -> header.pseudoClassStateChanged(JOINED, body.isManaged() && bodyClip.getHeight() > 0);
        FXUtils.onChangeAndOperate(bodyClip.heightProperty(), ignored -> updateJoin.run());
        FXUtils.onChange(body.managedProperty(), ignored -> updateJoin.run());
    }

    /// Keeps scrolling content below the translucent header, including during a header handoff.
    private static Rectangle clipCoveredArea(Region region, DoubleBinding coveredHeight) {
        // Retain the disclosure clip's width binding while also accounting for the covered top.
        Rectangle clip = region.getClip() instanceof Rectangle existing ? existing : FXUtils.setOverflowHidden(region);
        clip.yProperty().bind(Bindings.createDoubleBinding(
                () -> MathUtils.clamp(coveredHeight.get(), 0, region.getHeight()), coveredHeight, region.heightProperty()));
        clip.heightProperty().bind(region.heightProperty().subtract(clip.yProperty()));
        return clip;
    }

    /// A card and the header shared by its normal and pinned positions.
    /// @param card card containing the title and disclosure body
    /// @param header title row with the original collapse control
    /// @param body animated disclosure below the title row
    @NotNullByDefault
    record Section(VBox card, HBox header, AnnouncementBody body) {
        /// Returns the header's untransformed top in the scrollable list.
        DoubleBinding top() {
            return card.layoutYProperty().add(header.layoutYProperty());
        }
    }
}
