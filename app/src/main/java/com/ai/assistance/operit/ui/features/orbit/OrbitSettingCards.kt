package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.map
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.api.ProviderAccountManager
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.SpeechServiceProfilesPreferences
import com.ai.assistance.operit.features.orbit.OrbitChatCards
import com.ai.assistance.operit.features.orbit.OrbitDataExport
import com.ai.assistance.operit.features.orbit.OrbitVaultNotice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Orbit pages a chat card can open over the chat. */
internal enum class OrbitCardPage {
    SPEECH_SETTINGS, MODEL_CONFIG, WEIXIN, ROLE_CARDS, TOOL_ACCESS, TOOL_PERMISSIONS, ORBIT_MODELS, NOTIFICATIONS, MCP_CONFIG, CONNECTORS, PROXY,
}

/** Opens an Orbit page from a card; null where the chat cannot open pages (then the button is off). */
internal val LocalOrbitOpenPage = compositionLocalOf<((OrbitCardPage) -> Unit)?> { null }

/**
 * Opens the connectors page straight into signing in to one connector, by its catalog id, and for
 * one account when it has to be signed in to again.
 */
/** Opens a connector's sign-in: connector id, optional account label, optional stable account id, and card chat. */
internal val LocalOrbitOpenConnector = compositionLocalOf<((String, String?, String?, String?) -> Unit)?> { null }

/** A card's title row: its tile, a title and one line under it. */
@Composable
private fun CardHeading(icon: String, title: String, sub: String, minSubLines: Int = 1) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CardTile(icon)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                minLines = minSubLines, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The round button at the bottom of a card, the same as the login card's. */
@Composable
private fun CardButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(50),
        color = colors.surface,
        modifier = Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(50))
            .orbitCardGestures(onClick = onClick, enabled = enabled)
            .semantics { if (!enabled) disabled() },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(text, style = MaterialTheme.typography.titleMedium,
                color = if (enabled) Color.Unspecified else colors.onSurface.copy(alpha = 0.38f))
        }
    }
}

@Composable
private fun CardColumn(content: @Composable () -> Unit) {
    Column(Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp)).orbitCardGestures().padding(vertical = 4.dp)) {
        content()
    }
}

