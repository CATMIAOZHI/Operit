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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import java.util.Locale

/**
 * How full the context of [chatId], the chat on screen, is: a ring with the percent in it, full
 * where the chat compacts by itself. A tap says it in numbers.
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
    val compacts = turn?.policy?.autoCompact == true
    val limit = turn?.let { ((if (compacts) it.compactAtK else it.windowK) * 1024).toLong() } ?: 0L
    // Asked for by its chat, so another chat's number is never shown as this one's while the chats
    // switch; the flow says when it changed.
    val used = remember(chatId, shown, window) { core.currentWindowSizeOf(chatId) }
        .takeIf { shown == chatId && it > 0 }
    val percent = used?.takeIf { limit > 0 }?.let { (it * 100 / limit).coerceAtMost(999).toInt() }
    val colors = MaterialTheme.colorScheme
    // The same colours as the ring of other chats.
    val color = when {
        percent == null -> colors.onSurfaceVariant
        percent > 90 -> colors.error
        percent > 75 -> colors.tertiary
        else -> colors.primary
    }
    val progress by animateFloatAsState((percent ?: 0).coerceAtMost(100) / 100f, label = "devContext")
    var open by remember { mutableStateOf(false) }
    val label = when {
        used == null -> stringResource(R.string.orbit_dev_context_unknown)
        percent == null -> stringResource(R.string.orbit_dev_context_now, tokens(used))
        compacts -> stringResource(R.string.orbit_dev_context_to_compact, percent)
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
                else if (percent != null) Text(stringResource(
                    if (compacts) R.string.orbit_dev_context_compact else R.string.orbit_dev_context_used,
                    tokens(used), tokens(limit)), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** 1536 as "1.5K", 307200 as "300K". */
private fun tokens(count: Long): String {
    val k = count / 1024.0
    return if (k < 10) String.format(Locale.ROOT, "%.1fK", k) else "${Math.round(k)}K"
}
