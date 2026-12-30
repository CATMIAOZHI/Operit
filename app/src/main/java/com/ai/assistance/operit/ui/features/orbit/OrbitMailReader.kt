package com.ai.assistance.operit.ui.features.orbit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.MailTo
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitMailAssist
import com.ai.assistance.operit.features.orbit.OrbitMailAttachment
import com.ai.assistance.operit.features.orbit.OrbitMailClient
import com.ai.assistance.operit.features.orbit.OrbitMailContent
import com.ai.assistance.operit.features.orbit.OrbitMailHtml
import com.ai.assistance.operit.features.orbit.OrbitMailItem
import com.ai.assistance.operit.features.orbit.OrbitMailOutbox
import com.ai.assistance.operit.features.orbit.OrbitMailRoles
import com.ai.assistance.operit.features.orbit.OrbitMailSettings
import com.ai.assistance.operit.features.orbit.OrbitMailStore
import com.ai.assistance.operit.features.orbit.OrbitPostbox
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.LocaleUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.text.DateFormat
import java.util.Date

private const val TEXT_STEP = 20_000
/** How long pictures wait for the answer whether a mail is junk. */
private const val CLEAN_MS = 30_000L
/** How long a mail that comes back may take to be long enough for the place it was scrolled to. */
private const val PLACE_MS = 5_000L

/**
 * One mail to read. Nothing in it can act: its HTML is cleaned and drawn without scripts or network,
 * pictures on the web wait for the user (unless they set it otherwise), and a link says where it leads before it opens.
 * [role] is the folder it was opened from, when that is a known one.
 */
