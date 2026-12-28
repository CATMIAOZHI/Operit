package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitMailBox
import com.ai.assistance.operit.features.orbit.OrbitMailClient
import com.ai.assistance.operit.features.orbit.OrbitMailFile
import com.ai.assistance.operit.features.orbit.OrbitMailOutbox
import com.ai.assistance.operit.features.orbit.OrbitMailSettings
import com.ai.assistance.operit.features.orbit.OrbitMailStore
import com.ai.assistance.operit.features.orbit.OrbitPostbox
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Writes the mail [id] of the outbox: a new one, a reply, or a draft to go on with. Every change is kept
 * as a draft by itself; only the send button sends, and that can still be taken back for a moment.
 */
@Composable
internal fun OrbitMailWriter(outbox: OrbitMailOutbox, store: OrbitMailStore, boxes: List<OrbitPostbox>, id: String, onDrafts: () -> Unit, onClose: () -> Unit) {
    OrbitPageBack(onBack = onClose)
    DisposableEffect(outbox, id) {
        outbox.opened(id)
        onDispose { outbox.closed(id) }
    }
    val loaded by produceState<Result<OrbitMailOutbox.Entry?>?>(null, id) {
        value = try { Result.success(outbox.get(id)) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
    }
    val first = loaded?.getOrNull()
    // One on its way is taken back before it can be written on: changed here, it would go out twice. The
    // page under this one says how it stands and has the button for that.
    val going = first != null && (first.state == OrbitMailOutbox.State.WAITING || first.state == OrbitMailOutbox.State.SENDING)
    val active = LocalOrbitPageActive.current
    LaunchedEffect(going, active) { if (going && active) onClose() }
    if (first == null || going) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
            OrbitPageHeader(stringResource(R.string.orbit_mail_write), onClose, Modifier.padding(start = 20.dp, end = 16.dp, top = 8.dp))
            if (loaded == null) OrbitDelayedSpinner()
            else if (!going) MailEmpty(stringResource(R.string.orbit_mail_draft_gone))
        }
    } else Writer(outbox, store, boxes, first, onDrafts, onClose)
}

