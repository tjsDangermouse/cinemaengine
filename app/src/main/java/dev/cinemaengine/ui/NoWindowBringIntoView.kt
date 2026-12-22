package dev.cinemaengine.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.node.ModifierNodeElement

/**
 * Stops Compose from asking the window manager to bring a focused control into view.
 *
 * Every focusable control (buttons, cards) asks its ancestors to bring it into view when it takes
 * focus; scrolling lists act on that themselves and pass it on, and at the top Compose calls
 * View.requestRectangleOnScreen, which ends in a binder call to the system
 * (IWindowSession.onRectangleOnScreenRequested). On the Fire TV that call twice blocked the app's
 * main thread for about 14 s while system_server stalled, freezing the screen and the film's
 * picture (Up pressed during playback, 22 Dec). The app is full screen and never needs the window
 * to move, so the request ends here, at the root. Lists still scroll to the focused item.
 */
fun Modifier.noWindowBringIntoView(): Modifier = this then NoWindowBringIntoViewElement

private object NoWindowBringIntoViewElement : ModifierNodeElement<NoWindowBringIntoViewNode>() {
    override fun create() = NoWindowBringIntoViewNode()
    override fun update(node: NoWindowBringIntoViewNode) = Unit
    override fun hashCode() = 0x6e6f7762
    override fun equals(other: Any?) = other === this
}
