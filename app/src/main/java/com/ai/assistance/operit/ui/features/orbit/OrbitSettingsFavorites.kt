package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitSettings
import com.ai.assistance.operit.ui.features.settings.components.SettingsIconBadge
import com.ai.assistance.operit.ui.features.settings.components.SettingsSectionTitle

/** A settings row that opens a page; [key] is what "Frequently used" stores. */
internal class OrbitSettingsLink(
    val key: String,
    val title: Int,
    val icon: String,
    val onClick: () -> Unit,
    val trailing: (@Composable () -> Unit)? = null,
    val subtitle: String? = null,
)

/** The "Frequently used" group title, with its edit button. */
@Composable
internal fun OrbitFavoritesTitle(onEdit: () -> Unit) {
    Row(verticalAlignment = Alignment.Top) {
        SettingsSectionTitle(
            text = stringResource(R.string.orbit_section_favorites),
            icon = orbitIcon("star"),
            modifier = Modifier.weight(1f),
        )
        Text(
            stringResource(R.string.orbit_favorites_edit),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onEdit)
                .padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

/**
 * Picks what "Frequently used" holds, up to [max] rows (the menu's shortcuts use it too). A checked
 * row is repeated at the top and stays in its own group; rows are added at the end, in the order checked.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitFavoritesSheet(
    links: List<OrbitSettingsLink>,
    favorites: List<String>,
    onChange: (List<String>) -> Unit,
    onDismiss: () -> Unit,
    title: Int = R.string.orbit_favorites_sheet_title,
    /** Takes the count chosen and [max]. */
    hint: Int = R.string.orbit_favorites_sheet_hint,
    max: Int = OrbitSettings.MAX_FAVORITE_SETTINGS,
    defaults: List<String> = OrbitSettings.DEFAULT_FAVORITE_SETTINGS,
) {
    OrbitModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        LazyColumn(
            Modifier.fillMaxWidth().fillMaxHeight(0.85f).navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        ) {
            item(key = "header") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(title),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f),
                    )
                    if (favorites != defaults) {
                        TextButton(onClick = { onChange(defaults) }) {
                            Text(stringResource(R.string.orbit_favorites_reset))
                        }
                    }
                }
                Text(
                    stringResource(hint, favorites.size, max),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 8.dp),
                )
            }
            items(links, key = { it.key }) { link ->
                val checked = link.key in favorites
                // Once [max] are chosen, the others wait until one is taken off.
                val enabled = checked || favorites.size < max
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .toggleable(value = checked, enabled = enabled, role = Role.Checkbox) {
                            onChange(if (checked) favorites - link.key else favorites + link.key)
                        }
                        .alpha(if (enabled) 1f else 0.4f)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsIconBadge(icon = orbitIcon(link.icon), size = 36)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        stringResource(link.title),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                    // The row takes the tap; the box only shows the state.
                    Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                }
            }
        }
    }
}
