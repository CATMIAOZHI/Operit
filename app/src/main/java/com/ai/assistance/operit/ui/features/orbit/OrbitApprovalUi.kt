package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitApprovalActions
import com.ai.assistance.operit.features.orbit.OrbitApprovals
import com.ai.assistance.operit.features.orbit.OrbitMailDesk
import com.ai.assistance.operit.features.orbit.OrbitNavigation
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** Icon of an approval or a vault save in the chat and the list. */
internal fun approvalIcon(a: OrbitApprovals.Approval?): String = when {
    a == null -> "shield-question"
    a.kind == OrbitApprovals.VAULT_SAVED -> "lock-keyhole"
    a.kind == OrbitApprovals.PERMISSION -> if (a.state == OrbitApprovals.APPROVED) "shield-check" else "bell-off"
    a.state == OrbitApprovals.APPROVED -> "shield-check"
    a.state == OrbitApprovals.DENIED -> "shield-x"
    a.state == OrbitApprovals.TAKEN || a.state == OrbitApprovals.TAKING -> "file-pen-line"
    OrbitApprovalActions.type(a.action) == OrbitApprovalActions.IMPORT_PACKAGES -> "package-plus"
    OrbitApprovalActions.type(a.action) == OrbitApprovalActions.TOGGLE_PACKAGES -> "package"
    OrbitApprovalActions.type(a.action) == OrbitApprovalActions.CREATE_MODEL -> "cpu"
    OrbitApprovalActions.type(a.action) == OrbitApprovalActions.USE_MODEL -> "cpu"
    OrbitApprovalActions.type(a.action) == OrbitApprovalActions.INSTALL_COMPONENTS -> "download"
    OrbitApprovalActions.type(a.action) == OrbitApprovalActions.CHANGE_SETTINGS -> "settings"
    OrbitApprovalActions.type(a.action) == OrbitApprovalActions.UPDATE_MODEL_KEY -> "key-round"
    OrbitApprovalActions.type(a.action) == OrbitApprovalActions.VOICE_PROFILE -> "volume-2"
    OrbitApprovalActions.type(a.action) == OrbitApprovalActions.WEIXIN_DISCONNECT -> "message-circle"
    else -> "shield-question"
}

@Composable
internal fun approvalStateText(a: OrbitApprovals.Approval): String = stringResource(when {
    a.kind == OrbitApprovals.VAULT_SAVED ->
        when (a.detail) {
            com.ai.assistance.operit.features.orbit.OrbitVault.LOGIN -> R.string.orbit_approval_vault_login
            com.ai.assistance.operit.features.orbit.OrbitVault.TOTP -> R.string.orbit_approval_vault_totp
            else -> R.string.orbit_approval_vault_key
        }
    a.kind == OrbitApprovals.PERMISSION ->
        if (a.state == OrbitApprovals.APPROVED) R.string.orbit_approval_state_permission_on
        else R.string.orbit_approval_state_permission_off
    a.state == OrbitApprovals.APPROVED -> R.string.orbit_approval_state_approved
    a.state == OrbitApprovals.DENIED -> R.string.orbit_approval_state_denied
    a.state == OrbitApprovals.TAKEN || a.state == OrbitApprovals.TAKING -> R.string.orbit_approval_state_taken
    else -> R.string.orbit_approval_state_pending
})

/** The Orbit an approval belongs to, read from the settings; null while loading or once deleted. */
@Composable
private fun rememberOrbit(orbitId: String): OrbitProfile? {
    val context = LocalContext.current
    val flow = remember(orbitId) {
        OrbitPreferences.getInstance(context).settingsFlow.map { s -> s.orbits.firstOrNull { it.id == orbitId } }
    }
    return flow.collectAsState(initial = null).value
}

/**
 * An approval request in the chat: what Orbit wants to do, and approve / decline while it waits.
 * Once answered it shows the answer; the same request is in the approval list.
 */