@Composable
internal fun OrbitMailReader(
    orbit: OrbitProfile, store: OrbitMailStore, box: OrbitPostbox, boxes: List<OrbitPostbox>, id: String, role: String?,
    onBack: () -> Unit, onConnect: () -> Unit, onWrite: (OrbitMailOutbox.Entry) -> Unit, onAsk: (OrbitMailContent, Boolean) -> Unit,
    onMove: (OrbitMailItem, String) -> Unit,
) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val item = remember(box.id, id) { store.find(box.id, id) }
    var attempt by remember { mutableIntStateOf(0) }
    var problem by remember(box.id, id) { mutableStateOf<Int?>(null) }
    val held = remember(box.id, id) { store.held(box.id, id) }
    val content by produceState(held, box.id, id, attempt, box.needsSignIn) {
        if (value != null) return@produceState
        problem = null
        try {
            value = store.open(box, id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("OrbitMailReader", "Could not open a mail: ${e.javaClass.simpleName}")
            problem = OrbitMailClient.problem(e)
        }
    }
    val mail = content
    // Junk never tells its sender by itself that somebody looked. One opened before may have become junk since, also
    // when the list it was opened from does not know yet: that is asked first.
    val loads = remember(orbit.id) { role != OrbitMailRoles.SPAM && OrbitMailSettings.loadsPictures(context, orbit.id) }
    var unread by rememberSaveable(box.id, id) { mutableStateOf(false) }
    // Opened is read, once, unless the user marks it themselves: marked unread again here, it stays so.
    var marked by rememberSaveable(box.id, id) { mutableStateOf(false) }
    LaunchedEffect(mail != null) {
        if (mail != null && !marked) {
            marked = true
            val new = item?.unread ?: mail.unread
            if (!OrbitMailSettings.marksRead(context, orbit.id)) unread = new
            else if (new) store.mark(box, listOf(id), read = true, quiet = true)
        }
    }
    // Colors as the sender chose them, on white, in a dark theme.
    var plain by rememberSaveable(box.id, id) { mutableStateOf(false) }
    val darkTheme = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val english = remember(context) { LocaleUtils.usesEnglishPrompt(context) }
    fun movable() = item ?: mail?.let {
        OrbitMailItem(id, box.id, it.from, it.to, it.subject, it.date, false, it.attachments.isNotEmpty(), "")
    }
    // A picture inside the text stays behind: what goes on is the text alone.
    fun bring(mail: OrbitMailContent) = mail.attachments
        .filterNot { file -> file.inline || file.cid?.let { mail.html.orEmpty().contains("cid:$it", ignoreCase = true) } == true }
        .map { OrbitMailOutbox.Bring(box.id, id, it.index, it.name, it.type, it.size) }
    /** Anything written from this mail goes on from the alias it came to. A draft gone on with has its signature in it. */
    fun write(entry: OrbitMailOutbox.Entry) = onWrite(entry.copy(from = mail?.let { OrbitMailClient.aliasOf(box, it) },
        signature = if (entry.replaces == null) OrbitMailSettings.signature(context, orbit.id, box.id) else null, unsigned = entry.replaces != null))

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OrbitCircleButton(orbitIcon("chevron-left"), stringResource(R.string.back), onBack)
            Spacer(Modifier.weight(1f))
            if (mailCanArchive(role)) OrbitCircleButton(orbitIcon("archive"), stringResource(R.string.orbit_mail_archive),
                { movable()?.let { onMove(it, OrbitMailRoles.ARCHIVE) } })
            else if (mailCanReturn(role)) OrbitCircleButton(orbitIcon("inbox"), stringResource(R.string.orbit_mail_to_inbox),
                { movable()?.let { onMove(it, OrbitMailRoles.INBOX) } })
            if (role != OrbitMailRoles.TRASH) {
                Spacer(Modifier.width(8.dp))
                OrbitCircleButton(orbitIcon("trash-2"), stringResource(R.string.orbit_mail_trash), { movable()?.let { onMove(it, OrbitMailRoles.TRASH) } })
            }
            Spacer(Modifier.width(8.dp))
            var menu by remember { mutableStateOf(false) }
            Box {
                OrbitCircleButton(orbitIcon("ellipsis"), stringResource(R.string.orbit_mail_more), { menu = true })
                OrbitDropdownMenu(menu, { menu = false }) {
                    MailMenuItem(if (unread) "mail-open" else "mail", stringResource(if (unread) R.string.orbit_mail_mark_read else R.string.orbit_mail_mark_unread),
                        enabled = mail != null) {
                        menu = false
                        unread = !unread
                        store.mark(box, listOf(id), read = !unread)
                    }
                    if (mail != null) MailMenuItem("bot", stringResource(R.string.orbit_mail_to_orbit, orbit.name)) {
                        menu = false
                        onAsk(mail, false)
                    }
                    if (darkTheme && mailCanDarken && mail?.html != null) MailMenuItem("sun",
                        stringResource(if (plain) R.string.orbit_mail_colors_dark else R.string.orbit_mail_colors_own)) { menu = false; plain = !plain }
                }
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberMailScroll())) {
            MailHead(mail, item, box)
            if (mail == null) {
                val stopped = problem
                if (stopped == null) OrbitDelayedSpinner()
                else {
                    val signIn = stopped == R.string.orbit_mail_err_sign_in
                    MailBanner("circle-alert", stringResource(stopped),
                        if (stopped == R.string.orbit_mail_err_gone) null
                        else stringResource(if (signIn) R.string.orbit_mail_sign_in else R.string.orbit_mail_retry)) { if (signIn) onConnect() else attempt++ }
                }
            } else {
                Assist(store, mail) { reply -> onAsk(mail, reply) }
                MailContent(orbit, box, mail, dark = darkTheme && !plain, darkTheme = darkTheme, pictures = loads && (mail === held || !mail.junk),
                    clean = if (mail === held) suspend { !store.junk(box, id) } else null,
                    onWriteTo = { to, subject -> write(mailEntry(box.id).copy(to = to, subject = subject)) })
            }
            Spacer(Modifier.height(24.dp))
        }
        if (mail != null) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (role == OrbitMailRoles.DRAFTS) BottomAction("pencil", stringResource(R.string.orbit_mail_draft_go_on), Modifier.weight(1f)) {
                write(mailEntry(box.id, body = mail.text, replaces = id, bring = bring(mail)).copy(to = mail.to, cc = mail.cc, bcc = mail.bcc, subject = mail.subject,
                    references = mail.references.ifEmpty { null }, inReplyTo = mail.references.trim().substringAfterLast(' ').ifEmpty { null }))
            } else {
                val others = remember(mail, boxes) {
                    val own = boxes.flatMapTo(HashSet()) { one -> (one.aliases + one.email).map { it.lowercase() } }
                    (OrbitMailClient.addresses(mail.from) + OrbitMailClient.addresses(mail.to) + OrbitMailClient.addresses(mail.cc))
                        .mapTo(HashSet()) { it.address.lowercase() }.count { it !in own }
                }
                BottomAction("reply", stringResource(R.string.orbit_mail_reply), Modifier.weight(1f)) {
                    write(mailEntry(box.id, OrbitMailClient.reply(box, mail, all = false, english = english)))
                }
                if (others > 1) BottomAction("reply-all", stringResource(R.string.orbit_mail_reply_all), Modifier.weight(1f)) {
                    write(mailEntry(box.id, OrbitMailClient.reply(box, mail, all = true, english = english)))
                }
                BottomAction("forward", stringResource(R.string.orbit_mail_forward), Modifier.weight(1f)) {
                    write(mailEntry(box.id, OrbitMailClient.forward(mail, english), bring = bring(mail)))
                }
            }
        }
    }
}

