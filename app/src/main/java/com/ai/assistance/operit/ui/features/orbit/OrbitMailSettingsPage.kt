package com.ai.assistance.operit.ui.features.orbit

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitMailSettings
import com.ai.assistance.operit.features.orbit.OrbitMailWatch
import com.ai.assistance.operit.features.orbit.OrbitPostbox
import com.ai.assistance.operit.ui.features.settings.components.SettingsCard
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogStyle
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogs
import com.ai.assistance.operit.ui.features.settings.components.SettingsNavRow
import com.ai.assistance.operit.ui.features.settings.components.SettingsRowDivider
import com.ai.assistance.operit.ui.features.settings.components.SettingsSwitchRow
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor

/** How the user wants their mail ([OrbitMailSettings]), the reminders for new mail, and the way to the mailboxes. */
@Composable
internal fun OrbitMailSettingsPage(orbit: OrbitProfile, boxes: List<OrbitPostbox>, onConnect: () -> Unit, onBack: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val version by OrbitMailSettings.changes.collectAsState()
    val sender = remember(version, boxes) { OrbitMailSettings.senderIn(context, orbit.id, boxes)?.let { (box, alias) -> OrbitMailSettings.Sender(box.id, alias) } }
    val undo = remember(version) { OrbitMailSettings.undoSeconds(context, orbit.id) }
    val marksRead = remember(version) { OrbitMailSettings.marksRead(context, orbit.id) }
    val pictures = remember(version) { OrbitMailSettings.loadsPictures(context, orbit.id) }
    var choosingSender by rememberSaveable { mutableStateOf(false) }
    var choosingUndo by rememberSaveable { mutableStateOf(false) }
    var signing by rememberSaveable { mutableStateOf<String?>(null) }
    val senders = boxes.flatMap { box -> (listOf(null) + box.aliases).map { OrbitMailSettings.Sender(box.id, it) } }
    fun address(of: OrbitMailSettings.Sender) = of.alias ?: boxes.firstOrNull { it.id == of.box }?.email.orEmpty()

    SettingsDialogs(SettingsDialogStyle.ORBIT) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
            OrbitPageHeader(stringResource(R.string.orbit_mail_settings), onBack, Modifier.padding(start = 20.dp, end = 16.dp, top = 8.dp))
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
                Section(stringResource(R.string.orbit_mail_settings_write), stringResource(R.string.orbit_mail_settings_write_note, rememberOrbitName(orbit.id))) {
                    // One address alone leaves nothing to choose.
                    if (senders.size > 1) {
                        SettingsNavRow(stringResource(R.string.orbit_mail_sender), { choosingSender = true },
                            subtitle = sender?.let(::address) ?: stringResource(R.string.orbit_mail_sender_auto))
                        SettingsRowDivider(inset = false)
                    }
                    boxes.forEach { box ->
                        val signature = remember(version, box.id) { OrbitMailSettings.signature(context, orbit.id, box.id) }
                        SettingsNavRow(stringResource(R.string.orbit_mail_signature), { signing = box.id },
                            subtitle = listOfNotNull(box.email.takeIf { boxes.size > 1 },
                                signature?.lineSequence()?.first() ?: stringResource(R.string.orbit_mail_signature_none)).joinToString("\n"))
                        SettingsRowDivider(inset = false)
                    }
                    SettingsNavRow(stringResource(R.string.orbit_mail_undo_time), { choosingUndo = true },
                        subtitle = stringResource(R.string.orbit_mail_undo_time_text, undo))
                }
                Section(stringResource(R.string.orbit_mail_settings_read)) {
                    SettingsSwitchRow(stringResource(R.string.orbit_mail_marks_read), marksRead, { OrbitMailSettings.setMarksRead(context, orbit.id, it) })
                    SettingsRowDivider(inset = false)
                    SettingsSwitchRow(stringResource(R.string.orbit_mail_loads_pictures), pictures, { OrbitMailSettings.setLoadsPictures(context, orbit.id, it) },
                        subtitle = stringResource(R.string.orbit_mail_loads_pictures_text))
                }
                Section(stringResource(R.string.orbit_mail_settings_remind)) { Reminders(orbit.id, boxes) }
                Section(stringResource(R.string.orbit_mail_settings_boxes)) {
                    SettingsNavRow(stringResource(R.string.orbit_mail_add_box), onConnect,
                        subtitle = boxes.takeIf { it.isNotEmpty() }?.joinToString("、") { it.email })
                }
            }
        }
    }
    if (choosingSender) ChoiceSheet(stringResource(R.string.orbit_mail_sender), stringResource(R.string.orbit_mail_sender_text), listOf(null) + senders, sender,
        label = { it?.let(::address) ?: stringResource(R.string.orbit_mail_sender_auto) },
        detail = { one ->
            if (one == null) null
            else if (one.alias != null) stringResource(R.string.orbit_mail_alias)
            else boxes.firstOrNull { it.id == one.box }?.service
        },
        onDismiss = { choosingSender = false }) { choosingSender = false; OrbitMailSettings.setSender(context, orbit.id, it) }
    if (choosingUndo) ChoiceSheet(stringResource(R.string.orbit_mail_undo_time), null, OrbitMailSettings.UNDO_SECONDS, undo,
        label = { stringResource(R.string.orbit_mail_undo_seconds, it) }, detail = { null },
        onDismiss = { choosingUndo = false }) { choosingUndo = false; OrbitMailSettings.setUndoSeconds(context, orbit.id, it) }
    boxes.firstOrNull { it.id == signing }?.let { box -> SignatureDialog(orbit.id, box) { signing = null } }
}