@Composable
private fun Writer(outbox: OrbitMailOutbox, store: OrbitMailStore, boxes: List<OrbitPostbox>, first: OrbitMailOutbox.Entry, onDrafts: () -> Unit,
    onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entry by remember { mutableStateOf(first) }
    var body by remember { mutableStateOf(TextFieldValue(first.body, TextRange(first.body.length))) }
    var copies by rememberSaveable { mutableStateOf(first.cc.isNotBlank() || first.bcc.isNotBlank()) }
    var quoteOpen by rememberSaveable { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var adding by remember { mutableIntStateOf(0) }
    var askSubject by remember { mutableStateOf(false) }
    var askDelete by remember { mutableStateOf(false) }
    /** The mailbox whose aliases are being added and removed. */
    var aliasesOf by rememberSaveable { mutableStateOf<String?>(null) }
    /** [byUser]: a change worth keeping as a draft. */
    fun change(byUser: Boolean = true, to: (OrbitMailOutbox.Entry) -> OrbitMailOutbox.Entry) {
        if (sending) return
        entry = to(entry)
        if (byUser) { problem = null; outbox.edit(entry) } else outbox.begin(entry)
    }
    val limit = Formatter.formatShortFileSize(context, OrbitMailBox.MAX_FILES_BYTES)
    val unkept by outbox.unkept.collectAsState()
    // Worked out once for the three address fields: it takes every mail in the lists apart.
    val people by produceState(emptyList<String>(), store) { value = withContext(Dispatchers.Default) { store.people() } }
    fun room() = OrbitMailBox.MAX_FILES_BYTES - entry.files.sumOf { it.file.length() }

    // Files of the mail passed on, fetched one after the other; one that fails waits for another try.
    var fetching by remember { mutableStateOf<OrbitMailOutbox.Bring?>(null) }
    var unfetched by remember { mutableStateOf(emptySet<OrbitMailOutbox.Bring>()) }
    LaunchedEffect(entry.bring, unfetched) {
        val next = entry.bring.firstOrNull { it !in unfetched } ?: return@LaunchedEffect
        fetching = next
        try {
            check(next.size <= room()) { "Too large" }
            val file = outbox.fetch(entry.id, next)
            if (file.file.length() > room()) { file.file.delete(); error("Too large") }
            change(byUser = false) { it.copy(files = it.files + file, bring = it.bring - next) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("OrbitMailWriter", "Could not fetch a file to pass on: ${e.javaClass.simpleName}")
            unfetched = unfetched + next
        } finally {
            fetching = null
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        adding++
        scope.launch {
            try {
                for (uri in uris) {
                    val file = try {
                        withContext(Dispatchers.IO) { takeFile(context, outbox, entry.id, uri, room()) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problem = context.getString(R.string.orbit_mail_file_unreadable)
                        continue
                    }
                    if (file == null) { problem = context.getString(R.string.orbit_mail_files_too_large, limit); break }
                    val kept = problem
                    change { it.copy(files = it.files + file) }
                    problem = kept
                }
            } finally {
                adding--
            }
        }
    }

    fun send(withoutSubject: Boolean = false) {
        if (sending) return
        fun wrong(text: Int) { problem = context.getString(text) }
        val composed = try {
            entry.composed()
        } catch (e: IllegalArgumentException) {
            copies = copies || entry.cc.isNotBlank() || entry.bcc.isNotBlank()
            return wrong(R.string.orbit_mail_bad_address)
        }
        val box = boxes.firstOrNull { it.id == entry.box }
        when {
            composed.recipients == 0 -> return wrong(R.string.orbit_mail_no_recipient)
            composed.recipients > OrbitMailBox.MAX_RECIPIENTS -> { problem = context.getString(R.string.orbit_mail_many_recipients, OrbitMailBox.MAX_RECIPIENTS); return }
            box == null -> return wrong(R.string.orbit_mail_send_no_box)
            !box.sendsFrom(entry.from) -> return wrong(R.string.orbit_mail_send_no_alias)
            entry.bring.isNotEmpty() || adding > 0 -> return wrong(R.string.orbit_mail_files_wait)
            entry.subject.isBlank() && !withoutSubject -> { askSubject = true; return }
        }
        problem = null
        sending = true
        scope.launch {
            try {
                outbox.send(entry)
                onClose()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitMailWriter", "Could not put a mail in the outbox: ${e.javaClass.simpleName}")
                sending = false
                outbox.edit(entry)
                wrong(R.string.orbit_mail_send_failed)
            }
        }
    }

    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(colors.background).statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OrbitCircleButton(orbitIcon("chevron-left"), stringResource(R.string.back), onClose)
            Spacer(Modifier.width(14.dp))
            Text(stringResource(R.string.orbit_mail_write), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            OrbitCircleButton(orbitIcon("trash-2"), stringResource(R.string.orbit_mail_draft_delete), { if (entry.blank) onClose() else askDelete = true })
            Spacer(Modifier.width(8.dp))
            OrbitCircleButton(orbitIcon("paperclip"), stringResource(R.string.orbit_mail_file_add), { runCatching { picker.launch(arrayOf("*/*")) } })
            Spacer(Modifier.width(8.dp))
            Surface(onClick = { send() }, enabled = !sending, shape = RoundedCornerShape(50), color = colors.onSurface, contentColor = colors.surface,
                shadowElevation = 3.dp, modifier = Modifier.size(52.dp).alpha(if (sending) 0.5f else 1f)) {
                Box(contentAlignment = Alignment.Center) { Icon(orbitIcon("send-horizontal"), stringResource(R.string.orbit_mail_send), Modifier.size(24.dp)) }
            }
        }
        // Above what scrolls: the button that led to it is here too.
        problem?.let {
            Text(it, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Assertive },
                style = MaterialTheme.typography.bodyMedium, color = colors.error)
        }
        // With the way to make room; this mail stays as it is meanwhile.
        if (entry.id in unkept) MailBanner("circle-alert", stringResource(R.string.orbit_mail_draft_not_kept), stringResource(R.string.orbit_mail_drafts_manage), onDrafts)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            // Why it is still here, when it was sent before; not once its sender is put right.
            val fixed = OrbitMailOutbox.senderFixed(first, entry) || aliasBack(first, boxes)
            if (problem == null && (first.state == OrbitMailOutbox.State.UNKNOWN || first.state == OrbitMailOutbox.State.FAILED && !fixed))
                MailBanner("circle-alert", mailStateText(first), null) { }
            // What it answers and the draft it was opened from are mails of the other mailbox, and mean nothing (or another mail) in this one.
            // It gets the signature of the other mailbox too, unless it goes without one.
            fun from(box: String, alias: String?) {
                if (box != entry.box) change {
                    it.copy(box = box, from = alias, answerId = null, replaces = null,
                        signature = if (it.unsigned) null else OrbitMailSettings.signature(context, store.orbitId, box))
                }
                else if (alias != entry.from) change { it.copy(from = alias) }
            }
            if (boxes.size > 1 || boxes.none { it.id == entry.box } || boxes.any { it.takesAliases }) FromRow(boxes, entry.box, entry.from, onAliases = { aliasesOf = it }, onPick = ::from)
            boxes.firstOrNull { it.id == aliasesOf }?.let { box ->
                AliasDialog(box, add = { alias -> outbox.setAlias(box.id, alias, there = true); problem = null; from(box.id, alias) },
                    remove = { alias -> outbox.setAlias(box.id, alias, there = false) }, onClose = { aliasesOf = null })
            }
            AddressRow(stringResource(R.string.orbit_mail_field_to), entry.to, people, focus = first.to.isBlank(),
                trailing = {
                    if (!copies) TextButton(onClick = { copies = true }) { Text(stringResource(R.string.orbit_mail_copies)) }
                }) { value -> change { it.copy(to = value) } }
            if (copies) {
                AddressRow(stringResource(R.string.orbit_mail_field_cc), entry.cc, people) { value -> change { it.copy(cc = value) } }
                AddressRow(stringResource(R.string.orbit_mail_field_bcc), entry.bcc, people) { value -> change { it.copy(bcc = value) } }
            }
            FieldRow(stringResource(R.string.orbit_mail_field_subject)) { label ->
                BasicTextField(entry.subject, { value -> change { it.copy(subject = value.replace('\n', ' ').take(500)) } },
                    Modifier.weight(1f).semantics { contentDescription = label }, singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface, fontWeight = FontWeight.Medium),
                    cursorBrush = SolidColor(colors.primary), keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
            }
            if (entry.files.isNotEmpty() || entry.bring.isNotEmpty() || adding > 0) Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                entry.files.forEach { file ->
                    FileRow(file.name, Formatter.formatShortFileSize(context, remember(file) { file.file.length() }), busy = false, onRetry = null) {
                        change { it.copy(files = it.files - file) }
                        scope.launch(Dispatchers.IO) { file.file.delete() }
                    }
                }
                entry.bring.forEach { bring ->
                    val stopped = bring in unfetched
                    val large = bring.size > room()
                    FileRow(bring.name, if (stopped) stringResource(if (large) R.string.orbit_mail_files_too_large else R.string.orbit_mail_file_not_fetched, limit)
                        else Formatter.formatShortFileSize(context, bring.size), busy = !stopped,
                        onRetry = if (stopped && !large) ({ unfetched = unfetched - bring }) else null) { change { it.copy(bring = it.bring - bring) } }
                }
                if (adding > 0) CircularProgressIndicator(Modifier.padding(8.dp).size(20.dp), strokeWidth = 2.dp)
            }
            val bodyLabel = stringResource(R.string.orbit_mail_body)
            Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
                if (body.text.isEmpty()) Text(bodyLabel, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { if (first.to.isNotBlank()) runCatching { focus.requestFocus() } }
                BasicTextField(body, { value ->
                    if (value.text.length <= OrbitMailOutbox.MAX_BODY && !sending) {
                        val typed = value.text != body.text
                        body = value
                        if (typed) change { it.copy(body = value.text) }
                    }
                }, Modifier.fillMaxWidth().heightIn(min = 180.dp).focusRequester(focus).semantics { contentDescription = bodyLabel },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
            }
            entry.signature?.let { signature ->
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(signature, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                    IconButton(onClick = { change { it.copy(signature = null, unsigned = true) } }) {
                        Icon(orbitIcon("x"), stringResource(R.string.orbit_mail_signature_remove), Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                    }
                }
            }
            entry.quote?.let { quote ->
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { quoteOpen = !quoteOpen }) {
                        Icon(orbitIcon(if (quoteOpen) "chevron-up" else "chevron-down"), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.orbit_mail_quote_with))
                    }
                    TextButton(onClick = { change { it.copy(quote = null) } }) { Text(stringResource(R.string.orbit_mail_quote_remove), color = colors.onSurfaceVariant) }
                }
                if (quoteOpen) Text(quote.take(4_000) + if (quote.length > 4_000) "\n…" else "", Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            Spacer(Modifier.padding(bottom = 24.dp))
        }
    }
    if (askSubject) OrbitConfirmDialog(stringResource(R.string.orbit_mail_no_subject_title), confirmLabel = stringResource(R.string.orbit_mail_send_anyway),
        onConfirm = { askSubject = false; send(withoutSubject = true) }, onDismiss = { askSubject = false })
    if (askDelete) OrbitConfirmDialog(stringResource(R.string.orbit_mail_delete_title), message = stringResource(R.string.orbit_mail_delete_text),
        confirmLabel = stringResource(R.string.orbit_mail_draft_delete), destructive = true, onDismiss = { askDelete = false }, onConfirm = {
            askDelete = false
            sending = true
            scope.launch {
                runCatching { outbox.delete(entry.id) }.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                onClose()
            }
        })
}

/** Copies a picked file into the mail's folder; null when there is no [room] for it. */
private fun takeFile(context: Context, outbox: OrbitMailOutbox, entryId: String, uri: Uri, room: Long): OrbitMailFile? {
    val resolver = context.contentResolver
    val name = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    val file: File = outbox.newFile(entryId, name)
    var done = false
    try {
        checkNotNull(resolver.openInputStream(uri)) { "Nothing to read" }.use { input ->
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > room) return null
                    out.write(buffer, 0, n)
                }
            }
        }
        done = true
    } finally {
        if (!done) file.parentFile?.deleteRecursively()
    }
    return OrbitMailFile(name.take(200), resolver.getType(uri) ?: "application/octet-stream", file)
}

