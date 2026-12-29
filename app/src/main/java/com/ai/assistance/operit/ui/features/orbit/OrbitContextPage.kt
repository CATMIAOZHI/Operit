package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.data.preferences.OrbitModelPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitContextSettings
import com.ai.assistance.operit.ui.features.chat.util.formatContextK
import com.ai.assistance.operit.ui.features.chat.util.formatModelWindow
import com.ai.assistance.operit.ui.features.chat.util.parseContextK
import com.ai.assistance.operit.ui.features.settings.components.SettingsCard
import com.ai.assistance.operit.ui.features.settings.components.SettingsNavRow
import com.ai.assistance.operit.ui.features.settings.components.SettingsRowDivider
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Budgets offered as one-tap choices; any other value can still be typed. */
private val BUDGET_PRESETS = listOf(200f, 300f, 400f, 500f)

/**
 * The context budget for everything Orbit does, the size each model's chats compact at, and a
 * button to compact now. Orbit always compacts on its own.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OrbitContextPage(orbit: OrbitProfile, onBack: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val name = orbitName(orbit)
    var reload by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    val state by produceState<OrbitContextSettings.State?>(null, orbit.id, orbit.chatId, reload) {
        try {
            value = OrbitContextSettings.state(context, orbit)
            error = null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message }
    }
    val core = remember(context) { ChatRuntimeHolder.getInstance(context).getCore(ChatRuntimeSlot.MAIN) }
    val streaming by core.activeStreamingChatIds.collectAsState()
    val summarizing by core.isSummarizing.collectAsState()
    val sendSummarizing by core.isSendTriggeredSummarizing.collectAsState()
    // While compacting the button waits; afterwards a short line says how it went.
    var compactRunning by remember { mutableStateOf(false) }
    var compactResult by remember { mutableStateOf<Int?>(null) }
    val chatBusy = orbit.chatId in streaming || summarizing || sendSummarizing
    // The saved note goes away after a moment, so it never sits next to edits that are not saved.
    LaunchedEffect(saved) { if (saved) { kotlinx.coroutines.delay(2_500); saved = false } }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        OrbitPageHeader(stringResource(R.string.orbit_context_title), onBack)
        Text(stringResource(R.string.orbit_context_note, name),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val current = state
        if (current == null) {
            // Without a main model the budget has nothing to go by, but every model's threshold does.
            if (error == null) CircularProgressIndicator() else ModelThresholdsCard(orbit, onSaved = { reload++ })
            return@Column
        }
        Text(
            stringResource(R.string.orbit_context_now,
                formatModelWindow(current.capacityK), formatContextK(current.compactAtK.roundOne())),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SettingsCard(backgroundColor = settingsCardColor(false), contentPadding = PaddingValues(16.dp)) {
            var budget by remember(current.policy.windowK) { mutableStateOf("${formatContextK(current.policy.windowK)}K") }
            val budgetK = parseContextK(budget)?.takeIf { it > 0f && it <= 1_000_000f }
            OutlinedTextField(
                value = budget, onValueChange = { budget = it }, singleLine = true, enabled = !saving,
                label = { Text(stringResource(R.string.orbit_context_budget)) },
                supportingText = { Text(stringResource(R.string.chat_context_budget_hint)) },
                isError = budgetK == null,
                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BUDGET_PRESETS.forEach { preset ->
                    FilterChip(
                        selected = budgetK == preset,
                        onClick = { budget = "${formatContextK(preset)}K" },
                        label = { Text("${formatContextK(preset)}K") },
                        enabled = !saving,
                    )
                }
            }
            if (OrbitContextSettings.isDeepSeekFlash(current.modelName)) {
                Text(stringResource(R.string.orbit_context_recommend_flash, OrbitContextSettings.DEEPSEEK_FLASH_BUDGET_K),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp))
            }
            Text(stringResource(R.string.orbit_context_auto_fixed),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp))
            Spacer(Modifier.height(12.dp))
            Button(
                enabled = !saving && budgetK != null && budgetK != current.policy.windowK,
                onClick = {
                    val value = budgetK ?: return@Button
                    saving = true
                    saved = false
                    scope.launch {
                        try {
                            OrbitContextSettings.setBudget(context, orbit.id, value)
                            error = null
                            saved = true
                            reload++
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = e.message }
                        finally { saving = false }
                    }
                },
                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
            ) {
                if (saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(stringResource(R.string.save))
            }
            if (saved) {
                Text(stringResource(R.string.orbit_context_saved), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
            }
        }
        // The main model's threshold moves the line above, so that is read again.
        ModelThresholdsCard(orbit, onSaved = { reload++ })
        SettingsCard(backgroundColor = settingsCardColor(false), contentPadding = PaddingValues(16.dp)) {
            Text(stringResource(R.string.orbit_context_compact_now_note, name),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                enabled = !compactRunning && !chatBusy,
                onClick = {
                    compactRunning = true
                    compactResult = null
                    val succeeded = kotlinx.coroutines.CompletableDeferred<Unit>()
                    // Already being compacted (also in the floating window): a note says so, nothing failed.
                    val busy = kotlinx.coroutines.CompletableDeferred<Unit>()
                    core.getMessageCoordinationDelegate().manuallySummarizeConversation(
                        orbit.chatId, onBusy = { busy.complete(Unit) },
                    ) {
                        succeeded.complete(Unit)
                    }
                    scope.launch {
                        try {
                            // Wait for the compaction to start, then for it to end. Success is
                            // reported just after the busy flag drops, so give it a moment.
                            withTimeoutOrNull(5_000) {
                                while (!busy.isCompleted && !core.isSummarizing.value) kotlinx.coroutines.delay(50)
                            }
                            if (busy.isCompleted) return@launch
                            core.isSummarizing.first { !it }
                            val done = withTimeoutOrNull(2_000) { succeeded.await() } != null
                            compactResult = when {
                                done -> R.string.orbit_context_compact_done
                                busy.isCompleted -> null
                                else -> R.string.orbit_context_compact_failed
                            }
                        } finally { compactRunning = false }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
            ) {
                if (compactRunning) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.orbit_context_compacting))
                } else Text(stringResource(R.string.orbit_context_compact_now))
            }
            when {
                compactRunning -> Unit
                chatBusy -> Text(stringResource(R.string.orbit_context_busy, name),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp))
                compactResult != null -> Text(stringResource(checkNotNull(compactResult)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

/** Rows of the threshold card shown at first, and how many more each tap unfolds. */
private const val THRESHOLD_ROWS = 6
private const val THRESHOLD_MORE = 20

