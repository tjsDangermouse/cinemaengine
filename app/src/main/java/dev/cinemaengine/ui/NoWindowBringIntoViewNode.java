package dev.cinemaengine.ui;

import androidx.compose.foundation.relocation.BringIntoViewParent;
import androidx.compose.foundation.relocation.BringIntoViewResponderNode;
import androidx.compose.ui.Modifier;
import androidx.compose.ui.geometry.Rect;
import androidx.compose.ui.layout.LayoutCoordinates;
import androidx.compose.ui.node.TraversableNode;

import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlin.jvm.functions.Function0;

/**
 * The node behind {@code Modifier.noWindowBringIntoView()} (see NoWindowBringIntoView.kt).
 * Written in Java because Compose 1.7 marks BringIntoViewParent and BringIntoViewResponderNode
 * internal in Kotlin; both are public on the JVM. Compose finds the parent for a bring-into-view
 * request as the nearest ancestor whose traverse key equals BringIntoViewResponderNode's, so this
 * node at the root answers in place of the window (and does nothing).
 */
final class NoWindowBringIntoViewNode extends Modifier.Node implements TraversableNode, BringIntoViewParent {
    @Override
    public Object getTraverseKey() {
        return BringIntoViewResponderNode.TraverseKey;
    }

    @Override
    public Object bringChildIntoView(LayoutCoordinates childCoordinates, Function0<Rect> boundsProvider, Continuation<? super Unit> continuation) {
        return Unit.INSTANCE;
    }
}
