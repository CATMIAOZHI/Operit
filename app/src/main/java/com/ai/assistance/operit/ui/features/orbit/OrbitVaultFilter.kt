package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitPasskeyGrants
import com.ai.assistance.operit.features.orbit.OrbitVault
import kotlinx.coroutines.delay

/**
 * What a vault page can be narrowed to. [tab] is the page that offers it (null: every page), only
 * while some entry matches unless [always]. Labels may name Orbit.
 */
internal enum class VaultFilter(
    val tab: VaultTab?,
    val label: Int,
    val always: Boolean = false,
    val matches: (OrbitVault.Entry) -> Boolean,
) {
    ALL(null, R.string.orbit_vault_filter_all, always = true, matches = { true }),

    WEBSITE(VaultTab.PASSWORDS, R.string.orbit_vault_filter_website, matches = { it.kind == OrbitVault.LOGIN && it.appPackage.isEmpty() }),
    APP(VaultTab.PASSWORDS, R.string.orbit_vault_filter_app, matches = { it.appPackage.isNotEmpty() }),
    PASSKEY(VaultTab.PASSWORDS, R.string.orbit_vault_passkey, matches = { it.kind == OrbitVault.PASSKEY }),
    /** A passkey allowed for one sign-in counts as allowed while that lasts. */
    ALLOWED(VaultTab.PASSWORDS, R.string.orbit_vault_orbit_allowed, matches = { usableNow(it) }),
    NOT_ALLOWED(VaultTab.PASSWORDS, R.string.orbit_vault_needs_permission, matches = { !usableNow(it) }),
    PASSWORD_TERMINAL(VaultTab.PASSWORDS, R.string.orbit_vault_filter_terminal, matches = { it.envName.isNotEmpty() }),

    TOTP_ALLOWED(VaultTab.TOTP, R.string.orbit_vault_orbit_allowed, matches = { OrbitVault.usableByOrbit(it) }),
    TOTP_NOT_ALLOWED(VaultTab.TOTP, R.string.orbit_vault_needs_permission, matches = { !OrbitVault.usableByOrbit(it) }),
    PINNED(VaultTab.TOTP, R.string.orbit_totp_pinned, matches = { it.pinned }),
    LINKED(VaultTab.TOTP, R.string.orbit_vault_filter_linked, matches = { it.apiHosts.isNotEmpty() }),
    NOT_LINKED(VaultTab.TOTP, R.string.orbit_vault_filter_not_linked, matches = { it.apiHosts.isEmpty() }),

    TERMINAL(VaultTab.KEYS, R.string.orbit_vault_filter_terminal, always = true, matches = { it.envName.isNotEmpty() }),
    NO_TERMINAL(VaultTab.KEYS, R.string.orbit_vault_filter_no_terminal, always = true, matches = { it.envName.isEmpty() }),
    PACKAGE(VaultTab.KEYS, R.string.orbit_vault_filter_package, matches = { it.packageName.isNotEmpty() }),
    OAUTH(VaultTab.KEYS, R.string.orbit_oauth_login, matches = { it.kind == OrbitVault.OAUTH });

    companion object {
        /** The filters [tab] offers for [all] its entries. */
        fun offered(tab: VaultTab, all: List<OrbitVault.Entry>): List<VaultFilter> =
            entries.filter { (it.tab == null || it.tab == tab) && (it.always || all.any(it.matches)) }
    }
}

private fun usableNow(entry: OrbitVault.Entry) = OrbitVault.usableByOrbit(entry) || OrbitPasskeyGrants.openOnce(entry) > 0

/** Changes when a passkey's yes for one sign-in is given, used or runs out: what shows it is worked out again. */
@Composable
internal fun rememberPasskeyGrants(): Int {
    val version by OrbitPasskeyGrants.version.collectAsState()
    LaunchedEffect(version) {
        OrbitPasskeyGrants.untilNextEnd()?.let {
            delay(it)
            OrbitPasskeyGrants.dropEnded()
        }
    }
    return version
}

/**
 * A vault page's search box with the filter button beside it, and below them the filter that is on.
 * [found] is what the search finds, [shown] how many of those the filter leaves.
 */
@Composable
internal fun VaultSearchRow(
    query: String,
    onQuery: (String) -> Unit,
    hint: String,
    orbitName: String,
    found: List<OrbitVault.Entry>,
    filters: List<VaultFilter>,
    filter: VaultFilter,
    shown: Int,
    onFilter: (VaultFilter) -> Unit,
) {
    Column(Modifier.padding(bottom = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OrbitSearchField(query, onChange = onQuery, hint, Modifier.weight(1f))
            Spacer(Modifier.width(10.dp))
            FilterButton(orbitName, found, filters, filter, onFilter)
        }
        if (filter != VaultFilter.ALL) FilterTag(stringResource(filter.label, orbitName), shown) { onFilter(VaultFilter.ALL) }
    }
}

/** A menu of [filters] with how many of [found] each shows. Coloured while one is on. */
@Composable
private fun FilterButton(
    orbitName: String,
    found: List<OrbitVault.Entry>,
    filters: List<VaultFilter>,
    selected: VaultFilter,
    onSelect: (VaultFilter) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val on = selected != VaultFilter.ALL
    val grants = rememberPasskeyGrants()
    var open by remember { mutableStateOf(false) }
    Box {
        Surface(
            onClick = { open = true },
            shape = CircleShape,
            color = if (on) colors.primary else colors.surfaceContainerHigh,
            contentColor = if (on) colors.onPrimary else colors.onSurfaceVariant,
            modifier = Modifier.size(48.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(orbitIcon("list-filter"),
                    stringResource(R.string.orbit_vault_filter_current, stringResource(selected.label, orbitName)), Modifier.size(20.dp))
            }
        }
        OrbitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            filters.forEach { option ->
                val count = remember(found, option, grants) { found.count(option.matches) }
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(option.label, orbitName), Modifier.weight(1f, fill = false))
                            Spacer(Modifier.width(8.dp))
                            Text(count.toString(), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    },
                    trailingIcon = {
                        if (option == selected) Icon(orbitIcon("check"), null, Modifier.size(18.dp), tint = colors.primary)
                    },
                    onClick = { open = false; onSelect(option) },
                    modifier = Modifier.semantics { this.selected = option == selected },
                )
            }
        }
    }
}

/** The filter that is on and how many entries it leaves; a tap takes it off. */
@Composable
private fun FilterTag(label: String, count: Int, onClear: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.padding(top = 4.dp).heightIn(min = 48.dp).clip(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.orbit_vault_filter_clear), onClick = onClear),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.clip(RoundedCornerShape(50)).background(colors.primary.copy(alpha = 0.12f))
                .padding(start = 14.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("$label · $count", Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
            Spacer(Modifier.width(6.dp))
            Icon(orbitIcon("x"), contentDescription = null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
        }
    }
}
