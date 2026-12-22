package com.ai.assistance.operit.ui.features.websession.browser

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionBrowserTab

@Composable
internal fun WebSessionTabSheet(
    tabs: List<WebSessionBrowserTab>,
    canCreateTab: Boolean = true,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onNewTab: () -> Unit,
    modifier: Modifier = Modifier,
    /** Which of the two groups shows; null when there are no private tabs to switch to. */
    incognito: Boolean? = null,
    regularCount: Int = 0,
    incognitoCount: Int = 0,
    onShowIncognito: (Boolean) -> Unit = {},
) {
    WebSessionSheetScaffold(
        title = stringResource(R.string.web_session_tabs),
        modifier = modifier
    ) {
        if (incognito != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !incognito,
                    onClick = { if (incognito) onShowIncognito(false) },
                    label = { Text(stringResource(R.string.web_session_tabs_regular, regularCount)) },
                )
                FilterChip(
                    selected = incognito,
                    onClick = { if (!incognito) onShowIncognito(true) },
                    label = { Text(stringResource(R.string.web_session_tabs_incognito, incognitoCount)) },
                )
            }
        }
        if (tabs.isEmpty()) {
            WebSessionEmptyState(
                icon = Icons.Filled.Add,
                title = stringResource(R.string.web_session_no_tabs),
                message = stringResource(R.string.web_session_new_tab)
            )
        } else {
            LazyColumn(
                // Leaves room for the button below, however many tabs there are.
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(vertical = 2.dp)
            ) {
                itemsIndexed(items = tabs, key = { _, tab -> tab.sessionId }) { index, tab ->
                    WebSessionItemCard(
                        highlighted = tab.isActive,
                        onClick = { onSelectTab(tab.sessionId) }
                    ) {
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Surface(
                                modifier = Modifier.size(30.dp),
                                shape = androidx.compose.foundation.shape.CircleShape,
                                color =
                                    if (tab.isActive) {
                                        MaterialTheme.colorScheme.surface
                                    } else {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = index.plus(1).toString(),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                if (tab.isActive) {
                                    Text(
                                        text = stringResource(R.string.web_session_current_tab),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                tab.ownerLabel?.let { owner ->
                                    Text(
                                        text = stringResource(R.string.web_session_tab_owner, owner),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.tertiary,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                val blank = isBlankPage(tab.url)
                                Text(
                                    text = if (blank) stringResource(R.string.web_session_blank_tab) else tab.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium
                                )
                                if (!blank) Text(
                                    text = tab.url,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            IconButton(
                                modifier = Modifier.size(28.dp),
                                onClick = { onCloseTab(tab.sessionId) }
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.web_session_close_current_tab)
                                )
                            }
                        }
                    }
                }
            }
        }

        Surface(
            onClick = onNewTab,
            enabled = canCreateTab,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (canCreateTab) 1f else 0.38f),
            border =
                BorderStroke(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                ),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.web_session_new_tab),
                    modifier = Modifier.padding(start = 4.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}
