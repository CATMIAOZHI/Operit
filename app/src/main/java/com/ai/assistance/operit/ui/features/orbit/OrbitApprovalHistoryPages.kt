package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitApprovals
import com.ai.assistance.operit.features.orbit.OrbitVaultUsage
import kotlinx.coroutines.flow.catch

/** Every saved key Orbit's work used, most recently used first; the profile shows only the latest. */
@Composable
internal fun OrbitKeyUsePage(orbit: OrbitProfile, onBack: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val usage by remember(orbit.id) {
        OrbitVaultUsage.observe(context, orbit.id).catch { emit(emptyList()) }
    }.collectAsState(initial = null)
    HistoryList(stringResource(R.string.orbit_vault_usage_title), onBack) {
        val keys = usage
        when {
            keys == null -> loadingRow()
            keys.isEmpty() -> item(key = "empty") { EmptyHint(stringResource(R.string.orbit_profile_approvals_empty)) }
            else -> items(keys, key = { it.entryId }) { VaultUsageRow(it) }
        }
    }
}

/** Every approval that has an answer, newest first; tapping one shows it in full. */
@Composable
internal fun OrbitApprovalRecordsPage(orbit: OrbitProfile, onBack: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val approvals by remember(orbit.id) {
        OrbitApprovals.observe(context, orbit.id).catch { emit(emptyList()) }
    }.collectAsState(initial = null)
    var open by remember(orbit.id) { mutableStateOf<OrbitApprovals.Approval?>(null) }
    HistoryList(stringResource(R.string.orbit_profile_approval_records), onBack) {
        val records = approvals?.filterNot { it.pending }
        when {
            records == null -> loadingRow()
            records.isEmpty() -> item(key = "empty") { EmptyHint(stringResource(R.string.orbit_profile_approvals_empty)) }
            else -> items(records, key = { it.id }) { a -> ApprovalRecordRow(a) { open = a } }
        }
    }
    open?.let { a ->
        // The newest copy, so a change made elsewhere shows at once.
        OrbitApprovalSheet(orbit, approvals?.firstOrNull { it.id == a.id } ?: a, onDismiss = { open = null })
    }
}

/** A page that is one list under its title. [state] is given by a page whose rows come later than the list. */
@Composable
internal fun HistoryList(
    title: String,
    onBack: () -> Unit,
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        LazyColumn(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
            state = state,
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 32.dp),
        ) {
            item(key = "header") { OrbitPageHeader(title, onBack) }
            content()
        }
    }
}

internal fun LazyListScope.loadingRow() = item(key = "loading") {
    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 24.dp))
}