@Composable
private fun BottomAction(icon: String, text: String, modifier: Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier.heightIn(min = 48.dp)) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(orbitIcon(icon), null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * How far a mail is scrolled. When the mail comes back (from its ball, or after a turn of the phone), its page
 * is drawn anew and short at first: it goes back to its place once it is long enough, unless the user scrolls.
 */
@Composable
internal fun rememberMailScroll(): ScrollState {
    val scroll = rememberScrollState()
    val place = rememberSaveable { intArrayOf(0) }
    LaunchedEffect(scroll) {
        val wanted = place[0]
        // Until the page is laid out the state still says the old place, and then as much as the short page allows.
        if (wanted > 0) withTimeoutOrNull(PLACE_MS) {
            snapshotFlow { scroll.isScrollInProgress || scroll.maxValue in wanted until Int.MAX_VALUE }.first { it }
            if (!scroll.isScrollInProgress) scroll.scrollTo(wanted)
        }
        snapshotFlow { scroll.value }.collect { place[0] = it }
    }
    return scroll
}

/** Subject, sender and time; a tap on the sender shows every address in full. */
@Composable
internal fun MailHead(mail: OrbitMailContent?, item: OrbitMailItem?, box: OrbitPostbox) {
    val context = LocalContext.current
    val subject = mail?.subject ?: item?.subject ?: ""
    val from = mail?.from ?: item?.from ?: ""
    val to = mail?.to ?: item?.to ?: ""
    val date = mail?.date ?: item?.date ?: 0L
    if (mail == null && item == null) return
    var full by rememberSaveable { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    SelectionContainer {
        Text(subject.ifBlank { stringResource(R.string.orbit_mail_no_subject) }, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp).semantics { heading() },
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClickLabel = stringResource(if (full) R.string.orbit_mail_details_hide else R.string.orbit_mail_details)) { full = !full }
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val name = remember(from) { OrbitMailClient.nameOf(from) }
        val address = remember(from) { OrbitMailClient.addressOf(from) }
        MailMark(name)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // The address always stands beside the name: a name can be anything.
            if (address.isNotEmpty() && address != name) Text(address, style = MaterialTheme.typography.bodySmall, color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Text(mailTime(context, date), style = MaterialTheme.typography.labelMedium, color = quiet)
        Icon(orbitIcon(if (full) "chevron-up" else "chevron-down"), null, Modifier.padding(start = 4.dp).size(16.dp), tint = quiet)
    }
    if (full) SelectionContainer {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            listOfNotNull(
                R.string.orbit_mail_field_from to from,
                R.string.orbit_mail_field_to to to,
                mail?.cc?.takeIf { it.isNotBlank() }?.let { R.string.orbit_mail_field_cc to it },
                mail?.bcc?.takeIf { it.isNotBlank() }?.let { R.string.orbit_mail_field_bcc to it },
                mail?.replyTo?.takeIf { it.isNotBlank() && OrbitMailClient.addressOf(it) != OrbitMailClient.addressOf(from) }?.let { R.string.orbit_mail_field_reply_to to it },
                R.string.orbit_mail_field_date to if (date > 0L) DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT).format(Date(date)) else "",
                R.string.orbit_mail_field_box to box.email,
            ).filter { it.second.isNotBlank() }.forEach { (label, value) ->
                Text(stringResource(R.string.orbit_mail_field, stringResource(label), value), style = MaterialTheme.typography.bodySmall, color = quiet)
            }
        }
    }
}