@Composable
private fun FieldRow(label: String, content: @Composable androidx.compose.foundation.layout.RowScope.(String) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.padding(end = 8.dp).widthIn(min = 52.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content(label)
    }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
}

@Composable
private fun FromRow(boxes: List<OrbitPostbox>, box: String, from: String?, onAliases: (String) -> Unit, onPick: (String, String?) -> Unit) =
    FieldRow(stringResource(R.string.orbit_mail_field_from)) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.weight(1f)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button) { open = true }.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(boxes.firstOrNull { it.id == box }?.let { from ?: it.email } ?: stringResource(R.string.orbit_mail_from_choose), Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(orbitIcon("chevron-down"), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OrbitDropdownMenu(open, { open = false }) {
            boxes.forEach { one ->
                (listOf(null) + one.aliases).forEach { alias ->
                    DropdownMenuItem(text = {
                        Column {
                            Text(alias ?: one.email)
                            if (alias != null) Text(stringResource(R.string.orbit_mail_alias), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }, onClick = { open = false; onPick(one.id, alias) },
                        trailingIcon = { if (one.id == box && alias.equals(from, true)) Icon(orbitIcon("check"), stringResource(R.string.orbit_mail_state_picked), Modifier.size(18.dp)) })
                }
                if (one.takesAliases) DropdownMenuItem(text = {
                    Column {
                        Text(stringResource(R.string.orbit_mail_aliases))
                        if (boxes.count { it.takesAliases } > 1) Text(one.email, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }, onClick = { open = false; onAliases(one.id) }, leadingIcon = { Icon(orbitIcon("pencil"), null, Modifier.size(20.dp)) })
            }
        }
    }
}

/** The other addresses the mailbox [box] can send from, as the user names them: Outlook does not list them to the app. */
@Composable
private fun AliasDialog(box: OrbitPostbox, add: suspend (String) -> Unit, remove: suspend (String) -> Unit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var typed by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun run(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitMailWriter", "Could not change the aliases: ${e.javaClass.simpleName}")
                problem = R.string.orbit_mail_alias_not_saved
            } finally {
                busy = false
            }
        }
    }
    OrbitDialog(onDismissRequest = onClose, title = stringResource(R.string.orbit_mail_aliases_title), dismissEnabled = !busy, text = {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.orbit_mail_aliases_text, box.email))
            if (box.aliases.isNotEmpty()) Column {
                box.aliases.forEach { alias ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(alias, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        IconButton(onClick = { run { remove(alias) } }, enabled = !busy) {
                            Icon(orbitIcon("trash-2"), stringResource(R.string.orbit_mail_alias_remove, alias), Modifier.size(20.dp))
                        }
                    }
                }
            }
            OutlinedTextField(typed, { typed = it.take(254); problem = null }, Modifier.fillMaxWidth(), singleLine = true, isError = problem != null,
                label = { Text(stringResource(R.string.orbit_mail_alias_address)) }, supportingText = problem?.let { { Text(stringResource(it)) } },
                shape = RoundedCornerShape(20.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false))
        }
    }, confirmButton = {
        OrbitDialogAction(enabled = typed.isNotBlank() && !busy, onClick = {
            val alias = runCatching { OrbitMailBox.single(typed.trim()).address }.getOrNull()
            when {
                alias == null -> problem = R.string.orbit_mail_alias_bad
                box.web?.owns(alias) == true -> problem = R.string.orbit_mail_alias_known
                else -> run { add(alias); onClose() }
            }
        }) { Text(stringResource(R.string.orbit_mail_alias_add)) }
    }, dismissButton = { OrbitDialogAction(onClick = onClose, enabled = !busy, secondary = true) { Text(stringResource(R.string.orbit_mail_aliases_close)) } })
}