@Composable
private fun Section(title: String, note: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Text(title, Modifier.padding(start = 8.dp, top = 16.dp, bottom = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    SettingsCard(settingsCardColor(false), content = content)
    if (note != null) Text(note, Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Reminders(orbitId: String, boxes: List<OrbitPostbox>) {
    val context = LocalContext.current
    val version by OrbitMailWatch.changes.collectAsState()
    val on = remember(version) { OrbitMailWatch.isOn(context, orbitId) }
    // Read again on coming back from the phone's settings.
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val allowed = remember(lifecycle) { OrbitMailWatch.notificationsOn(context) }
    SettingsSwitchRow(stringResource(R.string.orbit_mail_reminders), on, rememberReminderSwitch(orbitId), subtitle = stringResource(R.string.orbit_mail_reminders_text))
    if (on && !allowed) SettingsNavRow(stringResource(R.string.orbit_mail_notifications_open), {
        runCatching {
            context.startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName))
        }
    }, subtitle = stringResource(R.string.orbit_mail_notifications_off), icon = orbitIcon("bell-off"))
    // A single mailbox needs no switch of its own, unless it was turned off while there were more.
    if (on && (boxes.size > 1 || boxes.any { !OrbitMailWatch.boxOn(context, orbitId, it.id) })) boxes.forEach { box ->
        SettingsRowDivider(inset = false)
        SettingsSwitchRow(box.email, remember(version) { OrbitMailWatch.boxOn(context, orbitId, box.id) }, { OrbitMailWatch.setBox(context, orbitId, box.id, it) },
            subtitle = box.service)
    }
}

/** One of [options], picked with a tap. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> ChoiceSheet(title: String, text: String?, options: List<T>, chosen: T, label: @Composable (T) -> String, detail: @Composable (T) -> String?,
    onDismiss: () -> Unit, onPick: (T) -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    OrbitModalBottomSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).navigationBarsPadding().padding(bottom = 16.dp)) {
            Text(title, Modifier.padding(horizontal = 12.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            if (text != null) Text(text, Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = quiet)
            Column(Modifier.padding(top = 8.dp).selectableGroup()) {
                options.forEach { option ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).selectable(option == chosen, role = Role.RadioButton) { onPick(option) }
                            .heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(label(option), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                            detail(option)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = quiet) }
                        }
                        if (option == chosen) Icon(orbitIcon("check"), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun SignatureDialog(orbitId: String, box: OrbitPostbox, onClose: () -> Unit) {
    val context = LocalContext.current
    var typed by rememberSaveable { mutableStateOf(OrbitMailSettings.signature(context, orbitId, box.id).orEmpty()) }
    OrbitDialog(onDismissRequest = onClose, title = stringResource(R.string.orbit_mail_signature), text = {
        Column(Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.orbit_mail_signature_text, box.email))
            OutlinedTextField(typed, { typed = it.take(OrbitMailSettings.MAX_SIGNATURE) }, Modifier.fillMaxWidth().padding(top = 12.dp), minLines = 3, maxLines = 8,
                label = { Text(stringResource(R.string.orbit_mail_signature)) }, shape = RoundedCornerShape(20.dp),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
        }
    }, confirmButton = {
        OrbitDialogAction(onClick = { OrbitMailSettings.setSignature(context, orbitId, box.id, typed); onClose() }) { Text(stringResource(R.string.save)) }
    }, dismissButton = { OrbitDialogAction(onClick = onClose, secondary = true) { Text(stringResource(R.string.cancel)) } })
}