/**
 * Where each model's chats compact on their own: Orbit's models and those with a threshold of
 * their own in rows, any other one through the model list.
 */
@Composable
private fun ModelThresholdsCard(orbit: OrbitProfile, onSaved: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { ModelConfigManager(context) }
    // Every change of any configuration reads them all again, so that stays off the main thread.
    val read by remember(manager) {
        manager.configSummariesFlow.map { it to OrbitContextSettings.thresholds(it) }
            .distinctUntilChanged().flowOn(Dispatchers.Default)
    }.collectAsState(null)
    val models by remember(orbit.id) { OrbitModelPreferences(context).observe(orbit.id) }.collectAsState(null)
    var shown by rememberSaveable(orbit.id) { mutableIntStateOf(THRESHOLD_ROWS) }
    var picking by rememberSaveable(orbit.id) { mutableStateOf(false) }
    var editing by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    val (configs, thresholds) = read ?: return
    val main = models?.main
    val assistant = models?.assistant
    val listed = remember(thresholds, main, assistant) {
        OrbitContextSettings.listed(thresholds, listOfNotNull(main, assistant))
    }
    SettingsCard(backgroundColor = settingsCardColor(false)) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.model_compact_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.model_compact_desc), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        listed.take(shown).forEach { model ->
            val uses = listOfNotNull(
                stringResource(R.string.orbit_model_main).takeIf { model.ref == main },
                stringResource(R.string.orbit_model_assistant).takeIf { model.ref == assistant },
                model.configName,
            ).joinToString(" · ")
            SettingsNavRow(model.ref.modelName, onClick = { editing = model.key }, subtitle = uses, searchable = false,
                trailing = {
                    Text(thresholdText(model), style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                        color = if (model.setK != null) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                })
            SettingsRowDivider(inset = false)
        }
        if (listed.size > shown) {
            SettingsNavRow(stringResource(R.string.orbit_agents_more, minOf(listed.size - shown, THRESHOLD_MORE)),
                onClick = { shown += THRESHOLD_MORE },
                searchable = false, trailing = {
                    Icon(orbitIcon("chevron-down"), null, Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                })
            SettingsRowDivider(inset = false)
        }
        SettingsNavRow(stringResource(R.string.model_compact_other), onClick = { picking = true }, searchable = false)
    }
    if (picking) {
        OrbitModelPicker(
            title = stringResource(R.string.model_compact_other), summaries = configs, current = null,
            allowFollow = false, imageOnly = false, namedOnly = true, onDismiss = { picking = false },
            onSelect = { ref ->
                picking = false
                editing = thresholds.firstOrNull { it.ref == ref }?.key
            },
        )
    }
    // Closes by itself when the model is deleted meanwhile.
    editing?.let { key -> thresholds.firstOrNull { it.key == key } }?.let { model ->
        ThresholdDialog(model, onDismiss = { editing = null }) { value ->
            manager.setModelCompactAtK(model.ref.configId, model.ref.modelName, value)
            editing = null
            onSaved()
        }
    }
}

