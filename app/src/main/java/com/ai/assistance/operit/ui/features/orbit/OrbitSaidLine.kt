package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.features.chat.components.SummaryAction
import com.ai.assistance.operit.ui.features.chat.components.part.DevCard
import com.ai.assistance.operit.ui.features.chat.components.part.DevCode
import com.ai.assistance.operit.ui.features.chat.components.rawChunks

/** One message with who sent it; [original] is the text as the model got it, when that differs from [text]. */
internal data class OrbitSaidDetails(
    val icon: String,
    val title: String,
    val detail: String,
    val text: String,
    val original: String?,
)

private val saidTag = Regex("^\\[[\\w-]+]\\s*")
private val saidSpace = Regex("\\s+")

/** How [text] starts, on one line and without the tag the app marks its notices with. */
internal fun orbitSaidPreview(text: String): String =
    text.take(400).trim().replaceFirst(saidTag, "").replace(saidSpace, " ").take(120)

/** What the app itself sent, as one line for a developer: what it is and how it starts. */
@Composable
internal fun OrbitSaidLine(said: OrbitSaidDetails, onLongClick: (() -> Unit)?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainerLow)
            .combinedClickable(role = Role.Button, onLongClick = onLongClick, onClick = onClick)
            .heightIn(min = 40.dp).padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(22.dp).clip(CircleShape).background(colors.primary.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            Icon(orbitIcon(said.icon), contentDescription = null, tint = colors.primary, modifier = Modifier.size(13.dp))
        }
        Spacer(Modifier.width(8.dp))
        val line = remember(said.title, said.text, colors.onSurface) {
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.onSurface, fontWeight = FontWeight.Medium)) { append(said.title) }
                append("  ")
                append(orbitSaidPreview(said.text))
            }
        }
        Text(line, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Normal, color = colors.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(4.dp))
        Icon(orbitIcon("chevron-right"), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(14.dp))
    }
}

/** All of a message opened from its [OrbitSaidLine]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitSaidSheet(said: OrbitSaidDetails, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var raw by remember { mutableStateOf(false) }
    val shown = said.original?.takeIf { raw } ?: said.text
    val parts = remember(shown) { rawChunks(shown) }
    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp)) {
            item("head") {
                Column(Modifier.padding(start = 4.dp, end = 4.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OrbitSaidHeader(said.icon, said.title, said.detail)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (said.original != null) SummaryAction("code-xml", stringResource(R.string.orbit_said_original), on = raw) { raw = !raw }
                        SummaryAction("copy", stringResource(R.string.copy), enabled = shown.isNotEmpty()) { orbitDevCopy(context, shown) }
                    }
                }
            }
            items(parts.size) { part ->
                DevCard(first = part == 0, last = part == parts.lastIndex) {
                    if (raw) DevCode(parts[part])
                    else SelectionContainer {
                        Text(parts[part].ifBlank { "…" }, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}