/**
 * The mail itself: its text or page, what was left out of it, and its files. [pictures]: those on the web load by
 * themselves, once [clean], when there is one, answered that they may; it is asked only when there are any. The page
 * is there from the start and stays: its pictures come into it, or on a no wait for the user.
 */
@Composable
private fun MailContent(orbit: OrbitProfile, box: OrbitPostbox, mail: OrbitMailContent, dark: Boolean, darkTheme: Boolean, pictures: Boolean, clean: (suspend () -> Boolean)?,
    onWriteTo: (String, String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var asked by rememberSaveable(mail.id) { mutableStateOf(false) }
    /** [clean] answered no, or not in time. */
    var refused by remember(mail.id) { mutableStateOf(false) }
    val remote = asked || pictures
    // The page could not be drawn: the text says the same.
    var asText by rememberSaveable(mail.id) { mutableStateOf(mail.html == null) }
    val fold = stringResource(R.string.orbit_mail_quote_fold)
    val page by produceState<OrbitMailHtml.Page?>(null, mail, remote, fold) {
        val html = mail.html ?: return@produceState
        try {
            value = withContext(Dispatchers.Default) { OrbitMailHtml.page(html, remote, fold) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("OrbitMailReader", "Could not prepare a mail: ${e.javaClass.simpleName}")
            asText = true
        }
    }
    var link by remember { mutableStateOf<String?>(null) }
    val shown = page
    if (!asText && shown == null) {
        OrbitDelayedSpinner()
        return
    }
    val inside = remember(mail.id) {
        OrbitMailPictures(context.applicationContext, orbit.id, box, mail.id, scope) {
            (asked || clean == null || withTimeoutOrNull(CLEAN_MS) { clean() } == true).also { if (!it) refused = true }
        }
    }
    if (!asText && shown != null && !asked && (refused || !pictures && shown.blocked > 0)) MailBanner("image-off", stringResource(R.string.orbit_mail_pictures_hidden),
        stringResource(R.string.orbit_mail_pictures_show)) {
        asked = true
        if (refused) inside.askAgain()
    }
    if (!asText && shown != null) {
        // Where the web view cannot turn a mail dark, it stays the white page it was made as.
        val paper = darkTheme && !(dark && mailCanDarken)
        // Shown after a no, the same page asks for its pictures anew.
        key(refused && asked) {
            OrbitMailBody(shown, inside, dark && mailCanDarken,
                Modifier.fillMaxWidth().padding(horizontal = if (paper) 8.dp else 16.dp, vertical = 8.dp)
                    .then(if (paper) Modifier.clip(RoundedCornerShape(16.dp)).background(Color.White).padding(8.dp) else Modifier),
                onLink = { url ->
                    if (url.startsWith("mailto:", true)) runCatching { MailTo.parse(url) }.getOrNull()?.let { onWriteTo(it.to.orEmpty(), it.subject.orEmpty()) }
                    else link = url
                }, onBroken = { asText = true })
        }
    } else MailText(mail.text) { link = it }
    if (mail.truncated) Text(stringResource(R.string.orbit_mail_truncated), Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val files = mail.attachments.filter { file -> !file.inline && (file.cid == null || shown == null || file.cid !in shown.inside.values) }
    if (files.isNotEmpty()) MailFiles(orbit, box, mail.id, files)
    link?.let { url -> LinkDialog(url, shown?.masked.orEmpty()) { link = null } }
}

/** A tapped link says where it leads; a mail's words can claim another site. */
@Composable
internal fun LinkDialog(url: String, masked: Map<String, String>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val opener = LocalUriHandler.current
    val phone = url.startsWith("tel:", true)
    val site = if (phone) Uri.decode(url.substring(4)) else OrbitMailHtml.hostOf(url)
    if (site == null) {
        LaunchedEffect(url) { onDismiss() }
        return
    }
    // The web view writes an address its own way; both are compared as addresses.
    val claims = remember(url, masked) { masked.entries.firstOrNull { it.key == url || (it.key.toHttpUrlOrNull() ?: 0) == url.toHttpUrlOrNull() }?.value }
    OrbitDialog(
        onDismissRequest = onDismiss,
        title = stringResource(if (phone) R.string.orbit_mail_link_call else R.string.orbit_mail_link_title),
        text = {
            if (claims != null) {
                Text(stringResource(R.string.orbit_mail_link_masked, claims, site), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(10.dp))
            }
            Text(site, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            if (!phone) {
                Spacer(Modifier.height(4.dp))
                Text(url.take(600), style = MaterialTheme.typography.bodySmall, maxLines = 6, overflow = TextOverflow.Ellipsis)
            }
        },
        confirmButton = {
            OrbitDialogAction(onClick = {
                onDismiss()
                val opened = runCatching { if (phone) context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse(url))) else opener.openUri(url) }.isSuccess
                if (!opened) Toast.makeText(context, R.string.orbit_file_no_app, Toast.LENGTH_SHORT).show()
            }, destructive = claims != null) { Text(stringResource(if (phone) R.string.orbit_mail_link_dial else R.string.orbit_mail_link_open)) }
        },
        dismissButton = {
            OrbitDialogAction(onClick = { onDismiss(); copyMailText(context, if (phone) site else url) }, secondary = true) { Text(stringResource(R.string.orbit_mail_copy)) }
            OrbitDialogAction(onClick = onDismiss, secondary = true) { Text(stringResource(R.string.cancel)) }
        },
    )
}

private fun copyMailText(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("", text))
    // Android 13 says it itself.
    if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.orbit_mail_copied, Toast.LENGTH_SHORT).show()
}