/** Signs in to a provider account (Claude, Grok, …); once signed in, Orbit adds its model from the chat. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitAccountLoginCard(card: JSONObject) {
    val context = LocalContext.current
    val provider = OrbitChatCards.accountProviders[card.optString("provider")] ?: return
    val orbitId = card.optString("orbit_id")
    val chatId = card.optString("chat_id")
    if (orbitId.isBlank()) return
    val label = OrbitChatCards.accountLabel(provider)
    // The account store is encrypted; opening it is kept off the main thread.
    val manager by produceState<ProviderAccountManager?>(null, provider) {
        value = withContext(Dispatchers.IO) { ProviderAccountManager.get(context.applicationContext, provider) }
    }
    // A shared picture waits for it, so it shows whether the account is signed in.
    com.ai.assistance.operit.ui.common.markdown.MarkdownSnapshotWork(manager == null)
    val signedIn = manager?.account?.collectAsState()?.value != null
    // Asked to sign in again: an old sign-in is saved but no longer works. Done once a new one is made here.
    var relogged by rememberSaveable { mutableStateOf(false) }
    val relogin = card.optBoolean("relogin") && !relogged
    val orbit = remember { OrbitPreferences.getInstance(context).settingsFlow }
        .collectAsState(initial = null).value?.orbits?.firstOrNull { it.id == orbitId }
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    val who = orbit?.let { orbitName(it) } ?: stringResource(R.string.nav_orbit)
    CardColumn {
        CardHeading("log-in", stringResource(R.string.orbit_account_card_title, label),
            when {
                relogin -> stringResource(R.string.orbit_login_card_relogin_sub)
                signedIn -> stringResource(R.string.orbit_account_card_done, who)
                else -> stringResource(R.string.orbit_account_card_sub)
            })
        if (relogin) {
            Spacer(Modifier.height(14.dp))
            CardButton(stringResource(R.string.orbit_login_card_relogin), enabled = manager != null && orbit != null) { open = true }
        } else if (!signedIn) {
            Spacer(Modifier.height(14.dp))
            CardButton(stringResource(R.string.orbit_chatgpt_card_login), enabled = manager != null && orbit != null) { open = true }
        } else {
            Spacer(Modifier.height(4.dp))
        }
    }
    val current = manager
    if (open && current != null) {
        OrbitModalBottomSheet(
            onDismissRequest = { open = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 16.dp),
            ) {
                Text(stringResource(R.string.orbit_account_card_title, label), style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(12.dp))
                com.ai.assistance.operit.ui.features.settings.components.SettingsDialogs(
                    com.ai.assistance.operit.ui.features.settings.components.SettingsDialogStyle.ORBIT,
                ) {
                    com.ai.assistance.operit.ui.features.codex.ProviderAccountSettings(provider) {
                        // Called after a sign-in or a sign-out; only a sign-in made here tells Orbit.
                        if (current.account.value != null) {
                            open = false
                            relogged = true
                            orbit?.let { OrbitVaultNotice.sendAccountLogin(context, it, chatId, label, provider.type.name) }
                        }
                        scope.launch {
                            runCatching { com.ai.assistance.operit.api.chat.EnhancedAIService.refreshAllServices(context.applicationContext) }
                        }
                    }
                }
            }
        }
    }
}

/** Links WeChat right from the chat: the QR scan opens over the chat, and Orbit hears once it is done. */
@Composable
internal fun OrbitWeixinLoginCard(card: JSONObject) {
    val context = LocalContext.current
    val orbitId = card.optString("orbit_id")
    val chatId = card.optString("chat_id")
    if (orbitId.isBlank()) return
    val orbit = remember { OrbitPreferences.getInstance(context).settingsFlow }
        .collectAsState(initial = null).value?.orbits?.firstOrNull { it.id == orbitId }
    // A shared picture waits for the link's state, so it shows whether WeChat is linked.
    var read by remember(orbitId) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(orbitId) {
        try {
            com.ai.assistance.operit.features.orbit.OrbitWeixin.refreshStatus(context.applicationContext, orbitId)
        } finally { read = true }
    }
    com.ai.assistance.operit.ui.common.markdown.MarkdownSnapshotWork(!read)
    val status = com.ai.assistance.operit.features.orbit.OrbitWeixin.status.collectAsState().value
        ?.takeIf { it.orbitId == orbitId }
    val linked = status?.connected == true && !status.loginExpired
    var open by remember { mutableStateOf(false) }
    val who = orbit?.let { orbitName(it) } ?: stringResource(R.string.nav_orbit)
    CardColumn {
        CardHeading("message-circle", stringResource(R.string.orbit_weixin_card_title),
            when {
                linked -> stringResource(R.string.orbit_weixin_card_done, who)
                status?.loginExpired == true -> stringResource(R.string.orbit_weixin_expired)
                else -> stringResource(R.string.orbit_weixin_card_sub, who)
            })
        if (!linked) {
            Spacer(Modifier.height(14.dp))
            CardButton(
                stringResource(if (status?.loginExpired == true) R.string.orbit_weixin_reconnect else R.string.orbit_weixin_connect),
                enabled = orbit != null && status != null,
            ) { open = true }
        } else {
            Spacer(Modifier.height(4.dp))
        }
    }
    val current = orbit
    if (open && current != null) {
        WeixinConnectSheet(current, onDismiss = { open = false }, onConnected = {
            OrbitVaultNotice.sendWeixinConnected(context, current, chatId)
        })
    }
}

/** Shows which voice services [orbitId] uses (its own read-aloud voice, if it has one) and opens the voice settings page. */
@Composable
internal fun OrbitSpeechSettingsCard(orbitId: String) {
    val context = LocalContext.current
    val profiles = remember { SpeechServiceProfilesPreferences(context.applicationContext) }
    // Wrapped in a list, so "not read yet" (null) differs from "none set" (a list holding null);
    // a shared picture waits for both.
    val sttRead by remember(profiles) {
        profiles.currentSttProfileOrNullFlow.map { listOf(it) }
    }.collectAsState(initial = null)
    // Read in the background: the Orbit's own voice, else the app's; shown only once it is known.
    val voice by remember(orbitId) {
        com.ai.assistance.operit.features.orbit.OrbitVoice.voiceStateFlow(context.applicationContext, orbitId)
    }.collectAsState(initial = null)
    com.ai.assistance.operit.ui.common.markdown.MarkdownSnapshotWork(sttRead == null || voice == null)
    val tts = voice?.let { it.own?.name ?: it.appVoice.ifEmpty { null } }
    val stt = sttRead?.firstOrNull()
    val openPage = LocalOrbitOpenPage.current
    CardColumn {
        CardHeading("volume-2", stringResource(R.string.orbit_speech_card_title),
            stringResource(R.string.orbit_speech_card_sub, tts ?: "…", stt?.name ?: "…"))
        Spacer(Modifier.height(14.dp))
        CardButton(stringResource(R.string.orbit_speech_card_open), enabled = openPage != null) {
            openPage?.invoke(OrbitCardPage.SPEECH_SETTINGS)
        }
    }
}

