package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer

private val MARK_COLORS = listOf(
    Color(0xFFEC6FA9), Color(0xFF7CC47A), Color(0xFFEF6B6B), Color(0xFF45B5C4),
    Color(0xFF4C8DF6), Color(0xFFF5BD2E), Color(0xFF2DB68A), Color(0xFF9A7BEA),
)

private enum class MarkShape { PETALS, PINWHEEL, RAYS, BLOSSOM, LEAVES }

/** The small colored flower that tells agents apart; the same [seed] always draws the same one. */
@Composable
internal fun OrbitAgentMark(seed: String, spinning: Boolean, modifier: Modifier = Modifier) {
    val hash = remember(seed) { seed.hashCode() and Int.MAX_VALUE }
    val color = MARK_COLORS[hash % MARK_COLORS.size]
    val shape = MarkShape.entries[hash / MARK_COLORS.size % MarkShape.entries.size]
    val petals = 4 + hash / (MARK_COLORS.size * MarkShape.entries.size) % 4
    val turning = if (spinning) {
        val angle = rememberInfiniteTransition(label = "agent-mark")
            .animateFloat(0f, 360f, infiniteRepeatable(tween(6_000, easing = LinearEasing)), label = "agent-mark")
        // Only the layer turns; the flower in it is not drawn again.
        Modifier.graphicsLayer { rotationZ = angle.value }
    } else Modifier
    Canvas(modifier.then(turning)) { drawMark(shape, petals, color) }
}

private fun DrawScope.drawMark(shape: MarkShape, petals: Int, color: Color) {
    val r = size.minDimension / 2f
    val soft = color.copy(alpha = 0.72f)
    fun around(count: Int, draw: DrawScope.() -> Unit) = repeat(count) { rotate(360f / count * it) { draw() } }
    when (shape) {
        // Overlapping ovals from the center out.
        MarkShape.PETALS -> around(petals + 1) {
            drawOval(soft, Offset(center.x - r * 0.24f, center.y - r), Size(r * 0.48f, r * 0.92f))
        }
        // Blades leaning one way.
        MarkShape.PINWHEEL -> {
            val blade = Path().apply {
                moveTo(center.x, center.y)
                quadraticTo(center.x - r * 0.1f, center.y - r * 0.8f, center.x + r * 0.45f, center.y - r * 0.89f)
                quadraticTo(center.x + r * 0.6f, center.y - r * 0.35f, center.x, center.y)
            }
            around(petals + 1) { drawPath(blade, color.copy(alpha = 0.85f)) }
        }
        // Thin rays with a gap in the middle.
        MarkShape.RAYS -> around(petals * 2) {
            drawRoundRect(color, Offset(center.x - r * 0.08f, center.y - r), Size(r * 0.16f, r * 0.72f), CornerRadius(r * 0.08f))
        }
        // Round petals with a pale heart.
        MarkShape.BLOSSOM -> {
            around(petals + 1) { drawCircle(soft, r * 0.36f, Offset(center.x, center.y - r * 0.62f)) }
            drawCircle(Color.White.copy(alpha = 0.85f), r * 0.2f)
        }
        // Pointed leaves.
        MarkShape.LEAVES -> {
            val leaf = Path().apply {
                moveTo(center.x, center.y)
                quadraticTo(center.x - r * 0.62f, center.y - r * 0.5f, center.x, center.y - r)
                quadraticTo(center.x + r * 0.62f, center.y - r * 0.5f, center.x, center.y)
            }
            around(petals - 1) { drawPath(leaf, soft) }
        }
    }
}
