package com.ai.assistance.operit.ui.features.chat.components

import android.content.Context
import android.content.res.Configuration
import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.features.orbit.OrbitSummary
import com.ai.assistance.operit.ui.features.chat.components.part.DevCard
import com.ai.assistance.operit.ui.features.chat.components.part.DevCode
import com.ai.assistance.operit.ui.features.chat.components.part.DevFold
import com.ai.assistance.operit.ui.features.orbit.OrbitConfirmDialog
import com.ai.assistance.operit.ui.features.orbit.OrbitModalBottomSheet
import com.ai.assistance.operit.ui.features.orbit.OrbitStyledText
import com.ai.assistance.operit.ui.features.orbit.boardMarkdown
import com.ai.assistance.operit.ui.features.orbit.orbitDevCopy
import com.ai.assistance.operit.ui.features.orbit.orbitIcon
import com.ai.assistance.operit.util.LocaleUtils
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The summary's parts, with what was attached to it already cut into pieces a list can hold. */
private class SummaryPage(val details: SummaryDetails, val attached: List<Pair<SummaryAttachment, List<String>>>)

/**
 * What a summary says, by section: each matter as a card that opens on a tap, the rest as lists.
 * What the app attached for the model stays folded at the end, and the stored text is one tap away.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SummaryDetailsSheet(message: ChatMessage, onDismiss: () -> Unit, onEdit: (() -> Unit)?, onDelete: (() -> Unit)?) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    // Read off the main thread: the guides of the tools in use make some summaries 100,000 characters long.
    val page by produceState<SummaryPage?>(null, message.content) {
        value = withContext(Dispatchers.Default) {
            val details = summaryDetails(message.content, summaryMarkers(context))
            SummaryPage(details, details.attached.map { it to rawChunks(it.text) })
        }
    }
    var raw by remember { mutableStateOf(false) }
    val rawParts by produceState(emptyList<String>(), message.content, raw) {
        if (raw) value = withContext(Dispatchers.Default) { rawChunks(message.content) }
    }
    var confirmDelete by remember { mutableStateOf(false) }
    val open = remember(message.content) { mutableStateMapOf<String, Boolean>() }
    val head: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = colors.surfaceContainerHighest, modifier = Modifier.size(44.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(orbitIcon("scroll-text"), contentDescription = null, tint = colors.onSurface, modifier = Modifier.size(22.dp))
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.history_dialog_summary), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                    // The send time of the last message it covers; older summaries did not keep it.
                    if (message.completedAt > 0) Text(
                        stringResource(R.string.summary_until, DateUtils.formatDateTime(context, message.completedAt,
                            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)),
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                    )
                }
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SummaryAction("code-xml", stringResource(R.string.orbit_dev_tool_raw), on = raw) { raw = !raw }
                // What is on the screen: the summary without what was attached, or all of it as raw text.
                val copied = if (raw) message.content else page?.details?.text.orEmpty()
                SummaryAction("copy", stringResource(R.string.copy), enabled = copied.isNotEmpty()) { orbitDevCopy(context, copied) }
                if (onEdit != null) SummaryAction("pencil", stringResource(R.string.edit), onClick = onEdit)
                if (onDelete != null) SummaryAction("trash-2", stringResource(R.string.delete), tint = colors.error) { confirmDelete = true }
            }
        }
    }
    // Each view keeps its own place.
    val tidyList = rememberLazyListState()
    val rawList = rememberLazyListState()
    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        BoxWithConstraints(Modifier.fillMaxWidth().fillMaxHeight(0.92f)) {
            // In a low window or with large text the top would leave no room to read, so it scrolls along.
            val fixedHead = maxHeight >= 420.dp * LocalDensity.current.fontScale
            val shown = page
            Column(Modifier.fillMaxSize()) {
                if (fixedHead) head(Modifier.padding(horizontal = 20.dp))
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    state = if (raw) rawList else tidyList,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
                ) {
                    if (!fixedHead) item("head") { head(Modifier.padding(horizontal = 4.dp)) }
                    if (raw) items(rawParts.size) { part ->
                        DevCard(first = part == 0, last = part == rawParts.lastIndex) { DevCode(rawParts[part]) }
                    } else if (shown != null) {
                        if (shown.details.sections.isEmpty()) item("empty") {
                            Text(stringResource(R.string.summary_empty), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
                        }
                        shown.details.sections.forEachIndexed { place, section -> section(place, section, open) }
                        if (shown.attached.isNotEmpty()) item("attached") { SummaryTitle(stringResource(R.string.summary_attached)) }
                        shown.attached.forEach { (attachment, parts) -> attachment(attachment, parts, open) }
                    }
                }
            }
        }
        if (confirmDelete && onDelete != null) OrbitConfirmDialog(
            title = stringResource(R.string.confirm_delete_summary),
            message = stringResource(R.string.confirm_delete_summary_message),
            confirmLabel = stringResource(R.string.delete),
            destructive = true,
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Volatile private var knownMarkers: SummaryMarkers? = null

/** The words the attached parts begin with, in every language the app could have been in when it wrote them. */
private fun summaryMarkers(context: Context): SummaryMarkers = knownMarkers ?: run {
    val written = LocaleUtils.getSupportedLanguages().filter { it.code != LocaleUtils.LanguageCodes.AUTO }.map { language ->
        context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(LocaleUtils.getLocaleForLanguageCode(language.code))
        })
    }
    SummaryMarkers(
        review = written.map { it.getString(R.string.ai_message_dialogue_review).trim() }.toSet(),
        // The last two titles are from before 1.12.1.
        packages = written.map { it.getString(R.string.ai_message_package_warmup_title).trim() }.toSet() + "【工具包预热】" + "【Package Warmup】",
        packagesIntro = written.flatMap {
            listOf(it.getString(R.string.ai_message_package_warmup_intro).trim(), it.getString(R.string.ai_message_package_warmup_empty).trim())
        }.toSet(),
        notes = setOf(OrbitSummary.reconcileNote(english = false).substringBefore("。"), OrbitSummary.reconcileNote(english = true).substringBefore(". ")),
        goOn = written.map { it.getString(R.string.ai_message_continue_task_if_complete, "").trim() }.toSet(),
    )
}.also { knownMarkers = it }

