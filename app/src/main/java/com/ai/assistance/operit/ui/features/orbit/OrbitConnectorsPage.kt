package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitBrowserWatch
import com.ai.assistance.operit.features.orbit.OrbitConnectorCatalog
import com.ai.assistance.operit.features.orbit.OrbitMailAccount
import com.ai.assistance.operit.features.orbit.OrbitMailAccounts
import com.ai.assistance.operit.features.orbit.OrbitMailAuth
import com.ai.assistance.operit.features.orbit.OrbitMailAuthError
import com.ai.assistance.operit.features.orbit.OrbitMailProvider
import com.ai.assistance.operit.features.orbit.OrbitServiceAccount
import com.ai.assistance.operit.features.orbit.OrbitServiceAccounts
import com.ai.assistance.operit.ui.features.settings.components.SettingsCard
import com.ai.assistance.operit.ui.features.settings.components.SettingsRowDivider
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A sign-in being shown, step by step. [expected] is the address when signing in again. */
private sealed interface MailSignIn {
    /** Choosing where to sign in: Orbit's browser or the phone's. */
    data class Choose(val provider: OrbitMailProvider, val expected: String?) : MailSignIn
    /**
     * The service's sign-in page is open: in Orbit's browser, in [tab] once it shows; or in the
     * phone's browser, at [url] (Gmail).
     */
    data class Waiting(val provider: OrbitMailProvider, val expected: String?, val tab: String? = null,
        val url: String? = null) : MailSignIn
    /** An Outlook code to enter at [url] in any browser ([code] is null until Microsoft gave it). */
    data class OutlookCode(val expected: String?, val code: String?, val url: String?) : MailSignIn
    /** It failed with [error]; offers to start over the same way ([inOrbit]: in Orbit's browser). */
    data class Failed(val provider: OrbitMailProvider, val expected: String?, val error: String, val inOrbit: Boolean) : MailSignIn
    /** The service answered; the mailbox is being checked and saved. */
    object Connecting : MailSignIn
}

/** Either an OAuth mail account or a service connector account pending disconnect confirmation. */
private sealed interface DisconnectTarget {
    val label: String
    data class Mail(val account: OrbitMailAccount) : DisconnectTarget { override val label get() = account.email }
    data class Service(val account: OrbitServiceAccount) : DisconnectTarget { override val label get() = account.label }
}

/** A failure in the user's words. */
private fun describe(context: Context, e: Throwable): String = when {
    e is OrbitMailAuthError -> when (e.kind) {
        OrbitMailAuthError.Kind.TIMEOUT -> context.getString(R.string.orbit_connectors_err_timeout)
        OrbitMailAuthError.Kind.CODE_EXPIRED -> context.getString(R.string.orbit_connectors_err_code_expired)
        OrbitMailAuthError.Kind.NO_BROWSER -> context.getString(R.string.orbit_connectors_err_browser)
        OrbitMailAuthError.Kind.REFUSED -> context.getString(R.string.orbit_connectors_err_refused)
        OrbitMailAuthError.Kind.WRONG_ACCOUNT -> context.getString(R.string.orbit_connectors_err_wrong_account, e.email.orEmpty())
        OrbitMailAuthError.Kind.NO_ADDRESS -> context.getString(R.string.orbit_connectors_err_no_address)
        OrbitMailAuthError.Kind.NO_REFRESH -> context.getString(R.string.orbit_connectors_err_no_refresh)
        OrbitMailAuthError.Kind.TOO_MANY -> context.getString(R.string.orbit_connectors_err_too_many)
        OrbitMailAuthError.Kind.BUSY -> context.getString(R.string.orbit_connectors_err_busy)
    }
    e is android.content.ActivityNotFoundException || e is SecurityException -> context.getString(R.string.orbit_connectors_err_open_browser)
    e is java.io.IOException || e.cause is java.io.IOException ->
        context.getString(R.string.orbit_connectors_err_network)
    else -> context.getString(R.string.orbit_connectors_err_other)
}

/** Each exception in [e]'s cause chain as "Type: message", for the log; messages are cut short. */
private fun failureChain(e: Throwable): String =
    generateSequence(e) { it.cause.takeIf { cause -> cause !== it } }.take(5)
        .joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message.orEmpty().take(300)}" }