/** In the floating window, a card that needs the app's screen: one button opens Orbit there. */
@Composable
internal fun OrbitInAppCard(open: () -> Unit) {
    CardColumn {
        CardHeading("external-link", stringResource(R.string.orbit_floating_card_title),
            stringResource(R.string.orbit_floating_card_sub))
        Spacer(Modifier.height(14.dp))
        CardButton(stringResource(R.string.orbit_floating_card_open), enabled = true, onClick = open)
    }
}

/** Opens one settings page from the chat: the WeChat link, the role cards, or the model settings. */
@Composable
internal fun OrbitOpenPageCard(card: JSONObject) {
    if (card.optString("page") == OrbitChatCards.PAGE_CONNECTORS &&
        com.ai.assistance.operit.features.orbit.OrbitConnectorCatalog.byId(card.optString("connector")) != null) {
        OrbitConnectorCard(card)
        return
    }
    val openPage = LocalOrbitOpenPage.current
    data class Look(val icon: String, val title: Int, val sub: Int, val button: Int, val page: OrbitCardPage)
    val look = when (card.optString("page")) {
        OrbitChatCards.PAGE_WEIXIN -> Look("message-circle", R.string.orbit_page_card_weixin_title,
            R.string.orbit_page_card_weixin_sub, R.string.orbit_page_card_weixin_open, OrbitCardPage.WEIXIN)
        OrbitChatCards.PAGE_ROLE_CARDS -> Look("square-user", R.string.orbit_page_card_roles_title,
            R.string.orbit_page_card_roles_sub, R.string.orbit_page_card_roles_open, OrbitCardPage.ROLE_CARDS)
        OrbitChatCards.PAGE_MODEL_CONFIG -> Look("key-round", R.string.orbit_page_card_models_title,
            R.string.orbit_page_card_models_sub, R.string.orbit_page_card_models_open, OrbitCardPage.MODEL_CONFIG)
        OrbitChatCards.PAGE_TOOL_ACCESS -> Look("shield-check", R.string.orbit_page_card_access_title,
            R.string.orbit_page_card_access_sub, R.string.orbit_page_card_access_open, OrbitCardPage.TOOL_ACCESS)
        OrbitChatCards.PAGE_TOOL_PERMISSIONS -> Look("sliders-horizontal", R.string.orbit_page_card_tools_title,
            R.string.orbit_page_card_tools_sub, R.string.orbit_page_card_tools_open, OrbitCardPage.TOOL_PERMISSIONS)
        OrbitChatCards.PAGE_ORBIT_MODELS -> Look("brain", R.string.orbit_page_card_orbit_models_title,
            R.string.orbit_page_card_orbit_models_sub, R.string.orbit_page_card_orbit_models_open, OrbitCardPage.ORBIT_MODELS)
        OrbitChatCards.PAGE_NOTIFICATIONS -> Look("bell", R.string.orbit_page_card_notify_title,
            R.string.orbit_page_card_notify_sub, R.string.orbit_page_card_notify_open, OrbitCardPage.NOTIFICATIONS)
        OrbitChatCards.PAGE_MCP -> Look("server", R.string.orbit_page_card_mcp_title,
            R.string.orbit_page_card_mcp_sub, R.string.orbit_page_card_mcp_open, OrbitCardPage.MCP_CONFIG)
        OrbitChatCards.PAGE_CONNECTORS -> Look("plug", R.string.orbit_page_card_connectors_title,
            R.string.orbit_page_card_connectors_sub, R.string.orbit_page_card_connectors_open, OrbitCardPage.CONNECTORS)
        OrbitChatCards.PAGE_PROXY -> Look("globe", R.string.orbit_page_card_proxy_title,
            R.string.orbit_page_card_proxy_sub, R.string.orbit_page_card_proxy_open, OrbitCardPage.PROXY)
        else -> return
    }
    CardColumn {
        CardHeading(look.icon, stringResource(look.title), stringResource(look.sub))
        Spacer(Modifier.height(14.dp))
        CardButton(stringResource(look.button), enabled = openPage != null) { openPage?.invoke(look.page) }
    }
}