/** A round button at the top of a sheet that shows a record. */
@Composable
internal fun SummaryAction(
    icon: String,
    label: String,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    /** Whether it is switched on; null for one that only acts. */
    on: Boolean? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        color = if (on == true) colors.onSurface else colors.surfaceContainerHighest,
        contentColor = if (on == true) colors.surface else tint.copy(alpha = if (enabled) 1f else 0.38f),
        modifier = if (on == null) Modifier else Modifier.semantics { selected = on },
    ) {
        Row(Modifier.heightIn(min = 40.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(orbitIcon(icon), contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun SummaryTitle(title: String, count: Int = 0) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 12.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f, fill = false).semantics { heading() })
        if (count > 1) Text(count.toString(), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun LazyListScope.section(place: Int, section: SummarySection, open: MutableMap<String, Boolean>) {
    val blocks = section.blocks
    if (section.title.isNotEmpty()) item("title:$place") { SummaryTitle(section.title, blocks.count { it is SummaryMatter }) }
    items(blocks.size, key = { "block:$place:$it" }, contentType = { blocks[it]::class }) { index ->
        when (val block = blocks[index]) {
            is SummaryMatter -> {
                val id = "$place:$index"
                SummaryMatterCard(block, open = open[id] == true) { open[id] = it }
            }
            // Lines that follow one another read as one card.
            is SummaryText -> DevCard(first = blocks.getOrNull(index - 1) !is SummaryText, last = blocks.getOrNull(index + 1) !is SummaryText) {
                Row(Modifier.fillMaxWidth().padding(start = (block.indent * 14).dp, top = 4.dp, bottom = 4.dp)) {
                    if (block.marker.isNotEmpty()) Text(block.marker, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.widthIn(min = 16.dp).padding(end = 6.dp))
                    SummaryRichText(block.text, Modifier.weight(1f))
                }
            }
        }
    }
}

/** Folded, a matter says where it stands and what it waits for; open, all of its lines. */
@Composable
private fun SummaryMatterCard(matter: SummaryMatter, open: Boolean, onOpen: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val expand = stringResource(R.string.common_expand)
    val foldable = matter.fields.size > 1
    val whole = open || !foldable
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerHighest.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
    ) {
        Column(Modifier.then(if (whole) Modifier else Modifier.clickable(onClickLabel = expand) { onOpen(true) }).padding(start = 14.dp, bottom = 12.dp)) {
            Row(Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f).padding(top = 12.dp, end = if (foldable) 0.dp else 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (matter.title.isNotEmpty()) Text(matter.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    SummaryRichText(matter.fields.first().text, live = whole, maxLines = if (whole) Int.MAX_VALUE else 4)
                }
                if (whole && foldable) IconButton(onClick = { onOpen(false) }) {
                    Icon(orbitIcon("chevron-up"), contentDescription = stringResource(R.string.common_collapse),
                        tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
                } else if (foldable) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    Icon(orbitIcon("chevron-down"), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
            }
            if (whole) matter.fields.drop(1).forEach { field ->
                Column(Modifier.fillMaxWidth().padding(top = 10.dp, end = 14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (field.label.isNotEmpty()) Text(field.label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    SummaryRichText(field.text)
                }
            } else matter.waiting?.let { field ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp, end = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(field.label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    SummaryRichText(field.text, Modifier.weight(1f), live = false, maxLines = 2,
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

private fun LazyListScope.attachment(attachment: SummaryAttachment, parts: List<String>, open: MutableMap<String, Boolean>) {
    val id = "attached:${attachment.kind}"
    item(id) {
        val shown = open[id] == true
        val label = stringResource(if (shown) R.string.common_collapse else R.string.common_expand)
        DevCard(first = true, last = !shown) {
            Row(Modifier.fillMaxWidth().clickable(onClickLabel = label) { open[id] = !shown }.heightIn(min = 32.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(when (attachment.kind) {
                        SummaryAttachment.Kind.REVIEW -> R.string.summary_attached_review
                        SummaryAttachment.Kind.PACKAGES -> R.string.summary_attached_packages
                        SummaryAttachment.Kind.NOTES -> R.string.summary_attached_notes
                    }),
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
                )
                Text(stringResource(R.string.summary_chars, NumberFormat.getIntegerInstance().format(attachment.text.length)),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Icon(orbitIcon(if (shown) "chevron-up" else "chevron-down"), contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            }
        }
    }
    if (open[id] == true) items(parts.size, key = { "$id:$it" }, contentType = { "part" }) { part ->
        DevCard(first = false, last = part == parts.lastIndex) {
            DevCode(parts[part])
            if (part == parts.lastIndex) DevFold(open = true) { open[id] = false }
        }
    }
}

/**
 * A line of the summary with its Markdown shown as styling. The message numbers it ends with are
 * quieter than the words; not [live] (the whole card is a tap target), they are left out.
 */
@Composable
private fun SummaryRichText(
    text: String,
    modifier: Modifier = Modifier,
    live: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val colors = MaterialTheme.colorScheme
    val styled = remember(text, live, colors.primary, colors.onSurface, colors.surfaceVariant, colors.onSurfaceVariant) {
        val end = summarySourceStart(text)
        buildAnnotatedString {
            append(boardMarkdown(text.substring(0, end), colors.primary, colors.onSurface, colors.surfaceVariant, links = live))
            if (live && end < text.length) withStyle(SpanStyle(color = colors.onSurfaceVariant, fontSize = 0.85.em)) { append(text.substring(end)) }
        }
    }
    OrbitStyledText(styled, modifier, style, color, maxLines, selectable = live)
}
