package com.gathin.tvhome.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.relocation.BringIntoViewModifierNode

// Swallows the framework's default focus bring-into-view at the node
// level: the node does nothing, so a focus gain never auto-scrolls.
// Shared by the weather page hourly LazyRow and the slimming screen
// (previously copied verbatim in both files). Scrolling stays explicit.
internal fun Modifier.suppressBringIntoView(): Modifier = this then SuppressBringIntoViewElement()

internal data class SuppressBringIntoViewElement(val dummy: Unit = Unit) : ModifierNodeElement<SuppressBringIntoViewNode>() {
    override fun create() = SuppressBringIntoViewNode()
    override fun update(node: SuppressBringIntoViewNode) {}
    override fun InspectorInfo.inspectableProperties() { name = "suppressBringIntoView" }
}

internal class SuppressBringIntoViewNode : Modifier.Node(), BringIntoViewModifierNode {
    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) {
    }
}
