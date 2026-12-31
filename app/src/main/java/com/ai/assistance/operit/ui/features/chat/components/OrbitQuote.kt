package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.features.orbit.OrbitMailQuotes
import com.ai.assistance.operit.ui.features.orbit.orbitCardGestures
import com.ai.assistance.operit.ui.features.orbit.orbitIcon
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.QuoteExcerpt

/**
 * What a message of the user's replies to, as its quote tells: who said it ([sender]), when, and the words
 * kept of it ([excerpt]). [picked] is there while the quote still waits above the input box.
 * [byOrbit]: Orbit quoted it, so it is a message of this chat or nothing.
 */
@Immutable
internal class OrbitQuoted(
    val sender: String, val timestamp: Long, val excerpt: String, val picked: ChatMessage? = null, val byOrbit: Boolean = false,
)

/** Shows in full what a quote is of. Set in Orbit's chats; null elsewhere, where a quote takes no tap. */
internal val LocalOrbitQuoteOpener = compositionLocalOf<((OrbitQuoted) -> Unit)?> { null }

/** [LocalOrbitQuoteOpener] for a chat, for pages that show turns of more than one; null for a chat that is not one of Orbit's. */
internal val LocalOrbitQuoteOpeners = compositionLocalOf<((chatId: String) -> ((OrbitQuoted) -> Unit)?)?> { null }

/** A tap shows what the quote is of; a long press is still one on the message it stands in. */
@Composable
internal fun Modifier.opensQuote(enabled: Boolean = true, quoted: () -> OrbitQuoted): Modifier {
    val opener = LocalOrbitQuoteOpener.current
    return if (opener == null || !enabled) this
    else orbitCardGestures(onClick = { opener(quoted()) }, onClickLabel = stringResource(R.string.orbit_quote_show))
}

/** At the end of a quote that [opensQuote]. */
@Composable
internal fun QuoteOpens(tint: Color, enabled: Boolean = true) {
    if (LocalOrbitQuoteOpener.current != null && enabled) {
        Icon(orbitIcon("chevron-right"), contentDescription = null, Modifier.padding(start = 4.dp).size(12.dp), tint = tint)
    }
}

private val quotedCard = Regex("```(?:a2ui|orbit-card)[^\\n]*\\n[\\s\\S]*?(?:```|$)")
private val quotedTag = Regex("<[^>]*>")
private val blanks = Regex("\\s+")

/** What a stored message of the user's, [content], replies to, as a line that opens it; nothing where it could not. */
@Composable
internal fun OrbitQuoteLine(content: String, modifier: Modifier = Modifier) {
    if (LocalOrbitQuoteOpener.current == null) return
    val quoted = remember(content) {
        ChatMarkupRegex.replyToTag.find(content)?.let { OrbitQuoted(it.groupValues[1], it.groupValues[2].toLongOrNull() ?: 0L, QuoteExcerpt.wordsIn(it.groupValues[3])) }
    } ?: return
    val colors = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth(), color = colors.surfaceVariant, shape = RoundedCornerShape(8.dp)) {
        Row(Modifier.opensQuote { quoted }.padding(horizontal = 10.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Filled.Reply, null, Modifier.size(14.dp), tint = colors.primary)
            Spacer(Modifier.width(6.dp))
            Text(quoted.excerpt, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            QuoteOpens(colors.onSurfaceVariant)
        }
    }
}

/** Above one of Orbit's bubbles: the message it replies to, mirroring the quote above the user's own. A tap shows it in full. */
@Composable
internal fun OrbitReplyQuote(quote: OrbitPieceQuote, enabled: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth(ORBIT_BUBBLE_SHARE), color = colors.surfaceVariant, shape = RoundedCornerShape(8.dp, 8.dp, 8.dp, 2.dp)) {
        Row(
            Modifier.opensQuote(enabled) { OrbitQuoted("", quote.timestamp, quote.excerpt, byOrbit = true) }.padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.AutoMirrored.Filled.Reply,
                // Read with the words of a quote that opens, it would take their place.
                if (LocalOrbitQuoteOpener.current != null && enabled) null else stringResource(R.string.reply),
                Modifier.size(12.dp), tint = colors.primary)
            Spacer(Modifier.width(4.dp))
            Text(quote.excerpt, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            QuoteOpens(colors.onSurfaceVariant, enabled)
        }
    }
}

/** What the next message replies to, above the input box: a tap shows it in full, the cross drops it. */
@Composable
internal fun ReplyQuoteBar(message: ChatMessage, onClear: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val card = stringResource(R.string.ai_message_quoted_card)
    val preview = remember(message.content, card) {
        message.content.replace(quotedCard, "[$card]").replace(quotedTag, "").replace(blanks, " ").trim()
            .let { if (it.length > 50) it.take(50) + "..." else it }
    }
    Surface(modifier = modifier.fillMaxWidth(), color = colors.surfaceVariant, shape = RoundedCornerShape(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f)
                    .opensQuote { OrbitQuoted(message.roleName, message.timestamp, message.content, message) }
                    .padding(start = 8.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The words after it say what it is; its own name would be read in their place.
                Icon(Icons.AutoMirrored.Filled.Reply, null, Modifier.size(16.dp), tint = colors.primary)
                Spacer(Modifier.width(8.dp))
                Text(
                    (if (message.sender == OrbitMailQuotes.SENDER) message.roleName else stringResource(R.string.reply_message)) + ": $preview",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                QuoteOpens(colors.onSurfaceVariant)
            }
            IconButton(onClick = onClear, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Default.Close, stringResource(R.string.cancel_reply), Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
}