/** Addresses, separated by commas; people the user has mail with are suggested while one is typed. */
@Composable
private fun AddressRow(label: String, value: String, people: List<String>, focus: Boolean = false, trailing: @Composable () -> Unit = {}, onChange: (String) -> Unit) {
    var field by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    var focused by remember { mutableStateOf(false) }
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (focus) runCatching { requester.requestFocus() } }
    FieldRow(label) {
        BasicTextField(field, { next ->
            val typed = next.text != field.text
            field = next.copy(text = next.text.replace('\n', ' '))
            if (typed) onChange(field.text)
        }, Modifier.weight(1f).padding(vertical = 14.dp).focusRequester(requester).onFocusChanged { focused = it.isFocused }.semantics { contentDescription = label },
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface), cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false), maxLines = 4)
        trailing()
    }
    val begun = field.text.substring(field.text.lastIndexOfAny(charArrayOf(',', '，', ';', '；', '、')) + 1).trim()
    val found = remember(begun, people) {
        if (begun.isEmpty()) emptyList()
        else people.asSequence().filter { it.contains(begun, ignoreCase = true) && OrbitMailClient.addressOf(it) != begun }.take(4).toList()
    }
    if (focused) found.forEach { person ->
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) {
            val head = field.text.dropLast(field.text.length - (field.text.lastIndexOfAny(charArrayOf(',', '，', ';', '；', '、')) + 1)).trimEnd()
            val text = (if (head.isEmpty()) "" else "$head ") + person + ", "
            field = TextFieldValue(text, TextRange(text.length))
            onChange(text)
        }.heightIn(min = 48.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            val name = OrbitMailClient.nameOf(person)
            MailMark(name, size = 32)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(OrbitMailClient.addressOf(person), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun FileRow(name: String, text: String, busy: Boolean, onRetry: (() -> Unit)?, onRemove: () -> Unit) {
    Surface(shape = RoundedCornerShape(16.dp), color = settingsCardColor(false), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.heightIn(min = 52.dp).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else Icon(orbitIcon(orbitFileIcon(name)), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (onRetry != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.orbit_mail_retry)) }
            IconButton(onClick = onRemove) { Icon(orbitIcon("x"), stringResource(R.string.orbit_mail_file_remove, name), Modifier.size(18.dp)) }
        }
    }
}

