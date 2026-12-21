package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitCloudflareBox
import com.ai.assistance.operit.features.orbit.OrbitConnectorCatalog
import com.ai.assistance.operit.features.orbit.OrbitGitHubBox
import com.ai.assistance.operit.features.orbit.OrbitImapBox
import com.ai.assistance.operit.features.orbit.OrbitMailAuth
import com.ai.assistance.operit.features.orbit.OrbitMijiaBox
import com.ai.assistance.operit.features.orbit.OrbitNotionBox
import com.ai.assistance.operit.features.orbit.OrbitServiceAccount
import com.ai.assistance.operit.features.orbit.OrbitServiceAccounts
import com.ai.assistance.operit.features.orbit.OrbitWebDavBox
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class WrongServiceAccountException(val actual: String, val expected: String) : IllegalArgumentException()

private data class VerifiedServiceSave(
    val label: String,
    val subtitle: String,
    val config: Map<String, String>,
    val secrets: Map<String, String>,
    val identityKey: String?,
)

/**
 * Tailored sign-in / credential dialog for non-OAuth-mail connectors:
 * IMAP/SMTP, GitHub, WebDAV, Cloudflare and Notion. Verifies credentials live before saving them
 * into [OrbitServiceAccounts]. Never logs secrets.
 */
@Composable
internal fun OrbitServiceConnectDialog(
    orbitId: String,
    connector: OrbitConnectorCatalog.Connector,
    existing: OrbitServiceAccount?,
    onDismiss: () -> Unit,
    onConnected: (OrbitServiceAccount) -> Unit,
) {
    if (connector.id == OrbitMijiaBox.CONNECTOR_ID) {
        OrbitMijiaConnectDialog(orbitId, connector, existing, onDismiss, onConnected)
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var verifying by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(Unit) { onDispose { job?.cancel() } }
    val busy = verifying || saving
    val stateKey = "${connector.id}:${existing?.id ?: "new"}"

    // IMAP state (non-secret fields survive rotation/process restore; secrets stay in memory only)
    val initImapPreset = remember(stateKey) {
        val h = existing?.config?.get("imap_host").orEmpty()
        OrbitImapBox.PRESETS.firstOrNull { it.imapHost.equals(h, true) }?.id
            ?: if (existing != null) "custom" else "qq"
    }
    var imapPreset by rememberSaveable(stateKey) { mutableStateOf(initImapPreset) }
    var imapEmail by rememberSaveable(stateKey) { mutableStateOf(existing?.config?.get("email") ?: existing?.label.orEmpty()) }
    var imapUser by rememberSaveable(stateKey) { mutableStateOf(existing?.config?.get("username").orEmpty()) }
    var imapPassword by remember(stateKey) { mutableStateOf("") }
    var imapHost by rememberSaveable(stateKey) {
        mutableStateOf(existing?.config?.get("imap_host") ?: OrbitImapBox.PRESETS[0].imapHost)
    }
    var imapPort by rememberSaveable(stateKey) {
        mutableStateOf(existing?.config?.get("imap_port") ?: OrbitImapBox.PRESETS[0].imapPort.toString())
    }
    var imapSsl by rememberSaveable(stateKey) {
        mutableStateOf(existing?.config?.get("imap_ssl")?.toBooleanStrictOrNull() ?: OrbitImapBox.PRESETS[0].imapSsl)
    }
    var smtpHost by rememberSaveable(stateKey) {
        mutableStateOf(existing?.config?.get("smtp_host") ?: OrbitImapBox.PRESETS[0].smtpHost)
    }
    var smtpPort by rememberSaveable(stateKey) {
        mutableStateOf(existing?.config?.get("smtp_port") ?: OrbitImapBox.PRESETS[0].smtpPort.toString())
    }
    var smtpSsl by rememberSaveable(stateKey) {
        mutableStateOf(existing?.config?.get("smtp_ssl")?.toBooleanStrictOrNull() ?: OrbitImapBox.PRESETS[0].smtpSsl)
    }
    var showImapAdvanced by rememberSaveable(stateKey) { mutableStateOf(initImapPreset == "custom") }

    // WebDAV state
    val initDavPreset = remember(stateKey) {
        val u = existing?.config?.get("url").orEmpty()
        when {
            u.contains("jianguoyun.com", true) -> "jianguoyun"
            u.contains("remote.php/dav", true) -> "nextcloud"
            existing != null -> "custom"
            else -> "jianguoyun"
        }
    }
    var davPreset by rememberSaveable(stateKey) { mutableStateOf(initDavPreset) }
    var davUrl by rememberSaveable(stateKey) {
        mutableStateOf(existing?.config?.get("url") ?: "https://dav.jianguoyun.com/dav/")
    }
    var davUser by rememberSaveable(stateKey) { mutableStateOf(existing?.config?.get("username").orEmpty()) }
    var davPassword by remember(stateKey) { mutableStateOf("") }

    // Token-based state (GitHub / Cloudflare / Notion)
    var token by remember(stateKey) { mutableStateOf("") }

    fun openExternal(url: String) {
        try {
            OrbitMailAuth.openInBrowser(context, url)
        } catch (_: Exception) {
            Toast.makeText(context, R.string.orbit_connectors_err_open_browser, Toast.LENGTH_SHORT).show()
        }
    }

    fun submit() {
        if (verifying || saving) return
        error = null
        verifying = true
        job = scope.launch {
            try {
                val toSave: VerifiedServiceSave = when (connector.id) {
                    OrbitImapBox.CONNECTOR_ID -> {
                        val cfg = OrbitImapBox.ServerConfig.validated(
                            email = imapEmail,
                            username = imapUser,
                            imapHost = imapHost,
                            imapPort = imapPort.trim().toIntOrNull() ?: throw IllegalArgumentException("Invalid IMAP port"),
                            imapSsl = imapSsl,
                            smtpHost = smtpHost,
                            smtpPort = smtpPort.trim().toIntOrNull() ?: throw IllegalArgumentException("Invalid SMTP port"),
                            smtpSsl = smtpSsl,
                        )
                        existing?.let { ex ->
                            val expectedCfg = OrbitImapBox.ServerConfig.fromAccount(ex)
                            val sameIdentity = cfg.email.equals(expectedCfg.email, ignoreCase = true) &&
                                cfg.username == expectedCfg.username &&
                                cfg.imapHost.equals(expectedCfg.imapHost, ignoreCase = true) &&
                                cfg.imapPort == expectedCfg.imapPort &&
                                cfg.imapSsl == expectedCfg.imapSsl &&
                                cfg.smtpHost.equals(expectedCfg.smtpHost, ignoreCase = true) &&
                                cfg.smtpPort == expectedCfg.smtpPort &&
                                cfg.smtpSsl == expectedCfg.smtpSsl
                            if (!sameIdentity) {
                                throw WrongServiceAccountException("${cfg.email} (${cfg.imapHost})", ex.label)
                            }
                        }
                        OrbitImapBox.verify(cfg, imapPassword)
                        val idKey = "${cfg.email.lowercase()}\u0000${cfg.username}\u0000${cfg.imapHost.lowercase()}:${cfg.imapPort}\u0000${cfg.smtpHost.lowercase()}:${cfg.smtpPort}"
                        VerifiedServiceSave(cfg.email, cfg.imapHost, cfg.toConfigMap(), mapOf("password" to imapPassword), idKey)
                    }
                    OrbitGitHubBox.CONNECTOR_ID -> {
                        val cleanToken = token.trim()
                        val verified = OrbitGitHubBox.verify(cleanToken)
                        val actualLabel = "@${verified.login}"
                        existing?.let { ex ->
                            val expectedLogin = ex.config["login"].orEmpty().ifBlank { ex.label.removePrefix("@") }
                            if (!verified.login.equals(expectedLogin, ignoreCase = true)) {
                                throw WrongServiceAccountException(actualLabel, "@$expectedLogin")
                            }
                        }
                        VerifiedServiceSave(
                            label = actualLabel,
                            subtitle = verified.name.ifBlank { "GitHub" },
                            config = mapOf("login" to verified.login),
                            secrets = mapOf("token" to cleanToken),
                            identityKey = "login:${verified.login.lowercase()}",
                        )
                    }
                    OrbitWebDavBox.CONNECTOR_ID -> {
                        val base = OrbitWebDavBox.verify(davUrl, davUser, davPassword)
                        val cleanUser = davUser.trim()
                        existing?.let { ex ->
                            val expectedUrl = ex.config["url"].orEmpty()
                            val expectedUser = ex.config["username"].orEmpty()
                            if (base.toString() != expectedUrl || cleanUser != expectedUser) {
                                throw WrongServiceAccountException("$base ($cleanUser)", ex.label)
                            }
                        }
                        val defaultPort = if (base.scheme == "https") 443 else 80
                        val hostPart = if (base.port != defaultPort) "${base.host}:${base.port}" else base.host
                        val pathHint = base.encodedPath.trim('/').takeIf { it.isNotEmpty() && !it.equals("dav", true) }
                        val label = if (pathHint != null) "$hostPart/$pathHint ($cleanUser)" else "$hostPart ($cleanUser)"
                        VerifiedServiceSave(
                            label = label,
                            subtitle = base.toString(),
                            config = mapOf("url" to base.toString(), "username" to cleanUser),
                            secrets = mapOf("password" to davPassword),
                            identityKey = "$base\u0000$cleanUser",
                        )
                    }
                    OrbitCloudflareBox.CONNECTOR_ID -> {
                        val cleanToken = token.trim()
                        val verified = OrbitCloudflareBox.verify(cleanToken)
                        existing?.let { ex ->
                            val expectedAccId = ex.config["account_id"].orEmpty()
                            if (expectedAccId.isNotEmpty() && verified.accountId != expectedAccId) {
                                throw WrongServiceAccountException(verified.label, ex.label)
                            }
                        }
                        val cfg = buildMap {
                            if (verified.accountId.isNotEmpty()) put("account_id", verified.accountId)
                            if (verified.tokenId.isNotEmpty()) put("token_id", verified.tokenId)
                        }
                        VerifiedServiceSave(
                            label = verified.label,
                            subtitle = verified.subtitle,
                            config = cfg,
                            secrets = mapOf("token" to cleanToken),
                            identityKey = verified.tokenId.takeIf { it.isNotEmpty() }?.let { "token:$it" },
                        )
                    }
                    OrbitNotionBox.CONNECTOR_ID -> {
                        val cleanToken = token.trim()
                        val verified = OrbitNotionBox.verify(cleanToken)
                        existing?.let { ex ->
                            val expectedBotId = ex.config["bot_id"].orEmpty()
                            val matches = if (expectedBotId.isNotEmpty()) {
                                verified.botId == expectedBotId
                            } else {
                                verified.label.equals(ex.label, ignoreCase = true) &&
                                    verified.subtitle.equals(ex.subtitle, ignoreCase = true)
                            }
                            if (!matches) {
                                throw WrongServiceAccountException(verified.label, ex.label)
                            }
                        }
                        val cfg = buildMap {
                            if (verified.botId.isNotEmpty()) put("bot_id", verified.botId)
                            if (verified.botName.isNotEmpty()) put("bot_name", verified.botName)
                        }
                        VerifiedServiceSave(
                            label = verified.label,
                            subtitle = verified.subtitle,
                            config = cfg,
                            secrets = mapOf("token" to cleanToken),
                            identityKey = verified.botId.takeIf { it.isNotEmpty() }?.let { "bot:$it" },
                        )
                    }
                    else -> error("Unsupported connector: ${connector.id}")
                }
                // Lock dismiss during local Keystore commit so onConnected + chat notice cannot be dropped.
                verifying = false
                saving = true
                val saved = withContext(NonCancellable) {
                    OrbitServiceAccounts.save(
                        context = context,
                        orbitId = orbitId,
                        connectorId = connector.id,
                        label = toSave.label,
                        subtitle = toSave.subtitle,
                        config = toSave.config,
                        secrets = toSave.secrets,
                        replaceId = existing?.id,
                        identityKey = toSave.identityKey,
                    )
                }
                saving = false
                onConnected(saved)
            } catch (e: CancellationException) {
                verifying = false
                saving = false
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitConnectors", "Service connect failed (${connector.id}): ${e.javaClass.simpleName}")
                error = friendlyError(context, e)
                verifying = false
                saving = false
            }
        }
    }

    val canSubmit = !busy && when (connector.id) {
        OrbitImapBox.CONNECTOR_ID -> imapEmail.isNotBlank() && imapPassword.isNotEmpty() && imapHost.isNotBlank() && smtpHost.isNotBlank()
        OrbitWebDavBox.CONNECTOR_ID -> davUrl.isNotBlank() && davUser.isNotBlank() && davPassword.isNotEmpty()
        else -> token.isNotBlank()
    }

    OrbitDialog(
        onDismissRequest = {
            if (saving) return@OrbitDialog
            job?.cancel()
            onDismiss()
        },
        dismissEnabled = !saving,
        title = if (existing != null) stringResource(R.string.orbit_connector_card_relogin_title, connector.name)
            else stringResource(R.string.orbit_connector_card_title, connector.name),
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                existing?.let {
                    Text(it.label, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
                }
                when (connector.id) {
                    OrbitImapBox.CONNECTOR_ID -> {
                        Text(
                            stringResource(R.string.orbit_connectors_imap_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val chips = listOf(
                                "qq" to R.string.orbit_connectors_preset_qq,
                                "163" to R.string.orbit_connectors_preset_163,
                                "icloud" to R.string.orbit_connectors_preset_icloud,
                                "custom" to R.string.orbit_connectors_preset_custom,
                            )
                            chips.forEach { (id, labelRes) ->
                                FilterChip(
                                    selected = imapPreset == id,
                                    enabled = !busy && existing == null,
                                    onClick = {
                                        imapPreset = id
                                        val preset = OrbitImapBox.PRESETS.firstOrNull { it.id == id }
                                        if (preset != null) {
                                            imapUser = ""
                                            imapHost = preset.imapHost
                                            imapPort = preset.imapPort.toString()
                                            imapSsl = preset.imapSsl
                                            smtpHost = preset.smtpHost
                                            smtpPort = preset.smtpPort.toString()
                                            smtpSsl = preset.smtpSsl
                                            showImapAdvanced = false
                                        } else {
                                            showImapAdvanced = true
                                        }
                                    },
                                    label = { Text(stringResource(labelRes)) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = imapEmail,
                            onValueChange = { imapEmail = it },
                            enabled = !busy && existing == null,
                            singleLine = true,
                            label = { Text(stringResource(R.string.orbit_connectors_field_email)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SecretTextField(
                            value = imapPassword,
                            onValueChange = { imapPassword = it },
                            enabled = !busy,
                            label = stringResource(R.string.orbit_connectors_field_password),
                        )
                        TextButton(
                            onClick = { showImapAdvanced = !showImapAdvanced },
                            enabled = !busy,
                        ) {
                            Text(stringResource(R.string.orbit_connectors_field_server_advanced))
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                orbitIcon(if (showImapAdvanced) "chevron-up" else "chevron-down"),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        if (showImapAdvanced) {
                            OutlinedTextField(
                                value = imapUser,
                                onValueChange = { imapUser = it },
                                enabled = !busy && existing == null,
                                singleLine = true,
                                label = { Text(stringResource(R.string.orbit_connectors_field_username)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = imapHost,
                                    onValueChange = { imapHost = it },
                                    enabled = !busy && existing == null,
                                    singleLine = true,
                                    label = { Text(stringResource(R.string.orbit_connectors_field_imap_host)) },
                                    modifier = Modifier.weight(1.7f),
                                )
                                OutlinedTextField(
                                    value = imapPort,
                                    onValueChange = { imapPort = it.filter(Char::isDigit).take(5) },
                                    enabled = !busy && existing == null,
                                    singleLine = true,
                                    label = { Text(stringResource(R.string.orbit_connectors_field_imap_port)) },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = imapSsl,
                                    enabled = !busy && existing == null,
                                    onClick = { imapSsl = true; if (imapPort == "143") imapPort = "993" },
                                    label = { Text("IMAP " + stringResource(R.string.orbit_connectors_field_ssl)) },
                                )
                                FilterChip(
                                    selected = !imapSsl,
                                    enabled = !busy && existing == null,
                                    onClick = { imapSsl = false; if (imapPort == "993") imapPort = "143" },
                                    label = { Text("IMAP " + stringResource(R.string.orbit_connectors_field_starttls)) },
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = smtpHost,
                                    onValueChange = { smtpHost = it },
                                    enabled = !busy && existing == null,
                                    singleLine = true,
                                    label = { Text(stringResource(R.string.orbit_connectors_field_smtp_host)) },
                                    modifier = Modifier.weight(1.7f),
                                )
                                OutlinedTextField(
                                    value = smtpPort,
                                    onValueChange = { smtpPort = it.filter(Char::isDigit).take(5) },
                                    enabled = !busy && existing == null,
                                    singleLine = true,
                                    label = { Text(stringResource(R.string.orbit_connectors_field_smtp_port)) },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = smtpSsl,
                                    enabled = !busy && existing == null,
                                    onClick = { smtpSsl = true; if (smtpPort == "587") smtpPort = "465" },
                                    label = { Text("SMTP " + stringResource(R.string.orbit_connectors_field_ssl)) },
                                )
                                FilterChip(
                                    selected = !smtpSsl,
                                    enabled = !busy && existing == null,
                                    onClick = { smtpSsl = false; if (smtpPort == "465") smtpPort = "587" },
                                    label = { Text("SMTP " + stringResource(R.string.orbit_connectors_field_starttls)) },
                                )
                            }
                        }
                    }
                    OrbitWebDavBox.CONNECTOR_ID -> {
                        Text(
                            stringResource(R.string.orbit_connectors_webdav_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf(
                                "jianguoyun" to R.string.orbit_connectors_preset_jianguoyun,
                                "nextcloud" to R.string.orbit_connectors_preset_nextcloud,
                                "custom" to R.string.orbit_connectors_preset_custom,
                            ).forEach { (id, labelRes) ->
                                FilterChip(
                                    selected = davPreset == id,
                                    enabled = !busy && existing == null,
                                    onClick = {
                                        davPreset = id
                                        when (id) {
                                            "jianguoyun" -> davUrl = "https://dav.jianguoyun.com/dav/"
                                            "nextcloud" -> if (davUrl.contains("jianguoyun") || davUrl.isBlank()) {
                                                davUrl = "https://your-server/remote.php/dav/files/username/"
                                            }
                                            else -> if (davUrl.contains("jianguoyun") || davUrl.contains("your-server")) {
                                                davUrl = "https://"
                                            }
                                        }
                                    },
                                    label = { Text(stringResource(labelRes)) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = davUrl,
                            onValueChange = { davUrl = it },
                            enabled = !busy && existing == null,
                            singleLine = true,
                            label = { Text(stringResource(R.string.orbit_connectors_field_webdav_url)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = davUser,
                            onValueChange = { davUser = it },
                            enabled = !busy && existing == null,
                            singleLine = true,
                            label = { Text(stringResource(R.string.orbit_connectors_field_username)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SecretTextField(
                            value = davPassword,
                            onValueChange = { davPassword = it },
                            enabled = !busy,
                            label = stringResource(R.string.orbit_connectors_field_password),
                        )
                    }
                    OrbitGitHubBox.CONNECTOR_ID -> {
                        TokenConnectBody(
                            hint = stringResource(R.string.orbit_connectors_github_hint),
                            openLabel = stringResource(R.string.orbit_connectors_github_open),
                            fieldLabel = stringResource(R.string.orbit_connectors_field_token),
                            token = token,
                            enabled = !busy,
                            onTokenChange = { token = it },
                            onOpenGuide = { openExternal("https://github.com/settings/tokens?type=beta") },
                        )
                    }
                    OrbitCloudflareBox.CONNECTOR_ID -> {
                        TokenConnectBody(
                            hint = stringResource(R.string.orbit_connectors_cloudflare_hint),
                            openLabel = stringResource(R.string.orbit_connectors_cloudflare_open),
                            fieldLabel = stringResource(R.string.orbit_connectors_field_token),
                            token = token,
                            enabled = !busy,
                            onTokenChange = { token = it },
                            onOpenGuide = { openExternal("https://dash.cloudflare.com/profile/api-tokens") },
                        )
                    }
                    OrbitNotionBox.CONNECTOR_ID -> {
                        TokenConnectBody(
                            hint = stringResource(R.string.orbit_connectors_notion_hint),
                            openLabel = stringResource(R.string.orbit_connectors_notion_open),
                            fieldLabel = stringResource(R.string.orbit_connectors_field_secret),
                            token = token,
                            enabled = !busy,
                            onTokenChange = { token = it },
                            onOpenGuide = { openExternal("https://www.notion.so/profile/integrations") },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(if (saving) R.string.orbit_connectors_saving else R.string.orbit_connectors_verifying),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                error?.let { msg ->
                    Text(
                        stringResource(R.string.orbit_connectors_failed, msg),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                OrbitDialogAction(onClick = ::submit, enabled = canSubmit) {
                    Text(stringResource(if (existing != null) R.string.orbit_connectors_reconnect_btn else R.string.orbit_connectors_connect_btn))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    if (saving) return@TextButton
                    job?.cancel()
                    onDismiss()
                },
                enabled = !saving,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun TokenConnectBody(
    hint: String,
    openLabel: String,
    fieldLabel: String,
    token: String,
    enabled: Boolean,
    onTokenChange: (String) -> Unit,
    onOpenGuide: () -> Unit,
) {
    Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    TextButton(onClick = onOpenGuide, enabled = enabled) {
        Text(openLabel)
        Spacer(Modifier.width(6.dp))
        Icon(orbitIcon("external-link"), contentDescription = null, modifier = Modifier.size(15.dp))
    }
    SecretTextField(value = token, onValueChange = onTokenChange, enabled = enabled, label = fieldLabel)
}

@Composable
private fun SecretTextField(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    label: String,
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }, enabled = enabled) {
                Icon(
                    orbitIcon(if (visible) "eye-off" else "eye"),
                    contentDescription = stringResource(R.string.orbit_connectors_toggle_secret),
                    modifier = Modifier.size(18.dp),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun friendlyError(context: Context, e: Throwable): String {
    if (e is WrongServiceAccountException) {
        return context.getString(R.string.orbit_connectors_err_wrong_service_account, e.actual, e.expected)
    }
    val msg = e.message.orEmpty()
    return when {
        e is java.io.IOException || e.cause is java.io.IOException ->
            context.getString(R.string.orbit_connectors_err_network)
        e.javaClass.name.contains("AuthenticationFailedException") || "HTTP 401" in msg || "HTTP 403" in msg || "rejected" in msg.lowercase() ->
            context.getString(R.string.orbit_connectors_err_auth_rejected)
        "email address" in msg.lowercase() ->
            context.getString(R.string.orbit_connectors_err_invalid_email)
        "imap" in msg.lowercase() || "smtp" in msg.lowercase() ->
            context.getString(R.string.orbit_connectors_err_invalid_server)
        "webdav" in msg.lowercase() && ("url" in msg.lowercase() || "https://" in msg.lowercase()) ->
            context.getString(R.string.orbit_connectors_err_invalid_url)
        "at most" in msg.lowercase() ->
            context.getString(R.string.orbit_connectors_err_too_many_service)
        "already connected" in msg.lowercase() ->
            context.getString(R.string.orbit_connectors_err_duplicate_label)
        else -> context.getString(R.string.orbit_connectors_err_other)
    }
}
