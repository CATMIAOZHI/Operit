package com.ai.assistance.operit.ui.features.orbit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitMailHtml
import com.ai.assistance.operit.ui.common.markdown.rememberLocalFilePaths

/**
 * A tapped link says where it leads before it leaves the page: open it, or copy its address. The
 * one dialog for links in chats, posts, files, notes and mail; a phone number is dialed instead.
 * A path of this phone leaves nothing, so its file or folder opens at once.
 * [claims] is another site the link's words named, which is warned about.
 */
@Composable
internal fun OrbitLinkDialog(url: String, onDismiss: () -> Unit, claims: String? = null) {
    if (rememberLocalFilePaths().isPath(url)) {
        OrbitPathScreen(url, onDismiss)
        return
    }
    val context = LocalContext.current
    val phone = remember(url) { phoneOf(url) }
    // The site's name stands out from a long address; other kinds of links show the address alone. No real name
    // is over 253 long; the address below has such a one whole.
    val site = remember(url) { if (phone != null) null else OrbitMailHtml.hostOf(url)?.let { if (it.length > 253) it.take(253) + "…" else it } }
    OrbitDialog(
        onDismissRequest = onDismiss,
        title = stringResource(if (phone != null) R.string.orbit_mail_link_call else R.string.orbit_link_confirm_title),
        text = {
            if (claims != null && site != null) {
                Text(stringResource(R.string.orbit_mail_link_masked, claims, site), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(10.dp))
            }
            if (site != null) {
                Text(site, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(4.dp))
            }
            // Whole: what opens or is copied is what shows. An absurd one (a page packed into its address) is
            // laid out piece by piece as it scrolls, as all of it at once would hold up the screen.
            val parts = remember(url) { (phone ?: url).chunked(2_000) }
            val style = if (phone != null) MaterialTheme.typography.titleMedium.copy(color = MaterialTheme.colorScheme.onSurface)
                else MaterialTheme.typography.bodySmall
            if (parts.size < 2) Text(phone ?: url, style = style)
            else LazyColumn(Modifier.heightIn(max = 240.dp)) { items(parts) { Text(it, style = style) } }
        },
        confirmButton = {
            OrbitDialogAction(onClick = { onDismiss(); openOrbitLink(context, url) }, destructive = claims != null) {
                Text(stringResource(if (phone != null) R.string.orbit_mail_link_dial else R.string.orbit_link_confirm_open))
            }
        },
        dismissButton = {
            OrbitDialogAction(onClick = {
                onDismiss()
                if (phone != null) copyOrbitText(context, phone) else copyOrbitText(context, url, R.string.link_copied)
            }, secondary = true) { Text(stringResource(if (phone != null) R.string.orbit_mail_copy else R.string.copy_link)) }
            OrbitDialogAction(onClick = onDismiss, secondary = true) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/**
 * What a tapped link of the text around does: it asks with [OrbitLinkDialog], or opens right away
 * where no dialog may show ([dialogs] false: a floating window).
 */
@Composable
internal fun rememberLinkAsk(dialogs: Boolean = true): (String) -> Unit {
    val context = LocalContext.current
    var asked by remember { mutableStateOf<String?>(null) }
    asked?.let { url -> OrbitLinkDialog(url, onDismiss = { asked = null }) }
    return remember(context, dialogs) { { url: String -> if (dialogs) asked = url else openOrbitLink(context, url) } }
}

/** Opens [url] in the app that takes it, and says so when none does (a link into its own document, say). */
internal fun openOrbitLink(context: Context, url: String) {
    val action = if (phoneOf(url) != null) Intent.ACTION_DIAL else Intent.ACTION_VIEW
    runCatching { context.startActivity(Intent(action, Uri.parse(url).normalizeScheme()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { Toast.makeText(context, R.string.no_app_found, Toast.LENGTH_SHORT).show() }
}

/** The number a "tel:" link dials, or null for any other link. */
private fun phoneOf(url: String): String? = if (url.startsWith("tel:", true)) Uri.decode(url.substring(4)) else null

internal fun copyOrbitText(context: Context, text: String, @StringRes said: Int = R.string.orbit_mail_copied) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("", text))
    // Android 13 says it itself.
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, said, Toast.LENGTH_SHORT).show()
}