/** How a mail in the outbox stands, in a sentence. */
@Composable
internal fun mailStateText(entry: OrbitMailOutbox.Entry): String {
    val why = entry.problem?.let { stringResource(it) }
    return when (entry.state) {
        OrbitMailOutbox.State.DRAFT -> stringResource(R.string.orbit_mail_state_draft)
        OrbitMailOutbox.State.WAITING -> stringResource(R.string.orbit_mail_state_waiting)
        OrbitMailOutbox.State.SENDING -> stringResource(R.string.orbit_mail_pill_sending)
        OrbitMailOutbox.State.UNKNOWN -> stringResource(R.string.orbit_mail_send_unknown)
        OrbitMailOutbox.State.FAILED -> stringResource(R.string.orbit_mail_state_failed) + (why?.let { "\n" + it }.orEmpty()) +
            entry.answer.take(300).takeIf { it.isNotBlank() }?.let { "\n" + it }.orEmpty()
    }
}

/** Whether [entry] did not go out for want of its alias, which has been added again since. */
private fun aliasBack(entry: OrbitMailOutbox.Entry, boxes: List<OrbitPostbox>): Boolean =
    entry.problem == R.string.orbit_mail_send_no_alias && boxes.any { it.id == entry.box && it.sendsFrom(entry.from) }

