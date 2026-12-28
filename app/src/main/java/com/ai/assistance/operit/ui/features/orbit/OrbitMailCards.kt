package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitMailClient
import com.ai.assistance.operit.features.orbit.OrbitMailOutbox
import com.ai.assistance.operit.features.orbit.OrbitNavigation
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Mails Orbit shows the user: each opens on the mail page. */
@Composable
internal fun OrbitMailCard(card: JSONObject) {
    val context = LocalContext.current
    val orbitId = card.optString("orbit_id")
    val box = card.optString("box")
    val mails = remember(card) { card.optJSONArray("mails")?.let { all -> (0 until all.length()).mapNotNull(all::optJSONObject) }.orEmpty() }
    Column(Modifier.widthIn(max = 300.dp).fillMaxWidth()) {
        mails.forEach { mail ->
            val name = remember(mail) { OrbitMailClient.nameOf(mail.optString("from")) }
            CardRow(name, mail.optString("subject").ifBlank { stringResource(R.string.orbit_mail_no_subject) }, mailTime(context, mail.optLong("date")),
                onClick = { OrbitNavigation.openMail(OrbitNavigation.Mail(orbitId, box, mail.optString("id"))) }) { MailMark(name, size = 32) }
        }
    }
}

/** A mail Orbit wrote, as it stands on the mail page now: the user may have changed or sent it since. */
@Composable
internal fun OrbitMailDraftCard(card: JSONObject) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val orbitId = card.optString("orbit_id")
    val id = card.optString("draft_id")
    val outbox = remember(orbitId) { OrbitMailOutbox.of(context, orbitId) }
    LaunchedEffect(outbox) {
        try {
            outbox.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("OrbitMailCards", "Could not read the drafts: ${e.javaClass.simpleName}")
        }
    }
    val entries by outbox.entries.collectAsState()
    val entry = entries?.firstOrNull { it.id == id }
    val gone = entries != null && entry == null
    val to = (entry?.to ?: card.optString("to")).trim().trim(',')
    val state = when {
        gone -> stringResource(R.string.orbit_mail_card_draft_gone)
        entry != null && entry.state != OrbitMailOutbox.State.DRAFT -> mailStateText(entry)
        to.isEmpty() -> stringResource(R.string.orbit_mail_state_draft)
        else -> stringResource(R.string.orbit_mail_card_draft_to, to)
    }
    fun open() { OrbitNavigation.openMail(OrbitNavigation.Mail(orbitId, draft = id)) }
    /** One still waiting is no longer sent, and opens; once it is going out it cannot be. */
    fun takeBack() {
        scope.launch {
            val back = try {
                outbox.takeBack(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitMailCards", "Could not take a mail back: ${e.javaClass.simpleName}")
                null
            }
            if (back != null) open() else Toast.makeText(context, R.string.orbit_mail_take_back_failed, Toast.LENGTH_SHORT).show()
        }
    }
    CardRow((entry?.subject ?: card.optString("subject")).ifBlank { stringResource(R.string.orbit_mail_no_subject) }, state, null,
        modifier = Modifier.widthIn(max = 300.dp).fillMaxWidth(),
        onClick = when {
            gone || entry?.state == OrbitMailOutbox.State.SENDING -> null
            entry?.state == OrbitMailOutbox.State.WAITING -> ({ takeBack() })
            else -> ({ open() })
        }) {
        Icon(orbitIcon("file-pen-line"), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun CardRow(title: String, text: String, time: String?, modifier: Modifier = Modifier.fillMaxWidth(), onClick: (() -> Unit)?, mark: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.clip(RoundedCornerShape(8.dp)).orbitCardGestures(onClick).semantics { if (onClick == null) disabled() }.heightIn(min = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        mark()
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), color = colors.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!time.isNullOrEmpty()) Text(time, Modifier.padding(start = 8.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
            Text(text, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (onClick != null) {
            Spacer(Modifier.width(2.dp))
            Icon(orbitIcon("chevron-right"), null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
        }
    }
}
