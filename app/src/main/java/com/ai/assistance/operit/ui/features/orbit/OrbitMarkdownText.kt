package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import com.ai.assistance.operit.R
import kotlinx.coroutines.launch

/**
 * Text Orbit wrote (a goal's plan, a task's steps, a run's result, a note), with its Markdown
 * shown as styling, the same way as feed posts. It stays one piece of text, so it can be selected
 * and read aloud as before. Links ask before leaving for the browser; with [links] off they show
 * as colored words, for text whose whole card is already a tap target.
 */
@Composable
internal fun OrbitMarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    selectable: Boolean = true,
    links: Boolean = true,
    onTextLayout: (TextLayoutResult) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val styled = remember(text, links, colors.primary, colors.onSurface, colors.surfaceVariant) {
        boardMarkdown(text, colors.primary, colors.onSurface, colors.surfaceVariant, links = links)
    }
    OrbitStyledText(styled, modifier, style, color, maxLines, selectable, onTextLayout)
}

/** Styled text whose links ask before leaving for the browser; [OrbitMarkdownText] builds one from Markdown. */
@Composable
internal fun OrbitStyledText(
    styled: AnnotatedString,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    selectable: Boolean = true,
    onTextLayout: (TextLayoutResult) -> Unit = {},
) {
    var pendingLink by remember { mutableStateOf<String?>(null) }
    val systemUriHandler = LocalUriHandler.current
    val askingUriHandler = remember {
        object : UriHandler {
            override fun openUri(uri: String) { pendingLink = uri }
        }
    }
    CompositionLocalProvider(LocalUriHandler provides askingUriHandler) {
        if (selectable) SelectionContainer {
            Text(styled, modifier, color = color, style = style, maxLines = maxLines,
                overflow = TextOverflow.Ellipsis, onTextLayout = onTextLayout)
        } else {
            Text(styled, modifier, color = color, style = style, maxLines = maxLines,
                overflow = TextOverflow.Ellipsis, onTextLayout = onTextLayout)
        }
    }
    pendingLink?.let { link ->
        OrbitConfirmDialog(
            title = stringResource(R.string.orbit_link_confirm_title),
            message = stringResource(R.string.orbit_link_confirm_message, link),
            confirmLabel = stringResource(R.string.orbit_link_confirm_open),
            onConfirm = {
                pendingLink = null
                runCatching { systemUriHandler.openUri(link) }
            },
            onDismiss = { pendingLink = null },
        )
    }
}

/**
 * Like [OrbitMarkdownText], for a text that may be long: it shows its first [collapsedLines] lines
 * with "Expand" below when there is more; tapping the cut-off text opens it too, so until then its
 * links and selection wait. [key] names the text (a task, a run), so a new text starts folded.
 * Folding brings the text's top back into view first, so a long text read to its end does not
 * leave the page scrolled past it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun OrbitExpandableMarkdown(
    text: String,
    key: String,
    collapsedLines: Int,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = Color.Unspecified,
) = androidx.compose.runtime.key(key) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    // Measured on every folded layout, so a new width or font size is taken into account.
    var cutOff by remember(text, collapsedLines) { mutableStateOf(false) }
    var width by remember { mutableIntStateOf(0) }
    val requester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val expandLabel = stringResource(R.string.common_expand)
    val folded = !expanded && cutOff
    Column(modifier.bringIntoViewRequester(requester).onSizeChanged { width = it.width }) {
        OrbitMarkdownText(
            text,
            Modifier.fillMaxWidth().then(
                if (folded) Modifier.clickable(onClickLabel = expandLabel) { expanded = true } else Modifier,
            ),
            style = style, color = color,
            maxLines = if (expanded) Int.MAX_VALUE else collapsedLines,
            selectable = !folded, links = !folded,
            onTextLayout = { if (!expanded) cutOff = it.hasVisualOverflow },
        )
        if (expanded || cutOff) TextButton(onClick = {
            if (!expanded) expanded = true
            else scope.launch {
                runCatching { requester.bringIntoView(Rect(0f, 0f, width.toFloat(), 1f)) }
                expanded = false
            }
        }) {
            Text(if (expanded) stringResource(R.string.common_collapse) else expandLabel)
        }
    }
}