@Composable
internal fun OrbitApprovalCard(card: JSONObject) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val orbitId = card.optString("orbit_id")
    val id = card.optString("approval_id")
    if (orbitId.isBlank() || id.isBlank()) return
    val version by OrbitApprovals.version.collectAsState()
    // Starts from the last known state, so a card scrolled back into view keeps its height;
    // "gone" only shows once the list was really read.
    val known = remember(orbitId, id) { OrbitApprovals.cached(orbitId, id) }
    val lookup by produceState<Pair<Boolean, OrbitApprovals.Approval?>>((known != null) to known, orbitId, id, version) {
        value = true to runCatching { OrbitApprovals.find(context, orbitId, id) }.getOrNull()
    }
    val approval = lookup.second
    val loading = !lookup.first
    val orbit = rememberOrbit(orbitId)
    var sheet by remember { mutableStateOf<Boolean?>(null) } // null: closed; true: approve; false: decline
    var busy by remember { mutableStateOf(false) }
    // The request a fingerprint check was started for, if one is showing.
    var checkingId by remember(orbitId, id) { mutableStateOf<String?>(null) }
    // Which button started that check: "always allow" rather than "allow once".
    var checkingAlways by remember(orbitId, id) { mutableStateOf(false) }
    var cut by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val a = approval
    val title = a?.title ?: card.optString("title")
    val detail = a?.let { detailForUser(orbit, it) } ?: if (loading) card.optString("detail") else ""
    // While the list is read the card is laid out as a waiting request, which it nearly always is.
    val waiting = a?.pending ?: loading
    // A sending tool's call, a hook loading keys or a passkey: allow once, or always allow.
    val offersAlways = a?.let { OrbitApprovals.offersAlways(it.action) } == true
    Column(
        Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp))
            .orbitCardGestures(onClick = { if (a != null) sheet = true })
            .padding(vertical = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(14.dp), color = colors.surface, modifier = Modifier.size(52.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(orbitIcon(approvalIcon(a)), null, Modifier.size(26.dp),
                        tint = if (a?.state == OrbitApprovals.DENIED && a.kind != OrbitApprovals.PERMISSION) colors.error
                        else colors.onSurface)
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    when {
                        a != null -> approvalStateText(a)
                        lookup.first -> stringResource(R.string.orbit_approval_card_gone)
                        else -> ""
                    },
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1,
                )
            }
        }
        if (detail.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(detail, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis,
                onTextLayout = { cut = it.hasVisualOverflow })
        }
        if (waiting) {
            val ready = a != null && orbit != null && !busy
            fun send(target: OrbitApprovals.Approval, owner: OrbitProfile, always: Boolean) {
                busy = true
                scope.launch {
                    val result = runCatching { OrbitApprovals.decide(context, owner, target.id, true, "", always = always) }
                    busy = false
                    when {
                        result.isFailure -> approvalFailed(context, result.exceptionOrNull())
                        result.getOrNull() == null -> Toast.makeText(context, R.string.orbit_approval_already, Toast.LENGTH_SHORT).show()
                        // The app just did something for Orbit: show what came of it.
                        target.action.isNotEmpty() -> sheet = true
                    }
                }
            }
            // The fingerprint answer counts only for the card that asked, still showing the same request.
            val deviceCheck = rememberOrbitDeviceCheck { ok ->
                val wanted = checkingId
                checkingId = null
                busy = false
                val target = a
                val owner = orbit
                if (ok && wanted != null && target != null && owner != null && target.id == wanted) {
                    send(target, owner, always = checkingAlways)
                }
            }
            fun approve(always: Boolean) {
                // A second tap before the buttons turn off does nothing.
                if (busy || checkingId != null) return
                val target = a ?: return
                val owner = orbit ?: return
                // Part of the request is hidden, or a key is to be typed: that is done in the sheet.
                if (cut || OrbitApprovalActions.needsSecret(target.action) ||
                    OrbitApprovalActions.picksModels(target.action)) { sheet = true; return }
                // Letting Orbit use the user's own password: only they can say yes, with their fingerprint or screen lock.
                if (OrbitApprovalActions.needsDeviceCheck(target.action)) {
                    if (!com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)) {
                        Toast.makeText(context, R.string.orbit_vault_orbit_allowed_lock_needed, Toast.LENGTH_LONG).show()
                    } else {
                        checkingId = target.id
                        checkingAlways = always
                        busy = true
                        deviceCheck(target.title)
                    }
                    return
                }
                send(target, owner, always)
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    onClick = { sheet = false },
                    enabled = ready,
                    shape = RoundedCornerShape(50),
                    color = colors.surface,
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                ) {
                    Box(CARD_BUTTON_PADDING, contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.orbit_approval_deny), style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center)
                    }
                }
                Surface(
                    onClick = { approve(always = false) },
                    enabled = ready,
                    shape = RoundedCornerShape(50),
                    color = colors.primary,
                    contentColor = colors.onPrimary,
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                ) {
                    Box(CARD_BUTTON_PADDING, contentAlignment = Alignment.Center) {
                        Text(stringResource(if (offersAlways) R.string.orbit_approval_allow_once else R.string.orbit_approval_approve),
                            style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    }
                }
            }
            if (offersAlways) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    onClick = { approve(always = true) },
                    enabled = ready,
                    shape = RoundedCornerShape(50),
                    color = colors.surface,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                ) {
                    Box(CARD_BUTTON_PADDING, contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.orbit_approval_allow_always), style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center)
                    }
                }
            }
            if (a != null && OrbitMailDesk.isSend(a.action)) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    onClick = {
                        val owner = orbit
                        if (owner != null && !busy) {
                            busy = true
                            scope.launch { try { takeMail(context, owner, a) } finally { busy = false } }
                        }
                    },
                    enabled = ready,
                    shape = RoundedCornerShape(50),
                    color = colors.surface,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                ) {
                    Box(CARD_BUTTON_PADDING, contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.orbit_mail_take_over), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    }
                }
            }
        } else {
            // Answered: the same height as the two buttons, so the card does not shrink once read.
            Spacer(Modifier.height(14.dp))
            Surface(
                onClick = { if (a != null) sheet = true },
                enabled = a != null && orbit != null,
                shape = RoundedCornerShape(50),
                color = colors.surface,
                modifier = Modifier.fillMaxWidth().height(46.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.orbit_approval_view), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
    val open = sheet
    if (open != null && a != null && orbit != null) {
        OrbitApprovalSheet(orbit, a, startDeclining = open == false, onDismiss = { sheet = null })
    }
}

/**
 * One approval in full. While it waits: approve, or decline with an optional reason that Orbit
 * gets with the answer. Once answered, or for a vault save, it only shows what happened.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitApprovalSheet(
    orbit: OrbitProfile,
    approval: OrbitApprovals.Approval,
    startDeclining: Boolean = false,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var note by remember(approval.id) { mutableStateOf("") }
    var declining by remember(approval.id) { mutableStateOf(startDeclining) }
    var busy by remember(approval.id) { mutableStateOf(false) }
    // A model's API key, typed here and handed straight to the app's model settings.
    val needsKey = approval.pending && OrbitApprovalActions.needsSecret(approval.action)
    var key by remember(approval.id) { mutableStateOf("") }
    var keyVisible by remember(approval.id) { mutableStateOf(false) }
    // A new model configuration: the user ticks the models from the provider's own list.
    val modelRequest = remember(approval.id) {
        if (approval.pending) OrbitApprovalActions.modelRequestOf(approval.action) else null
    }
    var modelList by remember(approval.id) { mutableStateOf<ModelListState>(ModelListState.Idle) }
    var picked by remember(approval.id) { mutableStateOf(modelRequest?.models.orEmpty().toSet()) }
    // Each fetch is numbered; a result that arrives after the key changed is dropped.
    val fetchRun = remember(approval.id) { intArrayOf(0) }
    // A dropped fetch is cancelled; a new one waits until it has really ended (at most the 30 s network limit).
    var fetchJob by remember(approval.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var fetchEnding by remember(approval.id) { mutableStateOf(false) }
    fun fetchModels() {
        val m = modelRequest ?: return
        if (modelList == ModelListState.Loading || fetchEnding) return
        modelList = ModelListState.Loading
        val run = ++fetchRun[0]
        fetchJob = scope.launch {
            val result = runCatching { OrbitApprovalActions.fetchModels(context, m.provider, m.endpoint, if (needsKey) key else "") }
            if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) return@launch
            if (run != fetchRun[0]) return@launch
            modelList = result.fold({ ModelListState.Loaded(it) }, { ModelListState.Failed })
        }
    }
    androidx.compose.runtime.LaunchedEffect(approval.id) {
        // Nothing to type first (a local server): fetch the list straight away.
        if (modelRequest != null && !needsKey) fetchModels()
    }
    if (needsKey) SecureWindow()
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = remember(approval.id) {
            { value: androidx.compose.material3.SheetValue -> value != androidx.compose.material3.SheetValue.Hidden || !busy }
        },
    )
    fun close() {
        scope.launch {
            runCatching { sheetState.hide() }
            onDismiss()
        }
    }
    val offersAlways = remember(approval.id, approval.action) { OrbitApprovals.offersAlways(approval.action) }
    fun send(approve: Boolean, always: Boolean) {
        busy = true
        scope.launch {
            val result = runCatching {
                OrbitApprovals.decide(context, orbit, approval.id, approve, note,
                    secret = if (approve && needsKey) key else null,
                    models = if (approve && modelRequest != null) picked.toList() else null,
                    always = always)
            }
            busy = false
            if (result.isFailure) {
                if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) return@launch
                // Nothing was saved: keep the sheet and what the user wrote, so they can try again.
                approvalFailed(context, result.exceptionOrNull())
                return@launch
            }
            key = ""
            val decided = result.getOrNull()
            if (decided == null) Toast.makeText(context, R.string.orbit_approval_already, Toast.LENGTH_SHORT).show()
            // When the app carried something out, stay open so the result can be read here.
            if (decided == null || !approve || approval.action.isEmpty()) close()
        }
    }
    var checking by remember(approval.id) { mutableStateOf(false) }
    // Which button started that check: "always allow" rather than "allow once".
    var checkingAlways by remember(approval.id) { mutableStateOf(false) }
    // The fingerprint answer counts only for this request, asked from this sheet.
    val deviceCheck = rememberOrbitDeviceCheck { ok ->
        val asked = checking
        checking = false
        busy = false
        if (ok && asked) send(approve = true, always = checkingAlways)
    }
    fun answer(approve: Boolean, always: Boolean = false) {
        // Letting Orbit use the user's own password: only they can say yes, with their fingerprint or screen lock.
        if (approve && OrbitApprovalActions.needsDeviceCheck(approval.action)) {
            if (!com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)) {
                Toast.makeText(context, R.string.orbit_vault_orbit_allowed_lock_needed, Toast.LENGTH_LONG).show()
            } else if (!checking) {
                checking = true
                checkingAlways = always
                busy = true
                deviceCheck(approval.title)
            }
            return
        }
        send(approve, always)
    }
    OrbitModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        dismissEnabled = !busy,
        sheetState = sheetState,
        containerColor = colors.surfaceContainerHigh,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding()
                .padding(horizontal = 24.dp).padding(bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(shape = RoundedCornerShape(18.dp), color = colors.surface, shadowElevation = 1.dp, modifier = Modifier.size(64.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(orbitIcon(approvalIcon(approval)), null, Modifier.size(30.dp),
                        tint = if (approval.state == OrbitApprovals.DENIED && approval.kind != OrbitApprovals.PERMISSION)
                            colors.error else colors.onSurface)
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                if (approval.kind == OrbitApprovals.VAULT_SAVED) stringResource(R.string.orbit_approval_vault_title)
                else approval.title,
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                if (approval.pending) stringResource(R.string.orbit_approval_sheet_asks, orbit.name.ifBlank { stringResource(R.string.nav_orbit) })
                else approvalStateText(approval) + " · " +
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(approval.decidedAt.takeIf { it > 0 } ?: approval.createdAt)),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))
            Surface(shape = RoundedCornerShape(22.dp), color = colors.surface, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                    Text(
                        stringResource(if (approval.kind == OrbitApprovals.VAULT_SAVED) R.string.orbit_approval_vault_site
                            else R.string.orbit_approval_what),
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (approval.kind == OrbitApprovals.VAULT_SAVED) approval.title else detailForUser(orbit, approval),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
            if (!approval.pending && approval.note.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                Surface(shape = RoundedCornerShape(22.dp), color = colors.surface, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                        Text(stringResource(R.string.orbit_approval_your_note), style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        Text(approval.note, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
            if (!approval.pending && approval.result.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                Surface(shape = RoundedCornerShape(22.dp), color = colors.surface, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                        Text(stringResource(R.string.orbit_approval_result), style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        Text(approval.result, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
            if (needsKey && !declining) {
                Spacer(Modifier.height(12.dp))
                Surface(shape = RoundedCornerShape(22.dp), color = colors.surface, modifier = Modifier.fillMaxWidth()) {
                    TextField(
                        key, {
                            if (it.length <= 4000 && it != key) {
                                key = it
                                // Another key may be another account: drop the old list and any fetch still running.
                                if (modelList != ModelListState.Idle) {
                                    fetchRun[0]++
                                    fetchJob?.takeIf { it.isActive }?.let { job ->
                                        fetchEnding = true
                                        job.invokeOnCompletion { fetchEnding = false }
                                        job.cancel()
                                    }
                                    modelList = ModelListState.Idle
                                    picked = modelRequest?.models.orEmpty().toSet()
                                }
                            }
                        }, singleLine = true, enabled = !busy,
                        label = { Text(stringResource(R.string.orbit_vault_api_key)) },
                        visualTransformation = if (keyVisible) androidx.compose.ui.text.input.VisualTransformation.None
                            else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Password, autoCorrect = false),
                        trailingIcon = {
                            androidx.compose.material3.IconButton(onClick = { keyVisible = !keyVisible }) {
                                Icon(orbitIcon(if (keyVisible) "eye-off" else "eye"),
                                    stringResource(if (keyVisible) R.string.orbit_vault_hide else R.string.orbit_vault_show))
                            }
                        },
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                            disabledContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent,
                        ),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.Top) {
                    Icon(orbitIcon("shield-check"), null, Modifier.size(16.dp).padding(top = 2.dp), tint = colors.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(
                        if (OrbitApprovalActions.secretForVoice(approval.action)) R.string.orbit_approval_voice_key_promise
                        else R.string.orbit_approval_model_key_promise,
                        orbit.name.ifBlank { stringResource(R.string.nav_orbit) }),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            if (modelRequest != null && !declining) {
                Spacer(Modifier.height(12.dp))
                OrbitModelPicker(
                    suggested = modelRequest.models,
                    // While a dropped fetch is still ending, show it as loading so the hint does not mislead.
                    state = if (fetchEnding) ModelListState.Loading else modelList,
                    picked = picked,
                    canFetch = !needsKey || key.isNotBlank(),
                    enabled = !busy,
                    // A sign-in account has no key or address to fix; a failed list usually means signing in again.
                    failedText = if (modelRequest.provider in OrbitApprovalActions.SIGN_IN_PROVIDERS) {
                        stringResource(R.string.orbit_model_pick_failed_account, orbit.name.ifBlank { stringResource(R.string.nav_orbit) })
                    } else {
                        null
                    },
                    onFetch = ::fetchModels,
                    onToggle = { name ->
                        picked = if (name in picked) picked - name
                        else if (picked.size < OrbitApprovalActions.MAX_PICKED_MODELS) picked + name else picked
                    },
                )
            }
            if (approval.pending) {
                if (declining) {
                    Spacer(Modifier.height(12.dp))
                    Surface(shape = RoundedCornerShape(22.dp), color = colors.surface, modifier = Modifier.fillMaxWidth()) {
                        TextField(
                            note, { if (it.length <= OrbitApprovals.MAX_NOTE) note = it }, enabled = !busy,
                            placeholder = { Text(stringResource(R.string.orbit_approval_reason_hint)) },
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                disabledContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent,
                            ),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp).padding(horizontal = 4.dp),
                        )
                    }
                }
                Spacer(Modifier.height(24.dp))
                if (declining) {
                    Button(
                        onClick = { answer(false) }, enabled = !busy, shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.onError)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(stringResource(R.string.orbit_approval_deny_send), style = MaterialTheme.typography.titleMedium)
                    }
                } else {
                    Button(
                        onClick = { answer(true) },
                        enabled = !busy && (!needsKey || key.isNotBlank()) && (modelRequest == null || picked.isNotEmpty()),
                        shape = RoundedCornerShape(50),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    ) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.onPrimary)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(stringResource(if (offersAlways) R.string.orbit_approval_allow_once else R.string.orbit_approval_approve),
                            style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    }
                    if (offersAlways) {
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            onClick = { answer(true, always = true) }, enabled = !busy, shape = RoundedCornerShape(50),
                            color = colors.surface, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        ) {
                            Box(CARD_BUTTON_PADDING, contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.orbit_approval_allow_always), style = MaterialTheme.typography.titleMedium,
                                    textAlign = TextAlign.Center)
                            }
                        }
                    }
                    if (OrbitMailDesk.isSend(approval.action)) {
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            onClick = {
                                busy = true
                                scope.launch { if (try { takeMail(context, orbit, approval) } finally { busy = false }) onDismiss() }
                            },
                            enabled = !busy, shape = RoundedCornerShape(50),
                            color = colors.surface, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        ) {
                            Box(CARD_BUTTON_PADDING, contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.orbit_mail_take_over), style = MaterialTheme.typography.titleMedium,
                                    textAlign = TextAlign.Center)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        onClick = { declining = true }, enabled = !busy, shape = RoundedCornerShape(50),
                        color = colors.surface, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    ) {
                        Box(CARD_BUTTON_PADDING, contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.orbit_approval_deny), style = MaterialTheme.typography.titleMedium,
                                color = colors.error, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            androidx.compose.material3.TextButton(
                onClick = { close() }, enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Text(stringResource(if (approval.pending) R.string.orbit_approval_later else R.string.floating_close),
                    style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            }
        }
    }
}

private val CARD_BUTTON_PADDING = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)

/** What [approval] asks, as the user reads it: a passkey's account is in full, which Orbit's own text masks. */
@Composable
private fun detailForUser(orbit: OrbitProfile?, approval: OrbitApprovals.Approval): String {
    val context = LocalContext.current
    val full by produceState<String?>(null, orbit?.id, approval.id, approval.state) {
        value = if (orbit == null) null else try {
            com.ai.assistance.operit.features.orbit.OrbitVaultAllow.detailForUser(context, orbit, approval)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
    return full ?: approval.detail
}

/**
 * The user finishes the mail of the open card [approval] themselves: it opens as a draft on the mail page. False
 * when it stayed as it was.
 */
private suspend fun takeMail(context: android.content.Context, orbit: OrbitProfile, approval: OrbitApprovals.Approval): Boolean {
    val draft = try {
        OrbitApprovals.takeOver(context, orbit, approval.id)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        com.ai.assistance.operit.util.AppLogger.w("OrbitApprovalUi", "Could not take a mail over: ${e.javaClass.simpleName}")
        Toast.makeText(context, (e as? OrbitApprovalActions.Problem)?.message ?: context.getString(R.string.orbit_mail_take_over_failed), Toast.LENGTH_LONG).show()
        return false
    }
    if (draft == null) Toast.makeText(context, R.string.orbit_approval_already, Toast.LENGTH_SHORT).show()
    else OrbitNavigation.openMail(OrbitNavigation.Mail(orbit.id, draft = draft))
    return true
}

/** Tells the user an approval failed: why and what to do when the app knows, else to try again. */
private fun approvalFailed(context: android.content.Context, error: Throwable?) {
    val reason = (error as? com.ai.assistance.operit.features.orbit.OrbitApprovalActions.Problem)?.message
    if (reason != null) Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
    else Toast.makeText(context, R.string.orbit_approval_failed, Toast.LENGTH_SHORT).show()
}
