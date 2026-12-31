package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.features.orbit.OrbitTaskRunner
import com.ai.assistance.operit.ui.features.chat.components.OrbitQuoteLine
import com.ai.assistance.operit.ui.features.chat.components.collaborationDisplayMessages
import com.ai.assistance.operit.ui.features.chat.components.collaborationKindLabelRes
import com.ai.assistance.operit.ui.features.chat.components.collaborationReportedStatusText
import com.ai.assistance.operit.ui.features.chat.components.collaborationSenderIsMainAgent
import com.ai.assistance.operit.ui.features.chat.components.currentOrbitName
import java.text.DateFormat
import java.util.Date

/**
 * What one stored "user" row says and who really sent it. The model takes the user, other agents and
 * the app itself all as its user; a person reading the record must not.
 */
internal data class OrbitSaid(
    val by: By,
    /** The agent's path, or the background task's title; empty when neither is known. */
    val name: String,
    /** For an agent's message: MESSAGE, NEW_TASK, FINAL_ANSWER or STATUS. */
    val kind: String,
    val text: String,
) {
    enum class By {
        USER, AGENT,
        /** Orbit's prompt for one run of a background task. */
        TASK,
        /** A notice the chat hides ("it is time", a tapback). */
        NOTICE,
        /** Any other turn the app started. */
        APP,
    }

    companion object {
        /**
         * The messages in [message], a row stored as the user's; a row can hold several agents' mail.
         * [assigned]: the row is in a subagent's own chat, where whoever sent the agent speaks.
         */
        fun of(message: ChatMessage, assigned: Boolean): List<OrbitSaid> = when {
            message.displayMode.isCollaborationEvent -> collaborationDisplayMessages(message.content, "")
                .map { OrbitSaid(By.AGENT, it.sender.ifBlank { message.roleName }, it.kind, it.body.trim()) }
            message.displayMode == ChatMessageDisplayMode.HIDDEN_PLACEHOLDER ||
                message.displayMode == ChatMessageDisplayMode.RECALLED ->
                listOf(OrbitSaid(By.NOTICE, "", "", message.content.trim()))
            assigned -> listOf(OrbitSaid(By.AGENT, "", "NEW_TASK", OrbitSubagents.payload(message.content).trim()))
            message.displayMode == ChatMessageDisplayMode.TOOL_DELIVERED -> listOf(
                OrbitTaskRunner.titleIn(message.content)?.let { title ->
                    OrbitSaid(By.TASK, title, "", OrbitTaskRunner.askedIn(message.content) ?: message.content.trim())
                } ?: OrbitSaid(By.APP, "", "", message.content.trim())
            )
            else -> listOf(OrbitSaid(By.USER, "", "", message.content))
        }
    }
}

/**
 * A row stored as the user's, as cards that name who really sent it, what kind of message it is and
 * when, with its words alone. [original] adds a way to the text exactly as the model got it.
 */