private val WEB_ADDRESS = Regex("https?://[^\\s<>\"'，。；！？（）【】《》「」、]+", RegexOption.IGNORE_CASE)

/** A mail without a page of its own, or one whose page cannot be drawn: its words, with web addresses to tap. */
@Composable
internal fun MailText(text: String, onLink: (String) -> Unit) {
    var upTo by rememberSaveable { mutableIntStateOf(TEXT_STEP) }
    val colors = MaterialTheme.colorScheme
    val handler = remember(onLink) { object : UriHandler { override fun openUri(uri: String) = onLink(uri) } }
    // In pieces at line ends: one very long text would take the page too long to lay out.
    val pieces = remember(text, upTo) { mailPieces(text.take(upTo)) }
    CompositionLocalProvider(LocalUriHandler provides handler) {
        SelectionContainer {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                if (text.isBlank()) Text(stringResource(R.string.orbit_mail_no_text), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                else pieces.forEach { MailPieceText(it) }
            }
        }
    }
    if (text.length > upTo) TextButton(onClick = { upTo += 2 * TEXT_STEP }, Modifier.padding(horizontal = 12.dp)) { Text(stringResource(R.string.orbit_mail_read_on)) }
}

@Composable
private fun MailPieceText(piece: String) {
    val colors = MaterialTheme.colorScheme
    Text(remember(piece, colors.primary, colors.onSurfaceVariant) { mailText(piece, colors.primary, colors.onSurfaceVariant) }, style = MaterialTheme.typography.bodyLarge)
}

