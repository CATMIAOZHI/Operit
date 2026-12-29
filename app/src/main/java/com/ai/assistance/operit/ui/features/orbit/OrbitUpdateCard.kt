package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.updates.AppUpdateDownload
import com.ai.assistance.operit.data.updates.AppUpdateOffer

/**
 * "Orbit has a new version" at the end of the main chat [chatId] (see [AppUpdateOffer]). Both
 * buttons put the card away; updating goes on in the background, so the user stays in the chat.
 */
@Composable
internal fun OrbitUpdateCard(chatId: String, bubbleColor: Color) {
    val offer by AppUpdateOffer.card.collectAsState()
    val card = offer?.takeIf { it.chatId == chatId } ?: return
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val shown = remember { Animatable(0f) }
    LaunchedEffect(Unit) { shown.animateTo(1f) }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = bubbleColor,
        modifier = Modifier.padding(vertical = com.ai.assistance.operit.ui.features.chat.components.ORBIT_BUBBLE_EDGE).widthIn(max = 320.dp)
            .graphicsLayer { alpha = shown.value },
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Orbit's home-screen icon, both of its layers, as on the about page.
                Box(Modifier.size(52.dp).clip(RoundedCornerShape(14.dp))) {
                    Image(painterResource(R.drawable.ic_launcher_orbit_background), null, Modifier.fillMaxSize())
                    Image(painterResource(R.drawable.ic_launcher_orbit_foreground), null, Modifier.fillMaxSize())
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.orbit_update_card_title),
                        style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                    Text(stringResource(R.string.orbit_update_card_text, card.version),
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                UpdateCardButton(stringResource(R.string.orbit_update_card_later), colors.surface, colors.onSurface,
                    Modifier.weight(1f)) { AppUpdateOffer.answered(context) }
                UpdateCardButton(stringResource(R.string.orbit_update_card_now), colors.primary, colors.onPrimary,
                    Modifier.weight(1f)) {
                    AppUpdateOffer.answered(context)
                    AppUpdateDownload.startLatest(context, card.version)
                }
            }
        }
    }
}

@Composable
private fun UpdateCardButton(text: String, color: Color, textColor: Color, modifier: Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(50), color = color, modifier = modifier.heightIn(min = 48.dp)) {
        Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            Text(text, style = MaterialTheme.typography.titleSmall, color = textColor, textAlign = TextAlign.Center)
        }
    }
}