private val OrbitContextSettings.ModelThreshold.key get() = "${ref.configId}/${ref.modelName}"

@Composable
private fun thresholdText(model: OrbitContextSettings.ModelThreshold): String =
    model.setK?.let { "${formatContextK(it)}K" }
        ?: model.defaultK?.let { stringResource(R.string.model_compact_default, formatContextK(it)) }
        ?: stringResource(R.string.model_compact_auto)

/** Edits one model's threshold; left empty it goes back to the default. */
@Composable
private fun ThresholdDialog(
    model: OrbitContextSettings.ModelThreshold,
    onDismiss: () -> Unit,
    onSave: suspend (Float?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var text by rememberSaveable(model.key) { mutableStateOf(model.setK?.let(::formatContextK).orEmpty()) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val default = model.defaultK?.let(::formatContextK)
    // The field already shows "K", so a typed one is optional.
    val typed = parseContextK(text.trim().removeSuffix("K").removeSuffix("k") + "K")
    val invalid = text.isNotBlank() && typed == null
    OrbitDialog(
        onDismissRequest = onDismiss,
        title = model.ref.modelName,
        dismissEnabled = !saving,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (default != null) stringResource(R.string.model_compact_hint_default, default)
                    else stringResource(R.string.model_compact_hint_auto))
                OutlinedTextField(
                    value = text, onValueChange = { text = it; failed = false }, singleLine = true, enabled = !saving,
                    label = { Text(stringResource(R.string.model_compact_title)) },
                    placeholder = { Text(default ?: stringResource(R.string.model_compact_auto)) },
                    suffix = { Text("K") },
                    isError = invalid || failed,
                    supportingText = when {
                        invalid -> ({ Text(stringResource(R.string.model_compact_invalid)) })
                        failed -> ({ Text(stringResource(R.string.chat_context_save_failed)) })
                        else -> null
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            OrbitDialogAction(enabled = !invalid && !saving, onClick = {
                saving = true
                scope.launch {
                    try { onSave(typed) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        com.ai.assistance.operit.util.AppLogger.w("OrbitContext", "Could not save a threshold: ${e.message}")
                        failed = true
                    }
                    finally { saving = false }
                }
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            OrbitDialogAction(enabled = !saving, secondary = true, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

private fun Float.roundOne(): Float = kotlin.math.round(this * 10f) / 10f