/** One of the [mailPieces] of a mail, for a list that lays them out as they show. */
@Composable
internal fun MailPiece(piece: String, onLink: (String) -> Unit) {
    val handler = remember { object : UriHandler { override fun openUri(uri: String) = onLink(uri) } }
    CompositionLocalProvider(LocalUriHandler provides handler) {
        SelectionContainer(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) { MailPieceText(piece) }
    }
}

internal fun mailPieces(text: String, size: Int = 3_000): List<String> {
    val pieces = mutableListOf<String>()
    var at = 0
    while (at < text.length) {
        val cut = if (text.length - at <= size) text.length
            else text.lastIndexOf('\n', at + size).takeIf { it > at } ?: (at + size)
        pieces += text.substring(at, cut)
        at = if (cut < text.length && text[cut] == '\n') cut + 1 else cut
    }
    return pieces
}

private fun mailText(text: String, accent: Color, quiet: Color): AnnotatedString = buildAnnotatedString {
    val style = TextLinkStyles(SpanStyle(color = accent, textDecoration = TextDecoration.Underline))
    fun line(line: String) {
        var at = 0
        WEB_ADDRESS.findAll(line).forEach { match ->
            append(line, at, match.range.first)
            val url = match.value.trimEnd('.', ',', ')', ';', ':', '!', '?')
            withLink(LinkAnnotation.Url(url, style)) { append(url) }
            at = match.range.first + url.length
        }
        append(line, at, line.length)
    }
    text.split('\n').forEachIndexed { index, line ->
        if (index > 0) append('\n')
        // The quoted original steps back.
        if (line.startsWith(">")) withStyle(SpanStyle(color = quiet)) { line(line) } else line(line)
    }
}