/**
 * Settings → Connectors: the accounts connected, and every connector to search and sign in to.
 * [startConnector] (a catalog id, from a chat card) opens that connector's sign-in once, for
 * [startAccount] when it is one to sign in to again; [onStarted] clears the request. Orbit hears in
 * [startChat], the card's chat, once that sign-in succeeds.
 */
@Composable
internal fun OrbitConnectorsPage(
    orbit: OrbitProfile,
    onBack: () -> Unit,
    startConnector: String? = null,
    startAccount: String? = null,
    startAccountId: String? = null,
    startChat: String? = null,
    isOnTop: () -> Boolean = { true },
    onStarted: () -> Unit = {},
    /** Opens the Mi Home page for the account with this id. */
    onOpenMijia: (String) -> Unit = {},
) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version by OrbitMailAccounts.changes.collectAsState()
    val serviceVersion by OrbitServiceAccounts.changes.collectAsState()
    val accounts by produceState(OrbitMailAccounts.cached(orbit.id), orbit.id, version) {
        value = runCatching { OrbitMailAccounts.list(context, orbit.id) }.getOrDefault(emptyList())
    }
    var serviceLoadError by remember(orbit.id, serviceVersion) { mutableStateOf(false) }
    val serviceAccounts by produceState<List<OrbitServiceAccount>?>(OrbitServiceAccounts.cached(orbit.id), orbit.id, serviceVersion) {
        serviceLoadError = false
        try {
            value = OrbitServiceAccounts.list(context, orbit.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            com.ai.assistance.operit.util.AppLogger.e("OrbitConnectorsPage", "Failed to load service accounts", e)
            serviceLoadError = true
        }
    }
    var signIn by remember { mutableStateOf<MailSignIn?>(null) }
    var activeServiceConnectorId by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    var activeServiceExistingId by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var disconnect by remember { mutableStateOf<DisconnectTarget?>(null) }
    var disconnecting by remember { mutableStateOf(false) }
    // The chat whose card started the sign-in on screen; a sign-in the user starts here tells no one.
    var cardChat by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    val cardColor = settingsCardColor(false)

    fun stop() {
        job?.cancel()
        job = null
        signIn = null
        activeServiceConnectorId = null
        activeServiceExistingId = null
        cardChat = null
    }

    fun finished(account: OrbitMailAccount?) {
        Toast.makeText(context, if (account != null) context.getString(R.string.orbit_connectors_done, account.email)
            else context.getString(R.string.orbit_connectors_cancelled), Toast.LENGTH_SHORT).show()
        val chat = cardChat
        cardChat = null
        if (account != null && chat != null) {
            OrbitConnectorCatalog.forMail(account.provider)?.let { connector ->
                com.ai.assistance.operit.features.orbit.OrbitVaultNotice
                    .sendConnectorConnected(context, orbit, chat, connector, account)
            }
        }
        signIn = null
        job = null
    }

    fun finishedService(connector: OrbitConnectorCatalog.Connector, account: OrbitServiceAccount) {
        Toast.makeText(context, context.getString(R.string.orbit_connectors_done, account.label), Toast.LENGTH_SHORT).show()
        val chat = cardChat
        cardChat = null
        if (chat != null) {
            com.ai.assistance.operit.features.orbit.OrbitVaultNotice
                .sendConnectorConnected(context, orbit, chat, connector, account)
        }
        activeServiceConnectorId = null
        activeServiceExistingId = null
    }

    /** Asks where to sign in. */
    fun choose(provider: OrbitMailProvider, expected: String?) {
        job?.cancel()
        job = null
        cardChat = null
        activeServiceConnectorId = null
        activeServiceExistingId = null
        signIn = MailSignIn.Choose(provider, expected)
    }

    fun failed(provider: OrbitMailProvider, expected: String?, e: Exception, inOrbit: Boolean) {
        // The page shows a plain sentence; the log keeps what failed. Messages here never carry tokens
        // or the provider's full answer, only its error codes and the mail server's reply line.
        com.ai.assistance.operit.util.AppLogger.w("OrbitConnectors",
            "Mail sign-in failed: $provider, inOrbit=$inOrbit, ${failureChain(e)}")
        signIn = MailSignIn.Failed(provider, expected, describe(context, e), inOrbit)
    }

    /** Signs in in Orbit's own browser. */
    fun startInOrbit(provider: OrbitMailProvider, expected: String?) {
        job?.cancel()
        signIn = MailSignIn.Waiting(provider, expected)
        job = scope.launch {
            // The sign-in tabs this opened; they close once the service answered, or when it stops.
            val tabs = mutableListOf<String>()
            try {
                finished(OrbitMailAuth.signIn(context, orbit.id, provider, expected,
                    open = { url, tab ->
                        // Listed before the tab exists, so stopping halfway still closes it.
                        tabs += tab
                        OrbitBrowserWatch.openSignIn(context, orbit.id, url, tab)
                            .also { if (it) signIn = MailSignIn.Waiting(provider, expected, tab) }
                    },
                    onConnecting = {
                        signIn = MailSignIn.Connecting
                        val done = tabs.toList()
                        scope.launch { OrbitBrowserWatch.closeSignIn(done) }
                    }))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(provider, expected, e, inOrbit = true)
            } finally {
                OrbitBrowserWatch.closeSignIn(tabs.toList())
            }
        }
    }

    /** Signs in in the phone's browser: Gmail returns to Orbit by itself, Outlook by a code. */
    fun startElsewhere(provider: OrbitMailProvider, expected: String?) {
        job?.cancel()
        signIn = if (provider == OrbitMailProvider.GMAIL) MailSignIn.Waiting(provider, expected)
            else MailSignIn.OutlookCode(expected, null, null)
        job = scope.launch {
            try {
                if (provider == OrbitMailProvider.GMAIL) {
                    finished(OrbitMailAuth.signInGmailElsewhere(context, orbit.id, expected,
                        onUrl = { url ->
                            signIn = MailSignIn.Waiting(provider, expected, url = url)
                            OrbitMailAuth.openInBrowser(context, url)
                        },
                        onConnecting = { signIn = MailSignIn.Connecting }))
                } else {
                    val started = OrbitMailAuth.startOutlookCode()
                    signIn = MailSignIn.OutlookCode(expected, started.userCode, started.verificationUrl)
                    finished(started.finish(context, orbit.id, expected) { signIn = MailSignIn.Connecting })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(provider, expected, e, inOrbit = false)
            }
        }
    }

    /** Opens [url] in the phone's browser, saying so when it cannot. */
    fun openElsewhere(url: String) {
        try {
            OrbitMailAuth.openInBrowser(context, url)
        } catch (e: Exception) {
            Toast.makeText(context, describe(context, e), Toast.LENGTH_SHORT).show()
        }
    }

    /** Starts signing in to [connector] ([expected]: an account to sign in to again). */
    fun connect(connector: OrbitConnectorCatalog.Connector, expected: String? = null, existingService: OrbitServiceAccount? = null) {
        val mailProvider = connector.mail
        if (mailProvider != null) {
            choose(mailProvider, expected)
        } else {
            job?.cancel()
            job = null
            signIn = null
            cardChat = null
            val match = existingService ?: expected?.let { wanted ->
                serviceAccounts.orEmpty().firstOrNull {
                    it.connectorId == connector.id && it.label.equals(wanted, ignoreCase = true)
                }
            }
            activeServiceConnectorId = connector.id
            activeServiceExistingId = match?.id
        }
    }

    // A chat card asked to sign in to one connector: opened once the page has slid in (at the
    // phone's animation speed), only if it is still the page on top, then cleared. Leaving the page
    // first drops the request.
    val latestOnStarted by rememberUpdatedState(onStarted)
    DisposableEffect(Unit) { onDispose { latestOnStarted() } }
    LaunchedEffect(startConnector, startAccount, startAccountId, startChat) {
        if (startConnector == null) return@LaunchedEffect
        val scale = android.provider.Settings.Global.getFloat(context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f).coerceIn(0f, 10f)
        kotlinx.coroutines.delay((OrbitMotion.PUSH_MS * scale).toLong() + 50)
        if (isOnTop()) OrbitConnectorCatalog.byId(startConnector)?.let {
            if (it.mail == null && (startAccountId != null || startAccount != null)) {
                val listed = try {
                    OrbitServiceAccounts.list(context, orbit.id, it.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    com.ai.assistance.operit.util.AppLogger.e("OrbitConnectorsPage", "Failed to load account for reconnect", e)
                    null
                }
                if (!isOnTop()) return@let
                if (listed == null) {
                    Toast.makeText(context, R.string.orbit_connectors_err_other, Toast.LENGTH_SHORT).show()
                } else {
                    val existing = if (startAccountId != null) {
                        listed.firstOrNull { acc -> acc.id == startAccountId }
                    } else {
                        listed.firstOrNull { acc -> acc.label.equals(startAccount, ignoreCase = true) }
                    }
                    if (existing == null) {
                        Toast.makeText(context, R.string.orbit_connectors_account_removed, Toast.LENGTH_SHORT).show()
                    } else {
                        connect(it, startAccount, existing)
                        cardChat = startChat.orEmpty()
                    }
                }
            } else if (isOnTop()) {
                connect(it, startAccount, null)
                cardChat = startChat.orEmpty()
            }
        }
        onStarted()
    }

    var query by rememberSaveable(orbit.id) { mutableStateOf("") }
    val found = remember(query) { OrbitConnectorCatalog.search(query) }
    // The search finds connectors; the accounts shown are those of the connectors found.
    val connectedMail = remember(accounts, found) {
        val ids = found.mapTo(hashSetOf()) { it.id }
        accounts.orEmpty().filter { OrbitConnectorCatalog.forMail(it.provider)?.id in ids }
    }
    val connectedServices = remember(serviceAccounts, found) {
        val ids = found.mapTo(hashSetOf()) { it.id }
        serviceAccounts.orEmpty().filter { it.connectorId in ids }
    }
    val mailCounts = remember(accounts) { accounts.orEmpty().groupingBy { it.provider }.eachCount() }
    val serviceCounts = remember(serviceAccounts) { serviceAccounts.orEmpty().groupingBy { it.connectorId }.eachCount() }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        LazyColumn(
            Modifier.fillMaxSize().statusBarsPadding().imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottom + 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "header") {
                OrbitPageHeader(stringResource(R.string.orbit_connectors_title), onBack, Modifier.padding(start = 4.dp))
            }
            item(key = "intro") {
                Text(
                    stringResource(R.string.orbit_connectors_intro, orbit.name),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            item(key = "search") {
                OrbitSearchField(query, onChange = { query = it }, stringResource(R.string.orbit_connectors_search_hint),
                    Modifier.padding(top = 4.dp))
            }
            if (connectedMail.isNotEmpty() || connectedServices.isNotEmpty()) {
                item(key = "connected_label") { SectionLabel(stringResource(R.string.orbit_connectors_connected)) }
                item(key = "connected") {
                    SettingsCard(backgroundColor = cardColor, contentPadding = PaddingValues(0.dp)) {
                        var rowIndex = 0
                        connectedMail.forEach { account ->
                            if (rowIndex++ > 0) SettingsRowDivider(inset = false)
                            AccountRow(account, onSignInAgain = { choose(account.provider, account.email) },
                                onDisconnect = { disconnect = DisconnectTarget.Mail(account) })
                        }
                        connectedServices.forEach { account ->
                            if (rowIndex++ > 0) SettingsRowDivider(inset = false)
                            val connector = OrbitConnectorCatalog.byId(account.connectorId)
                            ServiceAccountRow(
                                account = account,
                                connector = connector,
                                onReconnect = { if (connector != null) connect(connector, account.label, account) },
                                onDisconnect = { disconnect = DisconnectTarget.Service(account) },
                                onOpenPage = { onOpenMijia(account.id) }.takeIf {
                                    account.connectorId == com.ai.assistance.operit.features.orbit.OrbitMijiaBox.CONNECTOR_ID && !account.needsSignIn
                                },
                            )
                        }
                    }
                }
            }
            item(key = "all_label") { SectionLabel(stringResource(R.string.orbit_connectors_all)) }
            if (found.isEmpty()) {
                item(key = "none") {
                    Text(
                        stringResource(R.string.orbit_connectors_no_match, query.trim()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                items(found, key = { "c_" + it.id }) { connector ->
                    val count = connector.mail?.let { mailCounts[it] } ?: serviceCounts[connector.id] ?: 0
                    ConnectorRow(connector, count, cardColor) { connect(connector) }
                }
            }
            item(key = "privacy") {
                Text(
                    stringResource(R.string.orbit_connectors_privacy) + "\n\n" + stringResource(R.string.orbit_connectors_client_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 12.dp),
                )
            }
        }
    }

    val cancelButton: @Composable () -> Unit = {
        TextButton(onClick = ::stop, Modifier.fillMaxWidth()) { Text(stringResource(R.string.cancel)) }
    }
    when (val shown = signIn) {
        is MailSignIn.Choose -> OrbitDialog(
            onDismissRequest = ::stop,
            title = titleOf(shown.provider),
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    shown.expected?.let { Text(stringResource(R.string.orbit_connectors_use_account, it), fontWeight = FontWeight.Medium) }
                    Text(stringResource(R.string.orbit_connectors_choose), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(stringResource(R.string.orbit_connectors_gmail_scopes), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    WayRow(stringResource(R.string.orbit_connectors_way_orbit), stringResource(R.string.orbit_connectors_way_orbit_desc)) {
                        startInOrbit(shown.provider, shown.expected)
                    }
                    WayRow(
                        stringResource(R.string.orbit_connectors_way_system),
                        stringResource(if (shown.provider == OrbitMailProvider.GMAIL) R.string.orbit_connectors_way_system_gmail_desc
                            else R.string.orbit_connectors_way_system_outlook_desc),
                    ) { startElsewhere(shown.provider, shown.expected) }
                }
            },
            dismissButton = cancelButton,
        )
        is MailSignIn.Waiting -> OrbitDialog(
            onDismissRequest = ::stop,
            title = titleOf(shown.provider),
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    shown.expected?.let { Text(stringResource(R.string.orbit_connectors_use_account, it), fontWeight = FontWeight.Medium) }
                    Waiting(stringResource(if (shown.url != null) R.string.orbit_connectors_waiting_system else R.string.orbit_connectors_waiting))
                }
            },
            confirmButton = {
                // Back to the sign-in page after leaving it before finishing.
                when {
                    shown.tab != null -> OrbitDialogAction(onClick = { scope.launch { OrbitBrowserWatch.showSignIn(context, shown.tab) } },
                        secondary = true) { Text(stringResource(R.string.orbit_connectors_open_again)) }
                    shown.url != null -> OrbitDialogAction(onClick = { openElsewhere(shown.url) }, secondary = true) {
                        Text(stringResource(R.string.orbit_connectors_open_again))
                    }
                }
            },
            dismissButton = cancelButton,
        )
        is MailSignIn.OutlookCode -> OrbitDialog(
            onDismissRequest = ::stop,
            title = titleOf(OrbitMailProvider.OUTLOOK),
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    shown.expected?.let { Text(stringResource(R.string.orbit_connectors_use_account, it), fontWeight = FontWeight.Medium) }
                    if (shown.code == null) Waiting(stringResource(R.string.orbit_connectors_getting_code))
                    else {
                        Text(stringResource(R.string.orbit_connectors_outlook_text))
                        SelectionContainer {
                            Text(
                                shown.code, Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.headlineMedium.copy(fontFamily = FontFamily.Monospace, letterSpacing = 4.sp),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Waiting(stringResource(R.string.orbit_connectors_waiting_system))
                    }
                }
            },
            confirmButton = {
                if (shown.code != null && shown.url != null) OrbitDialogAction(onClick = {
                    copy(context, shown.code)
                    openElsewhere(shown.url)
                }) { Text(stringResource(R.string.orbit_connectors_copy_open)) }
            },
            dismissButton = cancelButton,
        )
        is MailSignIn.Failed -> OrbitDialog(
            onDismissRequest = ::stop,
            title = titleOf(shown.provider),
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    shown.expected?.let { Text(stringResource(R.string.orbit_connectors_use_account, it), fontWeight = FontWeight.Medium) }
                    Text(stringResource(R.string.orbit_connectors_failed, shown.error), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                OrbitDialogAction(onClick = {
                    if (shown.inOrbit) startInOrbit(shown.provider, shown.expected) else startElsewhere(shown.provider, shown.expected)
                }) { Text(stringResource(R.string.orbit_connectors_retry)) }
            },
            dismissButton = cancelButton,
        )
        MailSignIn.Connecting -> OrbitDialog(
            onDismissRequest = ::stop,
            title = stringResource(R.string.orbit_connectors_title),
            text = { Waiting(stringResource(R.string.orbit_connectors_connecting)) },
            dismissButton = cancelButton,
        )
        null -> Unit
    }

    val activeConnector = activeServiceConnectorId?.let(OrbitConnectorCatalog::byId)
    if (activeConnector != null) {
        val existingId = activeServiceExistingId
        if (existingId != null) {
            val loaded = serviceAccounts
            when {
                loaded == null && !serviceLoadError -> OrbitDialog(
                    onDismissRequest = ::stop,
                    title = stringResource(R.string.orbit_connector_card_relogin_title, activeConnector.name),
                    text = { Waiting(stringResource(R.string.orbit_connectors_loading)) },
                    dismissButton = cancelButton,
                )
                loaded == null && serviceLoadError -> androidx.compose.runtime.LaunchedEffect(existingId, serviceLoadError) {
                    Toast.makeText(context, R.string.orbit_connectors_err_other, Toast.LENGTH_SHORT).show()
                    stop()
                }
                else -> {
                    val existingMatch = loaded!!.firstOrNull { it.id == existingId && it.connectorId == activeConnector.id }
                    if (existingMatch == null) {
                        androidx.compose.runtime.LaunchedEffect(existingId, loaded) {
                            Toast.makeText(context, R.string.orbit_connectors_account_removed, Toast.LENGTH_SHORT).show()
                            stop()
                        }
                    } else {
                        androidx.compose.runtime.key(activeConnector.id, existingMatch.id) {
                            OrbitServiceConnectDialog(
                                orbitId = orbit.id,
                                connector = activeConnector,
                                existing = existingMatch,
                                onDismiss = ::stop,
                                onConnected = { saved -> finishedService(activeConnector, saved) },
                            )
                        }
                    }
                }
            }
        } else {
            androidx.compose.runtime.key(activeConnector.id, "new") {
                OrbitServiceConnectDialog(
                    orbitId = orbit.id,
                    connector = activeConnector,
                    existing = null,
                    onDismiss = ::stop,
                    onConnected = { saved -> finishedService(activeConnector, saved) },
                )
            }
        }
    }

    disconnect?.let { target ->
        OrbitConfirmDialog(
            title = stringResource(R.string.orbit_connectors_disconnect_title, target.label),
            message = stringResource(
                if (target is DisconnectTarget.Mail) R.string.orbit_connectors_disconnect_text
                else R.string.orbit_connectors_disconnect_service_text
            ),
            confirmLabel = stringResource(R.string.orbit_connectors_disconnect),
            destructive = true,
            onDismiss = { if (!disconnecting) disconnect = null },
            onConfirm = {
                if (disconnecting) return@OrbitConfirmDialog
                disconnecting = true
                scope.launch {
                    try {
                        // Once begun it is done to the end, also when the page is left.
                        withContext(NonCancellable) {
                            when (target) {
                                is DisconnectTarget.Mail -> OrbitMailAccounts.remove(context, orbit.id, target.account.id)
                                is DisconnectTarget.Service -> OrbitServiceAccounts.remove(context, orbit.id, target.account.id)
                            }
                            // What the mail page kept of it goes too.
                            when (target) {
                                is DisconnectTarget.Mail -> target.account.id
                                is DisconnectTarget.Service -> target.account.id
                                    .takeIf { target.account.connectorId == com.ai.assistance.operit.features.orbit.OrbitImapBox.CONNECTOR_ID }
                            }?.let { com.ai.assistance.operit.features.orbit.OrbitMailStore.boxRemoved(context, orbit.id, it) }
                        }
                        disconnect = null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Toast.makeText(context, R.string.orbit_connectors_disconnect_failed, Toast.LENGTH_SHORT).show()
                    } finally {
                        disconnecting = false
                    }
                }
            },
        )
    }
}

@Composable
private fun Waiting(text: String) = Row(verticalAlignment = Alignment.CenterVertically) {
    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
    Spacer(Modifier.width(10.dp))
    Text(text)
}

@Composable
private fun titleOf(provider: OrbitMailProvider) = stringResource(
    if (provider == OrbitMailProvider.GMAIL) R.string.orbit_connectors_gmail_title else R.string.orbit_connectors_outlook_title)

private fun copy(context: Context, text: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)
        ?.setPrimaryClip(android.content.ClipData.newPlainText("code", text))
    Toast.makeText(context, R.string.orbit_connectors_code_copied, Toast.LENGTH_SHORT).show()
}

/** One way to sign in, as a tappable row. */
@Composable
private fun WayRow(title: String, subtitle: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SectionLabel(text: String) = Text(
    text,
    style = MaterialTheme.typography.labelLarge,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(start = 4.dp, top = 12.dp),
)

@Composable
private fun ConnectorMark(icon: String) = Box(
    Modifier.size(40.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)),
    contentAlignment = Alignment.Center,
) {
    Icon(orbitIcon(icon), contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A search field at the top of a settings page (connectors, the vault), [hint] shown while empty. */
@Composable
internal fun OrbitSearchField(query: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier) {
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val label = hint
    Surface(
        modifier = modifier.fillMaxWidth().height(48.dp),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(orbitIcon("search"), contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(hint, style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                BasicTextField(
                    value = query,
                    onValueChange = onChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { keyboard?.hide() }),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
                )
            }
            if (query.isNotEmpty()) {
                IconButton(onClick = { onChange("") }) {
                    Icon(orbitIcon("x"), contentDescription = stringResource(R.string.clear_search),
                        Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                Spacer(Modifier.width(12.dp))
            }
        }
    }
}

/** One connector in the list: what it is, and how many accounts are connected to it. */
@Composable
private fun ConnectorRow(connector: OrbitConnectorCatalog.Connector, connected: Int, color: Color, onClick: () -> Unit) {
    Surface(onClick = onClick, color = color, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            ConnectorMark(connector.icon)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(connector.name, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(connector.description), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(8.dp))
            if (connected > 0) {
                Text(stringResource(R.string.orbit_connectors_count, connected), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
            } else {
                Icon(orbitIcon("plus"), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun AccountRow(account: OrbitMailAccount, onSignInAgain: () -> Unit, onDisconnect: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val connector = OrbitConnectorCatalog.forMail(account.provider)
        ConnectorMark(connector?.icon ?: "mail")
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(account.email, style = MaterialTheme.typography.titleMedium)
            Text(
                when {
                    account.needsSignIn -> stringResource(R.string.orbit_connectors_needs_sign_in)
                    !account.calendar -> (connector?.name ?: account.provider.label) + " · " + stringResource(R.string.orbit_connectors_old_scopes)
                    else -> connector?.name ?: account.provider.label
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (account.needsSignIn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (account.needsSignIn || !account.calendar) TextButton(onClick = onSignInAgain, contentPadding = PaddingValues(0.dp)) {
                Text(stringResource(R.string.orbit_connectors_sign_in_again))
            }
        }
        TextButton(onClick = onDisconnect) {
            Text(stringResource(R.string.orbit_connectors_disconnect), color = MaterialTheme.colorScheme.error)
        }
    }
}
@Composable
private fun ServiceAccountRow(
    account: OrbitServiceAccount,
    connector: OrbitConnectorCatalog.Connector?,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
    /** Opens the connector's own page; null when it has none. */
    onOpenPage: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ConnectorMark(connector?.icon ?: "plug")
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(account.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val secondary = buildString {
                append(connector?.name ?: account.connectorId)
                if (account.subtitle.isNotEmpty() && !account.subtitle.equals(connector?.name, true)) {
                    append(" · ").append(account.subtitle)
                }
            }
            Text(
                if (account.needsSignIn) stringResource(R.string.orbit_connectors_needs_sign_in) else secondary,
                style = MaterialTheme.typography.bodySmall,
                color = if (account.needsSignIn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (account.needsSignIn) {
                TextButton(onClick = onReconnect, contentPadding = PaddingValues(0.dp)) {
                    Text(stringResource(R.string.orbit_connectors_reconnect_btn))
                }
            }
            if (onOpenPage != null) {
                TextButton(onClick = onOpenPage, contentPadding = PaddingValues(0.dp)) {
                    Text(stringResource(R.string.orbit_mijia_open_page))
                }
            }
        }
        TextButton(onClick = onDisconnect) {
            Text(stringResource(R.string.orbit_connectors_disconnect), color = MaterialTheme.colorScheme.error)
        }
    }
}
