package com.ai.assistance.operit.ui.features.websession.browser

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserOwnActions
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.InspectedCertificate
import kotlinx.coroutines.launch

private enum class ClearState { READY, WORKING, DONE, FAILED }

/** What the lock in the address bar opens: whether the connection is safe, and what the site may use and keeps. */
@Composable
internal fun WebSessionSiteInfoSheet(sessionId: String, url: String, hasSslError: Boolean, own: BrowserOwnActions) {
    val inspector = own.inspector
    var certificate by remember(sessionId, url) { mutableStateOf<InspectedCertificate?>(null) }
    var cookies by remember(sessionId, url) { mutableStateOf<Int?>(null) }
    var clear by remember(sessionId, url) { mutableStateOf(ClearState.READY) }
    val scope = rememberCoroutineScope()
    var round by remember { mutableIntStateOf(0) }
    val answers = remember(sessionId, url, round) { inspector.answers(sessionId, url) }
    LaunchedEffect(sessionId, url) { certificate = inspector.certificate(sessionId, url) }
    LaunchedEffect(sessionId, url, clear == ClearState.DONE) { cookies = inspector.cookies(sessionId, url)?.size }
    val secure = url.startsWith("https://", ignoreCase = true)
    val web = secure || url.startsWith("http://", ignoreCase = true)
    WebSessionSheetScaffold(title = null) {
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SiteIcon(url, size = 44.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        extensionPageName(url) ?: siteHost(url),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        url,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            SettingsCard {
                when {
                    hasSslError -> ConnectionRow("shield-alert", R.string.web_session_site_cert_bad, R.string.web_session_site_cert_bad_desc)
                    secure -> ConnectionRow("lock", R.string.web_session_site_secure, R.string.web_session_site_secure_desc)
                    web -> ConnectionRow("triangle-alert", R.string.web_session_site_insecure, R.string.web_session_site_insecure_desc)
                    else -> ConnectionRow("globe", R.string.web_session_site_local, R.string.web_session_site_local_desc)
                }
                certificate?.let { CertificateRow(it) }
            }
            if (web) {
                SettingsCard {
                    if (answers.isEmpty()) {
                        SettingsRow("shield-check", stringResource(R.string.web_session_site_permissions), stringResource(R.string.web_session_site_no_permissions))
                    } else {
                        answers.forEach { (kind, allowed) ->
                            SettingsRow(
                                "shield-check",
                                sitePermissionName(kind),
                                stringResource(if (allowed) R.string.web_session_site_allowed else R.string.web_session_site_blocked),
                                Modifier.toggleable(allowed, role = Role.Switch) {
                                    inspector.answer(sessionId, url, kind, it)
                                    round++
                                },
                            ) { Switch(checked = allowed, onCheckedChange = null) }
                        }
                        TextButton(
                            onClick = {
                                answers.forEach { (kind, _) -> inspector.answer(sessionId, url, kind, null) }
                                round++
                            },
                            modifier = Modifier.padding(start = 44.dp),
                        ) { Text(stringResource(R.string.web_session_sites_forget)) }
                    }
                }
                SettingsCard {
                    // The page may move on while the sheet is open: what was asked about one site never clears another.
                    key(sessionId, url) {
                        DataRows(cookies, own.hasEngine, clear) {
                            clear = ClearState.WORKING
                            scope.launch { clear = if (inspector.clearSite(sessionId, url)) ClearState.DONE else ClearState.FAILED }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionRow(icon: String, title: Int, detail: Int) = SettingsRow(icon, stringResource(title), stringResource(detail))

@Composable
private fun CertificateRow(certificate: InspectedCertificate) {
    val context = LocalContext.current
    val until = remember(certificate) { DateFormat.getMediumDateFormat(context).format(certificate.validUntil) }
    SettingsRow(
        "file-badge",
        stringResource(R.string.web_session_site_certificate),
        listOf(
            stringResource(R.string.web_session_site_cert_subject, certificate.subject),
            stringResource(R.string.web_session_site_cert_issuer, certificate.issuer),
            stringResource(R.string.web_session_site_cert_until, until),
        ).joinToString("\n"),
    )
}

@Composable
private fun ColumnScope.DataRows(cookies: Int?, canClear: Boolean, state: ClearState, onClear: () -> Unit) {
    SettingsRow(
        "cookie",
        stringResource(R.string.web_session_site_data),
        when (cookies) {
            null -> null
            0 -> stringResource(R.string.web_session_site_no_cookies)
            else -> stringResource(R.string.web_session_sites_cookies, cookies)
        },
    )
    if (!canClear) return
    Column(Modifier.fillMaxWidth().padding(start = 56.dp, end = 18.dp, bottom = 8.dp)) {
        RowDetail(stringResource(R.string.web_session_sites_clear_desc))
        ClearSiteButton(working = state == ClearState.WORKING, onClear = onClear)
        if (state == ClearState.DONE || state == ClearState.FAILED) {
            Text(
                stringResource(if (state == ClearState.DONE) R.string.web_session_site_cleared else R.string.web_session_clear_failed),
                style = MaterialTheme.typography.bodySmall,
                color = if (state == ClearState.DONE) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}