@Composable
private fun MailFiles(orbit: OrbitProfile, box: OrbitPostbox, mail: String, files: List<OrbitMailAttachment>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(mail) { mutableStateOf(emptySet<Int>()) }
    val fetched = remember(mail) { HashMap<Int, File>() }
    var saving by rememberSaveable(mail) { mutableStateOf<Int?>(null) }
    fun fetch(file: OrbitMailAttachment, then: suspend (File) -> Unit) {
        if (file.index in busy) return
        busy = busy + file.index
        scope.launch {
            try {
                val local = fetched[file.index]?.takeIf { it.isFile }
                    ?: OrbitMailClient.attachment(context, orbit.id, box, mail, file.index, OrbitMailClient.openedFiles(context)).also { fetched[file.index] = it }
                then(local)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitMailReader", "Could not fetch a file: ${e.javaClass.simpleName}")
                Toast.makeText(context, context.getString(R.string.orbit_mail_failed, context.getString(R.string.orbit_mail_fail_file),
                    context.getString(OrbitMailClient.problem(e))), Toast.LENGTH_LONG).show()
            } finally {
                busy = busy - file.index
            }
        }
    }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val file = files.firstOrNull { it.index == saving }
        saving = null
        if (uri != null && file != null) fetch(file) { local ->
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openOutputStream(uri, "w")).use { out -> local.inputStream().use { it.copyTo(out) } }
            }
            Toast.makeText(context, R.string.orbit_mail_file_saved, Toast.LENGTH_SHORT).show()
        }
    }
    Text(stringResource(R.string.orbit_mail_files, files.size), Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        files.forEach { file ->
            Surface(onClick = { fetch(file) { local -> openOrbitFile(context, file.type) { local } } }, shape = RoundedCornerShape(18.dp),
                color = settingsCardColor(false), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.heightIn(min = 56.dp).padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(orbitIcon(orbitFileIcon(file.name)), null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text(file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                        if (file.size > 0) Text(Formatter.formatShortFileSize(context, file.size), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        if (file.index in busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        else IconButton(onClick = { saving = file.index; runCatching { saver.launch(file.name) }.onFailure { saving = null } }) {
                            Icon(orbitIcon("download"), stringResource(R.string.orbit_mail_file_save), Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

/**
 * What a model can do with this mail. It is summed up or translated right here, in words that stay on this page;
 * to write a reply ([onAsk] with true) or to ask something, the mail goes to Orbit in the chat. What it wrote once is
 * shown again from the [store]; only the user has it written anew.
 */
@Composable
private fun Assist(store: OrbitMailStore, mail: OrbitMailContent, onAsk: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ask by rememberSaveable(mail.id) { mutableStateOf<OrbitMailAssist.Ask?>(null) }
    var answer by rememberSaveable(mail.id) { mutableStateOf<String?>(null) }
    var failed by rememberSaveable(mail.id) { mutableStateOf(false) }
    var job by remember(mail.id) { mutableStateOf<Job?>(null) }
    fun run(what: OrbitMailAssist.Ask, anew: Boolean = false) {
        job?.cancel()
        failed = false
        val now = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                answer = OrbitMailAssist.run(context, store, mail, what, anew)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitMailReader", "The model could not work on a mail: ${e.javaClass.simpleName}")
                // What it wrote before is still there to read.
                if (answer == null) failed = true
                else Toast.makeText(context, R.string.orbit_mail_ai_failed, Toast.LENGTH_LONG).show()
            } finally {
                if (job === coroutineContext[Job]) job = null
            }
        }
        job = now
        now.start()
    }
    fun close() { job?.cancel(); job = null; ask = null; answer = null; failed = false }

    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        fun toggle(what: OrbitMailAssist.Ask) {
            val on = ask == what
            close()
            if (!on) { ask = what; run(what) }
        }
        AssistChip("sparkles", stringResource(R.string.orbit_mail_ai_summary), ask == OrbitMailAssist.Ask.SUMMARY) { toggle(OrbitMailAssist.Ask.SUMMARY) }
        AssistChip("languages", stringResource(R.string.orbit_mail_ai_translate), ask == OrbitMailAssist.Ask.TRANSLATE) { toggle(OrbitMailAssist.Ask.TRANSLATE) }
        AssistChip("pen-line", stringResource(R.string.orbit_mail_ai_reply)) { onAsk(true) }
        AssistChip("message-circle-question", stringResource(R.string.orbit_mail_ai_question)) { onAsk(false) }
    }
    val what = ask ?: return
    Surface(shape = RoundedCornerShape(20.dp), color = settingsCardColor(false), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(14.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
            val said = answer
            // Its links are not followed from here: the mail could have put them into its mouth. While it is written
            // anew, the words of before stay, and nothing on the page moves.
            if (said != null) OrbitMarkdownText(said, Modifier.fillMaxWidth(), links = false)
            when {
                job != null -> Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.orbit_mail_ai_working), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { if (said == null) close() else { job?.cancel(); job = null } }) { Text(stringResource(R.string.orbit_mail_ai_stop)) }
                }
                // The buttons go under the note where there is no room beside it.
                said != null -> FlowRow(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.orbit_mail_ai_note), Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row {
                        TextButton(onClick = { run(what, anew = true) }) { Text(stringResource(R.string.orbit_mail_ai_again)) }
                        TextButton(onClick = { copyMailText(context, said) }) { Text(stringResource(R.string.orbit_mail_copy)) }
                    }
                }
                // It failed, or the page went away before the answer came. A model costs money: only the user asks it again.
                else -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(if (failed) R.string.orbit_mail_ai_failed else R.string.orbit_mail_ai_left), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { run(what) }) { Text(stringResource(R.string.orbit_mail_retry)) }
                }
            }
        }
    }
}

@Composable
private fun AssistChip(icon: String, label: String, on: Boolean = false, onClick: () -> Unit) =
    Surface(onClick = onClick, shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.primary.copy(alpha = if (on) 0.22f else 0.10f)) {
        Row(Modifier.heightIn(min = 40.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(orbitIcon(icon), null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