@Composable
internal fun OrbitSaidCards(
    message: ChatMessage,
    modifier: Modifier = Modifier,
    assigned: Boolean = false,
    original: Boolean = false,
    /** Off where a long press belongs to the message's own menu. */
    selectable: Boolean = true,
    /** Given for a developer: what the app itself sent is one line, and a tap on it opens the rest with this. */
    onOpen: ((OrbitSaidDetails) -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val said = remember(message.content, message.roleName, message.displayMode, assigned) { OrbitSaid.of(message, assigned) }
    val time = remember(message.timestamp) { orbitSaidTime(message.timestamp) }
    val attachmentOnly = stringResource(R.string.orbit_user_sent_attachment)
    val recalled = message.displayMode == ChatMessageDisplayMode.RECALLED
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        said.forEachIndexed { index, one ->
            val text = remember(one, attachmentOnly, context) {
                when {
                    one.by == OrbitSaid.By.USER -> OrbitWork.userText(one.text, attachmentOnly)
                    one.kind == "STATUS" -> collaborationReportedStatusText(context, one.text)
                    else -> one.text
                }
            }
            val (icon, title) = when (one.by) {
                OrbitSaid.By.USER -> "user" to stringResource(R.string.orbit_process_you_said)
                OrbitSaid.By.TASK -> "hourglass" to stringResource(R.string.orbit_said_task, one.name)
                // The chat shows a recalled message's line; every other notice it hides.
                OrbitSaid.By.NOTICE -> if (recalled) "undo-2" to stringResource(R.string.orbit_dev_mode_recalled)
                    else "bell" to stringResource(R.string.orbit_dev_mode_placeholder)
                OrbitSaid.By.APP -> "cog" to stringResource(R.string.orbit_said_app)
                OrbitSaid.By.AGENT -> when {
                    one.name == OrbitTaskRunner.CHAT_SENDER -> "messages-square" to currentOrbitName()
                    one.name.isBlank() || collaborationSenderIsMainAgent(one.name) -> "bot" to stringResource(R.string.orbit_said_main)
                    else -> "bot" to OrbitSubagents.titleOfPath(one.name)
                }
            }
            val kind = when {
                one.by == OrbitSaid.By.TASK -> stringResource(R.string.orbit_said_by_app)
                one.by == OrbitSaid.By.NOTICE && original && !recalled -> stringResource(R.string.orbit_dev_hidden_badge)
                one.by != OrbitSaid.By.AGENT -> null
                assigned && one.kind == "NEW_TASK" -> stringResource(R.string.orbit_process_subagent_task)
                else -> stringResource(collaborationKindLabelRes(one.kind))
            }
            val details = OrbitSaidDetails(
                icon, title, listOfNotNull(kind, time).joinToString(" · "), text,
                // The row is one text, so it opens under its last message.
                message.content.takeIf { original && index == said.lastIndex && (said.size > 1 || it.trim() != text) },
            )
            if (onOpen != null && one.by != OrbitSaid.By.USER && one.by != OrbitSaid.By.AGENT) {
                OrbitSaidLine(details, onLongClick) { onOpen(details) }
            } else {
                SaidCard(icon, title, details.detail, text, selectable, details.original, quoteIn = one.text.takeIf { one.by == OrbitSaid.By.USER })
            }
        }
    }
}

/** The shape and inner edges of every card that says who sent a message. */
internal val OrbitSaidShape = RoundedCornerShape(20.dp)
internal val OrbitSaidPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)

internal fun orbitSaidTime(at: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(at))

/** The top of such a card: who, and below it what kind of message and when. */
@Composable
internal fun OrbitSaidHeader(
    icon: String,
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.primary,
    color: Color = MaterialTheme.colorScheme.onSurface,
    detailColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    /** Drawn instead of [icon], cut round. */
    picture: (@Composable () -> Unit)? = null,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(32.dp).clip(CircleShape).background(tint.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            if (picture != null) picture()
            else Icon(orbitIcon(icon), contentDescription = null, tint = tint, modifier = Modifier.size(17.dp))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = color,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = detailColor,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * The top of a reply for a developer: whoever wrote it, when, and with which model of which config.
 * [hidden] says that the chat does not show this reply.
 */
@Composable
internal fun OrbitReplyHeader(message: ChatMessage, hidden: String?, modifier: Modifier = Modifier) {
    val name = message.roleName.trim()
    val own = com.ai.assistance.operit.ui.features.chat.components.LocalOrbitOwnAvatar.current?.takeIf { it.name == name }
    val time = remember(message.timestamp) { orbitSaidTime(message.timestamp) }
    OrbitSaidHeader(
        icon = "bot",
        title = name.ifEmpty { currentOrbitName() },
        detail = listOfNotNull(
            hidden,
            time,
            if (message.modelName.isBlank()) null
            else com.ai.assistance.operit.ui.features.chat.components.ReplyModel(message.provider, message.modelName).label,
        ).joinToString(" · "),
        modifier = modifier,
        picture = own?.content,
    )
}

@Composable
private fun SaidCard(icon: String, title: String, detail: String, text: String, selectable: Boolean, original: String?, quoteIn: String?) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = OrbitSaidShape, color = colors.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(OrbitSaidPadding)) {
            OrbitSaidHeader(icon, title, detail)
            quoteIn?.let { OrbitQuoteLine(it, Modifier.padding(top = 10.dp)) }
            OrbitFoldableText(text.ifBlank { "…" }, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 10.dp), selectable = selectable, foldedLines = 8)
            if (original != null) {
                var open by rememberSaveable { mutableStateOf(false) }
                Row(
                    Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { open = !open }.heightIn(min = 40.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(if (open) R.string.orbit_said_original_hide else R.string.orbit_said_original),
                        style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    Icon(orbitIcon(if (open) "chevron-up" else "chevron-down"), contentDescription = null, tint = colors.primary,
                        modifier = Modifier.padding(start = 4.dp).size(16.dp))
                }
                if (open) OrbitFoldableText(original.ifEmpty { "∅" },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    selectable = selectable, foldedLines = 16)
            }
        }
    }
}
