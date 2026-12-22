package com.ai.assistance.operit.ui.features.websession.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserFindState
import com.ai.assistance.operit.ui.features.orbit.orbitIcon

/** Stands in the address bar's place while the user looks for text in the page. */
@Composable
internal fun WebSessionFindBar(
    find: BrowserFindState,
    onQueryChange: (String) -> Unit,
    onNext: (forward: Boolean) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // The field keeps its own text, so fast typing never waits for the page's state to come round.
    var text by remember(find.sessionId, find.url) { mutableStateOf(find.query) }
    // Asked again once the window can take focus, as the address bar does.
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused) {
        if (windowFocused && text.isEmpty()) {
            runCatching { focusRequester.requestFocus() }
            keyboard?.show()
        }
    }
    val found = (find.total ?: 0) > 0
    Surface(modifier = modifier.fillMaxWidth(), color = colors.surface) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = colors.surfaceContainerHigh,
                    modifier = Modifier.weight(1f).height(44.dp),
                ) {
                    Row(
                        Modifier.fillMaxHeight().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val label = stringResource(R.string.web_session_find)
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (text.isEmpty()) {
                                Text(label, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, maxLines = 1)
                            }
                            BasicTextField(
                                value = text,
                                onValueChange = {
                                    if (it != text) {
                                        text = it
                                        onQueryChange(it)
                                    }
                                },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                                cursorBrush = SolidColor(colors.primary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = {
                                    keyboard?.hide()
                                    if (found) onNext(true)
                                }),
                                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester)
                                    .semantics { contentDescription = label },
                            )
                        }
                        find.total?.takeIf { text.isNotEmpty() }?.let { total ->
                            Text(
                                if (total == 0) stringResource(R.string.web_session_find_none) else "${find.current}/$total",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (total == 0) colors.error else colors.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                }
                FindButton("chevron-up", stringResource(R.string.web_session_find_previous), found) {
                    keyboard?.hide()
                    onNext(false)
                }
                FindButton("chevron-down", stringResource(R.string.web_session_find_next), found) {
                    keyboard?.hide()
                    onNext(true)
                }
                FindButton("x", stringResource(R.string.web_session_find_close), true) {
                    keyboard?.hide()
                    onClose()
                }
            }
            // Where the address bar shows loading: the page below keeps its place.
            Spacer(Modifier.height(2.dp))
        }
    }
}

@Composable
private fun FindButton(icon: String, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(44.dp)) {
        Icon(orbitIcon(icon), contentDescription = label, modifier = Modifier.size(22.dp))
    }
}