/**
 * One connector the user can connect from the chat: what it is, the accounts already connected,
 * and a button that opens its sign-in on the connectors page. A card for one account ("account")
 * that has to be signed in to again asks for that, and signs in to that account. In the floating
 * window the button opens the chat in the app instead.
 */
@Composable
internal fun OrbitConnectorCard(card: JSONObject) {
    val catalog = com.ai.assistance.operit.features.orbit.OrbitConnectorCatalog
    val connector = catalog.byId(card.optString("connector")) ?: return
    val open = LocalOrbitOpenConnector.current
    val inApp = LocalOrbitCardsInApp.current
    // The chat this card is shown in, as the Orbit chat says: Orbit hears there once the user signs in.
    val chatId = LocalOrbitMessageHost.current?.chatId.orEmpty()
    val context = LocalContext.current
    val orbitId = card.optString("orbit_id")
    val wanted = card.optString("account").trim().takeIf { it.isNotEmpty() }
    val wantedId = card.optString("account_id").trim().takeIf { it.isNotEmpty() }
    val mailVersion by com.ai.assistance.operit.features.orbit.OrbitMailAccounts.changes.collectAsState()
    val serviceVersion by com.ai.assistance.operit.features.orbit.OrbitServiceAccounts.changes.collectAsState()
    val version = mailVersion + serviceVersion
    // Starts from what was last read, so a card scrolled back into view does not change size.
    val accounts by produceState(catalog.cachedAccounts(connector, orbitId), connector.id, orbitId, version) {
        value = withContext(Dispatchers.IO) { runCatching { connector.accounts(context, orbitId) }.getOrNull() } ?: value
    }
    // Only once the accounts are read: before that the card stays neutral, so it never says a
    // sign-in has run out when it has not.
    val isReloginCard = wantedId != null || wanted != null
    val targetAccount = if (isReloginCard) {
        accounts.orEmpty().firstOrNull { a ->
            when {
                wantedId != null -> a.id == wantedId
                wanted != null -> a.email.equals(wanted, ignoreCase = true)
                else -> false
            }
        }
    } else null
    val relogin = targetAccount != null && targetAccount.needsSignIn
    val reloginGone = isReloginCard && accounts != null && targetAccount == null
    val emails = accounts.orEmpty().map { it.email }
    CardColumn {
        if (relogin) {
            CardHeading(connector.icon, stringResource(R.string.orbit_connector_card_relogin_title, connector.name),
                stringResource(R.string.orbit_connector_card_relogin_sub, targetAccount?.email ?: wanted.orEmpty()), minSubLines = 2)
        } else if (reloginGone) {
            CardHeading(connector.icon, stringResource(R.string.orbit_connector_card_relogin_title, connector.name),
                stringResource(R.string.orbit_connectors_account_removed), minSubLines = 2)
        } else {
            CardHeading(connector.icon, stringResource(R.string.orbit_connector_card_title, connector.name),
                stringResource(connector.description), minSubLines = 2)
        }
        // Always one line, so the card keeps its size while the accounts are read.
        Spacer(Modifier.height(10.dp))
        Text(
                when {
                    accounts == null || relogin || reloginGone -> ""
                    emails.isEmpty() -> stringResource(R.string.orbit_connector_card_none)
                    emails.size == 1 -> stringResource(R.string.orbit_connector_card_one, emails[0])
                    else -> stringResource(R.string.orbit_connector_card_many, emails[0], emails.size)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                minLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        Spacer(Modifier.height(14.dp))
        CardButton(
            when {
                inApp != null -> stringResource(R.string.orbit_floating_card_open)
                relogin || reloginGone -> stringResource(R.string.orbit_connector_card_relogin)
                emails.isEmpty() -> stringResource(R.string.orbit_connector_card_connect)
                else -> stringResource(R.string.orbit_connector_card_add)
            },
            enabled = inApp != null || (open != null && accounts != null && !reloginGone),
        ) {
            if (inApp != null) {
                inApp()
            } else if (relogin) {
                val targetLabel = targetAccount?.email ?: wanted
                val targetId = wantedId ?: targetAccount?.id?.takeIf { it.isNotEmpty() }
                open?.invoke(connector.id, targetLabel, targetId, chatId)
            } else if (!reloginGone) {
                open?.invoke(connector.id, null, null, chatId)
            }
        }
    }
}

/** Packs this Orbit's data into a zip after the user confirms, and opens the share sheet. */
@Composable
internal fun OrbitDataExportCard(card: JSONObject) {
    val context = LocalContext.current
    val orbitId = card.optString("orbit_id")
    val orbit = remember { OrbitPreferences.getInstance(context).settingsFlow }
        .collectAsState(initial = null).value?.orbits?.firstOrNull { it.id == orbitId && !it.deleting }
    val exporting by OrbitDataExport.running.collectAsState()
    var confirming by remember { mutableStateOf(false) }
    val name = orbit?.let { orbitName(it) } ?: stringResource(R.string.nav_orbit)
    CardColumn {
        CardHeading(if (exporting) "loader" else "archive", stringResource(R.string.orbit_export_card_title, name),
            stringResource(R.string.orbit_export_card_sub))
        Spacer(Modifier.height(14.dp))
        CardButton(stringResource(if (exporting) R.string.orbit_export_running else R.string.orbit_export_card_button),
            enabled = orbit != null && !exporting) { confirming = true }
    }
    if (confirming && orbit != null) {
        OrbitDialog(
            onDismissRequest = { confirming = false },
            title = stringResource(R.string.orbit_export_confirm_title, name),
            text = { Text(stringResource(R.string.orbit_export_confirm_message)) },
            confirmButton = {
                OrbitDialogAction(onClick = {
                    confirming = false
                    startOrbitExport(context, orbit)
                }) { Text(stringResource(R.string.orbit_export_confirm)) }
            },
            dismissButton = {
                OrbitDialogAction(onClick = { confirming = false }, secondary = true) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

/** Starts the one app-wide export; it keeps going when the card or page leaves the screen. */
internal fun startOrbitExport(context: android.content.Context, orbit: com.ai.assistance.operit.data.preferences.OrbitProfile) {
    OrbitDataExport.start(context, orbit) { zip ->
        if (zip != null) shareOrbitFile(context) { zip }
        else Toast.makeText(context.applicationContext, R.string.orbit_export_failed, Toast.LENGTH_SHORT).show()
    }
}

/**
 * The app's voice settings inside Orbit, opened from settings or the voice settings card: which
 * voice Orbit's voice messages use, then the read-aloud and voice input settings it shares with the app.
 */
@Composable
internal fun OrbitSpeechSettingsPage(orbitId: String, onBack: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    var readAloud by remember(orbitId) {
        mutableStateOf(com.ai.assistance.operit.features.orbit.OrbitVoice.usesReadAloud(context, orbitId))
    }
    val voiceState by remember(orbitId) {
        com.ai.assistance.operit.features.orbit.OrbitVoice.voiceStateFlow(context.applicationContext, orbitId)
    }.collectAsState(initial = null)
    var pickingVoice by rememberSaveable(orbitId) { mutableStateOf(false) }
    // A voice profile deleted elsewhere means the Orbit speaks with the app's voice again.
    val ownVoice = voiceState?.own
    val appVoiceName = voiceState?.appVoice.orEmpty()
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .statusBarsPadding().navigationBarsPadding()) {
        OrbitPageHeader(stringResource(R.string.orbit_speech_card_title), onBack,
            Modifier.padding(horizontal = 20.dp).padding(top = 8.dp))
        // Shown once the voices are read, so nothing is offered as picked before it really is.
        val state = voiceState
        if (pickingVoice && state != null) {
            OrbitVoicePicker(
                profiles = state.choices,
                selected = state.own?.id.orEmpty(),
                appVoiceName = state.appVoice,
                onPick = {
                    com.ai.assistance.operit.features.orbit.OrbitVoice.setOwnVoice(context, orbitId, it)
                    pickingVoice = false
                },
                onDismiss = { pickingVoice = false },
            )
        }
        // Orbit's own voice heads the read-aloud tab and scrolls with it; the rest is shared with the app.
        val ownVoiceHeader: @Composable () -> Unit = {
            Column {
                com.ai.assistance.operit.ui.features.settings.components.SettingsCard(
                    backgroundColor = com.ai.assistance.operit.ui.features.settings.components.settingsCardColor(false),
                ) {
                    com.ai.assistance.operit.ui.features.settings.components.SettingsNavRow(
                        title = stringResource(R.string.orbit_voice_own_title),
                        subtitle = when {
                            voiceState == null -> null
                            ownVoice != null -> stringResource(R.string.orbit_voice_own_custom, ownVoice.name)
                            appVoiceName.isEmpty() -> stringResource(R.string.orbit_voice_own_app)
                            else -> stringResource(R.string.orbit_voice_own_follow, appVoiceName)
                        },
                        onClick = { pickingVoice = true },
                        searchable = false,
                    )
                    com.ai.assistance.operit.ui.features.settings.components.SettingsSwitchRow(
                        // Off by default: voice messages use a cloud voice; the phone's only when the user picks it.
                        title = stringResource(R.string.orbit_voice_phone_title),
                        // Nothing about the voice until it has been read, so a missing one never flashes as fine.
                        subtitle = when {
                            !readAloud -> R.string.orbit_voice_phone_on
                            voiceState == null -> null
                            voiceState?.noAudioVoice != true -> R.string.orbit_voice_phone_off
                            // Chosen for this Orbit alone: setting up the app's voice below would not change it.
                            voiceState?.own != null -> R.string.orbit_voice_phone_missing_own
                            else -> R.string.orbit_voice_phone_missing
                        }?.let { stringResource(it) },
                        checked = !readAloud,
                        onCheckedChange = {
                            readAloud = !it
                            com.ai.assistance.operit.features.orbit.OrbitVoice.setUsesReadAloud(context, orbitId, !it)
                        },
                        searchable = false,
                    )
                }
                Text(
                    stringResource(R.string.orbit_voice_shared_note),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp).padding(top = 8.dp),
                )
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            com.ai.assistance.operit.ui.features.settings.screens.SpeechServicesSettingsScreen(
                onBackPressed = onBack,
                dialogStyle = com.ai.assistance.operit.ui.features.settings.components.SettingsDialogStyle.ORBIT,
                readAloudHeader = ownVoiceHeader,
            )
        }
    }
}

/** Picks the voice one Orbit reads aloud with: the app's (empty id) or one saved read-aloud profile. */
@Composable
private fun OrbitVoicePicker(
    profiles: List<com.ai.assistance.operit.features.orbit.OrbitVoice.VoiceChoice>,
    selected: String,
    appVoiceName: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    OrbitDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.orbit_voice_own_title),
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.orbit_voice_own_hint), modifier = Modifier.padding(bottom = 8.dp))
                OrbitVoiceChoice(
                    title = stringResource(R.string.orbit_voice_own_app),
                    subtitle = appVoiceName.takeIf { it.isNotEmpty() },
                    selected = selected.isEmpty(),
                    onClick = { onPick("") },
                )
                profiles.forEach { p ->
                    OrbitVoiceChoice(title = p.name, subtitle = null, selected = p.id == selected, onClick = { onPick(p.id) })
                }
            }
        },
        dismissButton = {
            OrbitDialogAction(onClick = onDismiss, secondary = true) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
private fun OrbitVoiceChoice(title: String, subtitle: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Device access in Orbit's settings: the same steps as the chat card, then the ways to change or turn off. */
@Composable
internal fun OrbitDeviceAccessPage(name: String, onBack: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    var tick by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) tick++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val setup = rememberDeviceSetup(tick, checkUpdate = true)
    val state = rememberDeviceAccessState()
    // Once Shizuku does the work, the move to it is over.
    val onShizuku = setup?.access?.run {
        working && level == com.ai.assistance.operit.core.tools.system.AndroidPermissionLevel.DEBUGGER
    } == true
    androidx.compose.runtime.LaunchedEffect(onShizuku) { if (onShizuku) state.useShizuku = false }
    val context = LocalContext.current
    val english = remember(context) { com.ai.assistance.operit.util.LocaleUtils.usesEnglishPrompt(context) }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 32.dp)) {
        OrbitPageHeader(stringResource(R.string.orbit_device_access_title), onBack)
        Text(
            if (setup?.access?.working == true) stringResource(R.string.orbit_device_access_card_on,
                com.ai.assistance.operit.features.orbit.OrbitPermissionCards.levelLabel(english, setup.access.level))
            else stringResource(R.string.orbit_device_access_note),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 16.dp),
        )
        DeviceAccessSteps(name, setup, onRefresh = { tick++ }, onBeginGrant = {}, state = state, canMove = true)
        DeviceAccessModes(setup, state, onRefresh = { tick++ })
    }
}
