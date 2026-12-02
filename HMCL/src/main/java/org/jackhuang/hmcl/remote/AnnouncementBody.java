// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.remote;

import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.geometry.Orientation;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.ButtonBase;
import javafx.scene.layout.Region;
import javafx.stage.Window;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.SVG;
import org.jackhuang.hmcl.ui.animation.AnimationUtils;
import org.jackhuang.hmcl.ui.animation.Motion;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// Reveals a Markdown announcement at its natural size while animating the space reserved for it.
@NotNullByDefault
final class AnnouncementBody extends Region {
    /// Contains the date, Markdown and any loading or error notices.
    private final Region content;
    /// Controls disclosure and receives focus if its content closes with focus inside.
    private final ButtonBase toggle;
    /// Fraction of the natural height currently revealed, also driving the arrow rotation.
    private final DoubleProperty reveal = new SimpleDoubleProperty(this, "reveal");
    /// Requested state, which can change before the current animation finishes.
    private boolean expanded;
    /// Current disclosure animation, if any.
    private @Nullable Timeline animation;

    /// Creates the disclosure in its saved state and installs the rotating arrow on its toggle.
    AnnouncementBody(Region content, ButtonBase toggle, boolean expanded) {
        this.content = content;
        this.toggle = toggle;
        this.expanded = expanded;
        getChildren().add(content);
        setMinWidth(0);
        setMinHeight(USE_PREF_SIZE);
        setMaxHeight(USE_PREF_SIZE);
        FXUtils.setOverflowHidden(this);
        reveal.addListener(observable -> requestLayout());

        Node arrow = SVG.KEYBOARD_ARROW_DOWN.createIcon(20);
        arrow.rotateProperty().bind(reveal.multiply(-180));
        toggle.setGraphic(arrow);
        settle();
        sceneProperty().addListener(observable -> {
            if (getScene() == null && animation != null)
                settle();
        });
    }

    /// Returns the last requested state even while the body is moving.
    boolean isExpanded() {
        return expanded;
    }

    /// Changes the target, reversing from the current reveal fraction if playback is in progress.
    void setExpanded(boolean expanded) {
        if (this.expanded == expanded)
            return;

        this.expanded = expanded;
        double start = reveal.get();
        double end = expanded ? 1 : 0;
        stopAnimation();
        @Nullable Scene scene = getScene();
        @Nullable Window window = scene == null ? null : scene.getWindow();
        if (!expanded && scene != null)
            returnFocus(scene);

        if (!AnimationUtils.isAnimationEnabled() || window == null || !window.isShowing() || start == end) {
            settle();
            return;
        }

        setDisable(!expanded);
        setVisible(true);
        setManaged(true);
        reveal.set(start);
        Timeline timeline = new Timeline(new KeyFrame(Motion.MEDIUM1.multiply(Math.abs(end - start)),
                new KeyValue(reveal, end, Motion.EASE)));
        animation = timeline;
        timeline.setOnFinished(event -> {
            animation = null;
            settle();
        });
        timeline.play();
    }

    /// Returns keyboard focus to the toggle when the closing body contains the focused node.
    private void returnFocus(Scene scene) {
        for (@Nullable Node focused = scene.getFocusOwner(); focused != null; focused = focused.getParent()) {
            if (focused == this) {
                toggle.requestFocus();
                break;
            }
        }
    }

    /// Stops a running animation before replacing it or settling the body.
    private void stopAnimation() {
        if (animation != null) {
            animation.stop();
            animation = null;
        }
    }

    /// Applies the full target state and releases layout space when closed.
    private void settle() {
        stopAnimation();
        reveal.set(expanded ? 1 : 0);
        setDisable(!expanded);
        setVisible(expanded);
        setManaged(expanded);
    }

    /// Lets the parent measure the wrapped Markdown at the available width.
    @Override
    public Orientation getContentBias() {
        return Orientation.HORIZONTAL;
    }

    /// Delegates natural width to the Markdown and date.
    @Override
    protected double computePrefWidth(double height) {
        return content.prefWidth(-1);
    }

    /// Recalculates the revealed height when the width or content changes.
    @Override
    protected double computePrefHeight(double width) {
        return content.prefHeight(width) * reveal.get();
    }

    /// Lays out the full body so clipping reveals it without compressing paragraphs or images.
    @Override
    protected void layoutChildren() {
        double width = getWidth();
        content.resizeRelocate(0, 0, width, content.prefHeight(width));
    }
}
