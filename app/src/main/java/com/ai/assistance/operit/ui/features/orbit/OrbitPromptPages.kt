package com.ai.assistance.operit.ui.features.orbit

import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.preferences.UserProfileDocumentRepository
import com.ai.assistance.operit.features.orbit.OrbitPromptFiles
import com.ai.assistance.operit.features.orbit.OrbitSoulRepository
import com.ai.assistance.operit.ui.common.markdown.StreamMarkdownRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** An extra item in a file page's "more" menu. */
/** [endsEditing] false for actions that only hand the file elsewhere (share, open), so a draft is kept. */
/** With [confirm] (title, text) the action asks first, as deleting does: there is no way back. */
internal class OrbitFileAction(
    val label: String,
    val icon: String,
    val endsEditing: Boolean = true,
    val confirm: Pair<String, String>? = null,
    val run: suspend () -> Unit,
)

/**
 * Muse-style page for one of Orbit's own Markdown files: a short note on what the file is, the
 * file rendered as Markdown, and a pencil that turns it into a plain text editor.
 */
@Composable
internal fun OrbitFilePage(
    title: String,
    note: String,
    load: suspend () -> String,
    /** Null for a read-only file: no pencil, no editor. */
    save: (suspend (String) -> Unit)?,
    onBack: () -> Unit,
    actions: List<OrbitFileAction> = emptyList(),
    maxChars: Int = OrbitPromptFiles.MAX_CHARS,
    startEditing: Boolean = false,
    /** For a page inside another page (a file in the files list): back returns to that page. */
    interceptBack: Boolean = false,
    /** Captures the revision behind a newly opened draft; not called when restoring that draft. */
    onEditStart: () -> Unit = {},
    /**
     * The stored length of a draft, when saving changes it (memory.md adds its marker lines back).
     * With it a long draft is kept whole and only its saving is refused, so nothing is cut off.
     */
    measure: ((String) -> Int)? = null,
    /** With [measure]: refuse an edit that would make an over-limit draft longer, so it stays bounded. */
    holdAtLimit: Boolean = false,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var content by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf<OrbitFileAction?>(null) }
    var autoEdited by rememberSaveable { mutableStateOf(false) }
    var warnedTooLong by remember { mutableStateOf(false) }
    // True while the file is read again: the old text stays on screen, but cannot be edited.
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(reload) {
        failed = false
        loading = true
        content = try { load() } catch (e: CancellationException) { throw e } catch (e: Exception) { failed = true; null }
        loading = false
        if (startEditing && !autoEdited) {
            content?.let { onEditStart(); draft = it; editing = true; autoEdited = true }
        }
    }
    // Back from a page opened over this one: read the file again, keeping an edit in progress as it is.
    OrbitOnPageReturn { if (!editing) reload++ }
    fun toast(id: Int) = android.widget.Toast.makeText(context, resources.getString(id), android.widget.Toast.LENGTH_SHORT).show()
    fun leaveEditor() { editing = false; draft = "" }
    fun back() {
        if (busy) return
        when {
            editing && draft != content -> confirmDiscard = true
            editing -> leaveEditor()
            else -> onBack()
        }
    }
    fun run(failedMessage: Int = R.string.orbit_file_save_failed, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block() } catch (e: CancellationException) { throw e }
            catch (e: com.ai.assistance.operit.features.orbit.OrbitFiles.ChangedMeanwhile) {
                // The edit stays in the editor, so the user can copy it before reopening the file.
                toast(R.string.orbit_file_changed_meanwhile)
            }
            catch (e: Exception) { toast(failedMessage) }
            finally { busy = false }
        }
    }
    fun perform(action: OrbitFileAction) = run(R.string.orbit_file_action_failed) {
        action.run()
        if (action.endsEditing) {
            leaveEditor()
            reload++
        }
    }
    OrbitPageBack { back() }
    // A sidebar pick or a tap outside the settings card asks first, like back does.
    OrbitLeaveCheck {
        when {
            busy -> false
            editing && draft != content -> { confirmDiscard = true; false }
            else -> true
        }
    }
    val editorBack = rememberOrbitBackMotion()
    OrbitBackHandler(editorBack, enabled = editing || interceptBack || busy, canDismiss = !busy) { back() }

    // The empty tap handler keeps taps on the title or blank areas from reaching what is underneath.
    Column(
        Modifier.fillMaxSize().orbitDismissLayer(editorBack).background(MaterialTheme.colorScheme.background)
            .pointerInput(Unit) { detectTapGestures() }
            .statusBarsPadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OrbitCircleButton(icon = orbitIcon("chevron-left"), contentDescription = stringResource(R.string.back), onClick = ::back)
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 14.dp),
            )
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                shadowElevation = 3.dp,
            ) {
                Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (editing) {
                        IconButton(enabled = !busy, onClick = {
                            val body = draft
                            if (measure != null && measure(body) > maxChars) toast(R.string.orbit_file_over_limit)
                            else run {
                                checkNotNull(save)(body)
                                content = load()
                                leaveEditor()
                            }
                        }) { Icon(orbitIcon("check"), stringResource(R.string.orbit_file_save)) }
                    } else if (save != null) {
                        IconButton(enabled = content != null && !loading, onClick = {
                            onEditStart()
                            draft = content.orEmpty()
                            editing = true
                        }) { Icon(orbitIcon("square-pen"), stringResource(R.string.orbit_file_edit)) }
                    } else {
                        // Read only: a lock in the pill where the pencil would be.
                        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            Icon(orbitIcon("lock"), stringResource(R.string.orbit_file_read_only), Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (actions.isNotEmpty() || editing) {
                        Box {
                            IconButton(enabled = !busy, onClick = { showMenu = true }) {
                                Icon(orbitIcon("ellipsis"), stringResource(R.string.orbit_file_more))
                            }
                            OrbitDropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                if (editing) {
                                    DropdownMenuItem(
                                        enabled = !busy,
                                        text = { Text(stringResource(R.string.orbit_file_discard)) },
                                        leadingIcon = { Icon(orbitIcon("x"), null) },
                                        onClick = { showMenu = false; leaveEditor() },
                                    )
                                }
                                actions.forEach { action ->
                                    DropdownMenuItem(
                                        enabled = !busy,
                                        text = { Text(action.label) },
                                        leadingIcon = { Icon(orbitIcon(action.icon), null) },
                                        onClick = {
                                            showMenu = false
                                            if (action.confirm != null) confirming = action else perform(action)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        when {
            failed -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text(stringResource(R.string.orbit_file_load_failed))
                TextButton(onClick = { reload++ }) { Text(stringResource(R.string.orbit_memory_retry)) }
            }
            content == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                // Files load in a moment; a spinner only for a slow read, so a page never flashes one.
                var slow by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) { kotlinx.coroutines.delay(400); slow = true }
                if (slow) CircularProgressIndicator()
            }
            editing -> OutlinedTextField(
                value = draft,
                onValueChange = {
                    val length = measure?.invoke(it) ?: it.length
                    // A book held at its limit may shrink but not grow past it: an edit that would make
                    // it longer is not taken. Other measured drafts are kept whole and only saving waits.
                    val next = when {
                        measure == null -> it.take(maxChars)
                        // Grows by the same measure the limit is in (bytes for a file), only counted once over it.
                        holdAtLimit && length > maxChars && length > (measure?.invoke(draft) ?: 0) -> draft
                        else -> it
                    }
                    if (length > maxChars && !warnedTooLong) {
                        warnedTooLong = true
                        toast(if (next != it) R.string.orbit_file_too_long else R.string.orbit_file_over_limit)
                    }
                    draft = next
                },
                textStyle = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.fillMaxSize().imePadding().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 20.dp),
            )
            else -> LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 40.dp),
            ) {
                item(key = "note") {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(bottom = 20.dp)) {
                        Box(Modifier.width(3.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
                        Text(
                            note,
                            style = MaterialTheme.typography.bodyMedium,
                            fontStyle = FontStyle.Italic,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 14.dp),
                        )
                    }
                }
                item(key = "body") {
                    // Section markers in memory.md and user.md are for the app; the reader sees the headings.
                    val shown = remember(content) {
                        com.ai.assistance.operit.data.preferences.MemoryNoteSections.withoutMarkers(content.orEmpty())
                    }
                    StreamMarkdownRenderer(
                        content = shown,
                        backgroundColor = MaterialTheme.colorScheme.background,
                        onLinkClick = rememberLinkAsk(),
                        fillMaxWidth = true,
                    )
                }
            }
        }
    }
    if (confirmDiscard) {
        OrbitDialog(
            onDismissRequest = { confirmDiscard = false },
            dismissEnabled = !busy,
            title = stringResource(R.string.orbit_file_discard_title),
            confirmButton = { OrbitDialogAction(enabled = !busy, onClick = { confirmDiscard = false; leaveEditor() }, destructive = true) { Text(stringResource(R.string.orbit_file_discard)) } },
            dismissButton = { OrbitDialogAction(onClick = { confirmDiscard = false }, secondary = true) { Text(stringResource(R.string.orbit_file_keep_editing)) } },
        )
    }
    confirming?.let { action ->
        val (confirmTitle, confirmText) = action.confirm ?: return@let
        OrbitDialog(
            onDismissRequest = { confirming = null },
            dismissEnabled = !busy,
            title = confirmTitle,
            text = { Text(confirmText) },
            confirmButton = {
                OrbitDialogAction(enabled = !busy, onClick = { confirming = null; perform(action) }, destructive = true) { Text(action.label) }
            },
            dismissButton = { OrbitDialogAction(onClick = { confirming = null }, secondary = true) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

@Composable
internal fun OrbitIdentityFilePage(orbitId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    OrbitFilePage(
        title = OrbitPromptFiles.IDENTITY_FILE,
        note = stringResource(R.string.orbit_identity_note, rememberOrbitName(orbitId)),
        load = { OrbitPromptFiles.identity(context, orbitId) },
        save = { OrbitPromptFiles.saveIdentity(context, orbitId, it) },
        onBack = onBack,
    )
}

@Composable
internal fun OrbitPromptFilePage(orbitId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    OrbitFilePage(
        title = OrbitPromptFiles.PROMPT_FILE,
        note = stringResource(R.string.orbit_prompt_note),
        load = { OrbitPromptFiles.prompt(context, orbitId) },
        save = null,
        onBack = onBack,
    )
}

/** The alignment synthesis, opened from the prompt layers; the nightly review rewrites it. */
@Composable
internal fun OrbitAlignmentFilePage(orbitId: String, onBack: () -> Unit) {
    OrbitCarriedNotebookPage(orbitId, com.ai.assistance.operit.features.orbit.OrbitFiles.ALIGNMENT,
        R.string.orbit_file_alignment, R.string.orbit_file_alignment_note, onBack)
}

/** The lessons book, opened from the prompt layers: every chat carries it in full. */
@Composable
internal fun OrbitLessonsFilePage(orbitId: String, onBack: () -> Unit) {
    OrbitCarriedNotebookPage(orbitId, com.ai.assistance.operit.features.orbit.OrbitFiles.LESSONS,
        R.string.orbit_file_lessons, R.string.orbit_file_lessons_note, onBack)
}

/** The device list, opened from the prompt layers: every chat carries it, the background review keeps it. */
@Composable
internal fun OrbitDevicesFilePage(orbitId: String, onBack: () -> Unit) {
    OrbitCarriedNotebookPage(orbitId, com.ai.assistance.operit.features.orbit.OrbitFiles.DEVICES,
        R.string.orbit_file_devices, R.string.orbit_file_devices_note, onBack)
}

@Composable
private fun OrbitCarriedNotebookPage(orbitId: String, path: String, title: Int, note: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val files = remember(orbitId) { com.ai.assistance.operit.features.orbit.OrbitFiles.of(context, orbitId) }
    OrbitEditableOrReader(files, path, stringResource(title), onBack) {
    val editor = rememberOrbitFileEditor(files, path)
    OrbitFilePage(
        title = stringResource(title),
        note = stringResource(note, rememberOrbitName(orbitId)),
        load = editor.load,
        save = editor.save,
        onEditStart = editor.onEditStart,
        onBack = onBack,
        maxChars = editor.maxChars,
        measure = editor.measure,
        holdAtLimit = editor.holdAtLimit,
    )
    }
}

/**
 * Orbit's own user.md. User edits go through [UserProfileDocumentRepository.saveUserEdit], the
 * same reviewed path as the memory settings, and are refused if Orbit changed the file meanwhile.
 */
@Composable
internal fun OrbitUserFilePage(orbit: OrbitProfile, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    var loaded by remember(orbit.id) { mutableStateOf<String?>(null) }
    // The text the editor opened, saved with the draft: a restored draft must not take the
    // re-read file as its base and overwrite what Orbit wrote meanwhile.
    var editBase by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    suspend fun repository(): UserProfileDocumentRepository {
        val spaceId = com.ai.assistance.operit.features.orbit.OrbitMemoryScope.ensureInitialized(context, orbit)
        return UserProfileDocumentRepository.forMemorySpace(context, spaceId)
    }
    OrbitFilePage(
        title = UserProfileDocumentRepository.USER_FILE_NAME,
        note = stringResource(R.string.orbit_user_note, orbitName(orbit)),
        load = { repository().load().also { loaded = it } },
        save = { body ->
            val expected = checkNotNull(editBase)
            if (body != expected) {
                val repository = repository()
                // Changed by Orbit meanwhile: the page then says so and keeps the draft to copy.
                if (repository.load() != expected) {
                    throw com.ai.assistance.operit.features.orbit.OrbitFiles.ChangedMeanwhile(UserProfileDocumentRepository.USER_FILE_NAME)
                }
                repository.saveUserEdit(body, expected)
            }
        },
        onEditStart = { editBase = checkNotNull(loaded) },
        onBack = onBack,
        maxChars = UserProfileDocumentRepository.MAX_CONTENT_CHARS,
    )
}

/**
 * Orbit's own memory.md, opened straight from the Memory card. A user edit is saved through the
 * reviewed notes path like the memory settings, and is refused if Orbit changed the file meanwhile.
 */
@Composable
internal fun OrbitMemoryFilePage(orbit: OrbitProfile, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val reason = stringResource(R.string.memory_review_manual_edit)
    var loaded by remember(orbit.id) {
        mutableStateOf<com.ai.assistance.operit.data.preferences.MemoryNotesRepository.Snapshot?>(null)
    }
    // The version the editor opened, saved with the draft (see OrbitUserFilePage).
    var editVersion by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    suspend fun spaceId() = com.ai.assistance.operit.features.orbit.OrbitMemoryScope.ensureInitialized(context, orbit)
    // The page shows and edits every section heading without the app's marker lines.
    suspend fun notes() = com.ai.assistance.operit.data.preferences.MemoryNotesRepository(context, spaceId())
    val english = remember { com.ai.assistance.operit.util.LocaleUtils.usesEnglishPrompt(context.applicationContext) }
    OrbitFilePage(
        title = "memory.md",
        note = stringResource(R.string.orbit_memory_note, orbitName(orbit)),
        load = {
            val repository = notes()
            repository.editorText(repository.load().also { loaded = it }.markdown)
        },
        save = { body ->
            val opened = checkNotNull(editVersion)
            val repository = notes()
            val latest = repository.load()
            if (body != repository.editorText(latest.markdown)) {
                if (latest.version != opened) {
                    throw com.ai.assistance.operit.features.orbit.OrbitFiles.ChangedMeanwhile("memory.md")
                }
                val space = spaceId()
                val reviews = com.ai.assistance.operit.data.preferences.MemoryReviewRepository(context, space)
                val change = reviews.proposeNotes(latest, repository.fromEditor(body))
                val decided = reviews.decide(context, change.id, true, "user", reason)
                if (decided.status == "superseded" && !decided.reason.contains("forget")) {
                    throw com.ai.assistance.operit.features.orbit.OrbitFiles.ChangedMeanwhile("memory.md")
                }
                check(decided.status == "approved") { "memory.md was not saved: ${decided.reason}" }
            }
        },
        onEditStart = { editVersion = checkNotNull(loaded).version },
        onBack = onBack,
        maxChars = com.ai.assistance.operit.data.preferences.MemoryNotesRepository.MAX_CHARS,
        // The editor's text has no marker lines; the limit applies to the text saving stores.
        measure = { text ->
            com.ai.assistance.operit.data.preferences.MemoryNoteSections.parse(text).markdown(english).length
        },
    )
}

@Composable
internal fun OrbitSoulFilePage(orbitId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val repository = remember(orbitId) { OrbitSoulRepository(context, orbitId) }
    var loaded by remember(orbitId) { mutableStateOf<OrbitSoulRepository.Version?>(null) }
    var editVersion by rememberSaveable(orbitId) { mutableStateOf<String?>(null) }
    val reason = stringResource(R.string.orbit_soul_user_edit)
    OrbitFilePage(
        title = "SOUL.md",
        note = stringResource(R.string.orbit_soul_note, rememberOrbitName(orbitId)),
        load = { repository.snapshot().current.also { loaded = it }.body },
        save = { body ->
            // The version the editor opened: a background update must not be overwritten by an
            // old draft. Save it alongside the draft through configuration changes as well.
            repository.update(body, reason, checkNotNull(editVersion))
        },
        onEditStart = { editVersion = checkNotNull(loaded).id },
        onBack = onBack,
    )
}
