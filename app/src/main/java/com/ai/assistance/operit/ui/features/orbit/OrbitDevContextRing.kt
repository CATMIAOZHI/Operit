package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.ui.features.chat.util.formatModelWindow
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/**
 * How full the context of [chatId], the chat on screen, is: a ring that is full at what the chat's
 * model can read, with the percent in it and a dot where the chat compacts by itself. A tap says it
 * in numbers.
 */
@Composable
internal fun OrbitDevContextRing(chatId: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val core = remember(context) { ChatRuntimeHolder.getInstance(context.applicationContext).getCore(ChatRuntimeSlot.MAIN) }
    val shown by core.currentChatId.collectAsState()
    val window by core.currentWindowSizeFlow.collectAsState()
    // Kept per chat, so another chat's limit is never shown as this one's while the chats switch.
    val turn = key(chatId) {
        remember(core) { core.getApiConfigDelegate().observeTurnContext(chatId) }.collectAsState(null).value
    }
    val limit = turn?.let { (it.capacityK * 1024).toLong() } ?: 0L
    val compactAt = turn?.takeIf { it.policy.autoCompact && limit > 0 }?.let { (it.compactAtK * 1024).toLong() }
    // Asked for by its chat, so another chat's number is never shown as this one's while the chats
    // switch; the flow says when it changed.
    val used = remember(chatId, shown, window) { core.currentWindowSizeOf(chatId) }
        .takeIf { shown == chatId && it > 0 }
    val percent = used?.takeIf { limit > 0 }?.let { (it * 100 / limit).coerceAtMost(999).toInt() }
    val colors = MaterialTheme.colorScheme
    // Close to where it compacts. The main agent starts its summary about here; a subagent waits for the line.
    val near = used != null && compactAt != null && used >= compactAt * 0.8
    // Orange says a compaction is near, which is no problem; the theme's other colours are all its accent.
    val color = when {
        percent == null -> colors.onSurfaceVariant
        percent > 90 -> colors.error
        percent > 75 || near -> if (colors.background.luminance() < 0.5f) Color(0xFFFFB35C) else Color(0xFFC2570C)
        else -> colors.primary
    }
    val progress by animateFloatAsState((percent ?: 0).coerceAtMost(100) / 100f, label = "devContext")
    var open by remember { mutableStateOf(false) }
    val label = when {
        used == null -> stringResource(R.string.orbit_dev_context_unknown)
        percent == null -> stringResource(R.string.orbit_dev_context_now, tokens(used))
        // Also after the budget was made smaller than what the chat already uses.
        compactAt != null && used >= compactAt -> stringResource(R.string.orbit_dev_context_reached, percent)
        near -> stringResource(R.string.orbit_dev_context_near, percent)
        else -> stringResource(R.string.orbit_dev_context, percent)
    }
    Box(modifier) {
        Box(
            Modifier.size(38.dp).clip(CircleShape).clickable(role = Role.Button) { open = true }
                .semantics { contentDescription = label }.padding(4.dp),
            contentAlignment = Alignment.Center,
        ) {
            val track = colors.onSurface.copy(alpha = 0.1f)
            Canvas(Modifier.fillMaxSize()) {
                val width = 3.dp.toPx()
                val corner = Offset(width / 2, width / 2)
                val oval = Size(size.width - width, size.height - width)
                drawArc(track, 0f, 360f, useCenter = false, topLeft = corner, size = oval, style = Stroke(width))
                if (progress > 0f) drawArc(color, -90f, 360f * progress, useCenter = false, topLeft = corner, size = oval,
                    style = Stroke(width, cap = StrokeCap.Round))
                if (percent != null && compactAt != null) {
                    val angle = Math.toRadians(360.0 * compactAt / limit - 90)
                    val radius = oval.width / 2
                    drawCircle(colors.onSurface, 2.dp.toPx(),
                        center + Offset((radius * cos(angle)).toFloat(), (radius * sin(angle)).toFloat()))
                }
            }
            // Kept inside the ring whatever the letter size; the menu has it in full.
            val size = with(LocalDensity.current) { 10.dp.toSp() }
            Text(percent?.toString() ?: "–", fontSize = size, lineHeight = size, fontWeight = FontWeight.Bold, color = color,
                maxLines = 1, modifier = Modifier.clearAndSetSemantics { })
        }
        OrbitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Column(Modifier.widthIn(max = 260.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (used == null) Text(stringResource(R.string.orbit_dev_context_unknown_hint), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
                else if (percent != null) {
                    Text(stringResource(R.string.orbit_dev_context_used, tokens(used), formatModelWindow(limit / 1024f)),
                        style = MaterialTheme.typography.bodySmall)
                    if (compactAt != null) Text(stringResource(R.string.orbit_dev_context_compact, tokens(compactAt)),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

/** 1536 as "1.5K", 307200 as "300K". */
private fun tokens(count: Long): String {
    val k = count / 1024.0
    return if (k < 10) String.format(Locale.ROOT, "%.1fK", k) else "${Math.round(k)}K"
}
