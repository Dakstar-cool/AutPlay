package app.autplay.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Feedback for bare clickable, selectable and toggleable rows. Material controls own their shape. */
internal data class AutPlayRowIndication(val tint: Color, val animate: Boolean) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource) = RowFeedback(interactionSource, tint, animate)

    internal class RowFeedback(
        private val source: InteractionSource,
        private val tint: Color,
        private val animate: Boolean,
    ) : Modifier.Node(), DrawModifierNode {
        private val opacity = Animatable(0f)

        override fun onAttach() {
            // Clickable can attach this node lazily during the first press.
            coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                opacity.snapTo(0f)
                val active = mutableSetOf<Interaction>()
                var fade: Job? = null
                source.interactions.collect { event ->
                    when (event) {
                        is PressInteraction.Press, is FocusInteraction.Focus, is HoverInteraction.Enter -> active.add(event)
                        is PressInteraction.Release -> active.remove(event.press)
                        is PressInteraction.Cancel -> active.remove(event.press)
                        is FocusInteraction.Unfocus -> active.remove(event.focus)
                        is HoverInteraction.Exit -> active.remove(event.enter)
                    }
                    val target = when {
                        active.any { it is PressInteraction.Press } -> .15f
                        active.any { it is FocusInteraction.Focus } -> .18f
                        active.isNotEmpty() -> .08f
                        else -> 0f
                    }
                    fade?.cancel()
                    if (animate && target < opacity.value) fade = launch { opacity.animateTo(target, tween(120)) }
                    else opacity.snapTo(target)
                }
            }
        }

        override fun ContentDrawScope.draw() {
            drawContent()
            if (opacity.value > 0f) {
                val radius = minOf(14.dp.toPx(), size.minDimension / 2f)
                drawRoundRect(tint, alpha = opacity.value, cornerRadius = CornerRadius(radius))
            }
        }
    }
}