/** Mail written here that is not out: drafts, mail waiting to go, and mail that did not go out. */
@Composable
internal fun OrbitMailDrafts(entries: List<OrbitMailOutbox.Entry>?, boxes: List<OrbitPostbox>, onBack: () -> Unit,
    onOpen: (OrbitMailOutbox.Entry) -> Unit, onDelete: (OrbitMailOutbox.Entry) -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    var deleting by remember { mutableStateOf<OrbitMailOutbox.Entry?>(null) }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
        OrbitPageHeader(stringResource(R.string.orbit_mail_drafts), onBack, Modifier.padding(start = 20.dp, end = 16.dp, top = 8.dp))
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = bottom + 96.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "note") {
                Text(stringResource(R.string.orbit_mail_drafts_note), Modifier.padding(horizontal = 4.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (entries == null) item(key = "loading") { OrbitDelayedSpinner() }
            else if (entries.isEmpty()) item(key = "empty") { MailEmpty(stringResource(R.string.orbit_mail_drafts_none)) }
            items(entries.orEmpty(), key = { it.id }) { entry ->
                val going = entry.state == OrbitMailOutbox.State.SENDING
                val bad = entry.state == OrbitMailOutbox.State.FAILED || entry.state == OrbitMailOutbox.State.UNKNOWN
                Surface(onClick = { onOpen(entry) }, enabled = !going, shape = RoundedCornerShape(20.dp), color = settingsCardColor(false),
                    modifier = Modifier.fillMaxWidth().animateItem()) {
                    Row(Modifier.padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(entry.to.trim().trim(',').ifBlank { stringResource(R.string.orbit_mail_no_recipient_yet) }, Modifier.weight(1f),
                                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(mailTime(context, entry.changedAt), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(entry.subject.ifBlank { stringResource(R.string.orbit_mail_no_subject) }, style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(mailStateText(if (aliasBack(entry, boxes)) entry.copy(problem = null) else entry) +
                                (boxes.firstOrNull { it.id == entry.box }?.takeIf { (boxes.size > 1 || entry.from != null) && !bad }
                                ?.let { " · " + (entry.from ?: it.email) }.orEmpty()),
                                style = MaterialTheme.typography.bodySmall, color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (going) CircularProgressIndicator(Modifier.padding(14.dp).size(20.dp), strokeWidth = 2.dp)
                        else IconButton(onClick = { deleting = entry }) {
                            Icon(orbitIcon("trash-2"), stringResource(R.string.orbit_mail_draft_delete), Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
    deleting?.let { entry ->
        OrbitConfirmDialog(stringResource(R.string.orbit_mail_delete_title), message = stringResource(R.string.orbit_mail_delete_text),
            confirmLabel = stringResource(R.string.orbit_mail_draft_delete), destructive = true,
            onDismiss = { deleting = null }, onConfirm = { deleting = null; onDelete(entry) })
    }
}
