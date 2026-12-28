package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.voice.SpeechLevel
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.live2d.Live2DAvatarState
import com.ai.assistance.operit.features.orbit.live2d.Live2DModel
import com.ai.assistance.operit.features.orbit.live2d.Live2DModels
import com.ai.assistance.operit.features.orbit.live2d.Live2DView
import com.ai.assistance.operit.features.orbit.modules.NativeModuleStore
import com.ai.assistance.operit.features.orbit.modules.NativeModuleTrust
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import com.ai.assistance.operit.pet.PetActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.repeatOnLifecycle
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sin

/**
 * Where a Live2D model sits in the round avatar: [scale] of the whole model, and how far it is
 * moved, as a share of the avatar's size (down and right are positive). Kept per model.
 */
internal data class Live2DFraming(val scale: Float = 2.2f, val offsetX: Float = 0f, val offsetY: Float = 0.75f)

/** The framing of every imported model, saved on the phone. */
internal object Live2DFramings {
    private const val PREFS = "orbit_live2d"
    private val state = MutableStateFlow<Map<String, Live2DFraming>?>(null)

    fun flow(context: Context): StateFlow<Map<String, Live2DFraming>?> {
        if (state.value == null) {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("framing", null)
            state.value = runCatching {
                val json = JSONObject(raw ?: "{}")
                json.keys().asSequence().associateWith { id ->
                    val o = json.getJSONObject(id)
                    Live2DFraming(o.optDouble("scale", 2.2).toFloat(), o.optDouble("x", 0.0).toFloat(), o.optDouble("y", 0.75).toFloat())
                }
            }.getOrDefault(emptyMap())
        }
        return state
    }

    fun set(context: Context, id: String, framing: Live2DFraming?) {
        val current = flow(context).value.orEmpty()
        val next = if (framing == null) current - id else current + (id to framing)
        state.value = next
        val json = JSONObject()
        next.forEach { (key, f) -> json.put(key, JSONObject().put("scale", f.scale.toDouble()).put("x", f.offsetX.toDouble()).put("y", f.offsetY.toDouble())) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("framing", json.toString()).apply()
    }
}

/** What the Live2D avatar acts out, from what Orbit is doing and whether its voice plays. */
internal fun live2dState(activity: OrbitLiveActivity, speaking: Boolean): Live2DAvatarState = when {
    activity.label == R.string.orbit_activity_waiting_for_you -> Live2DAvatarState.WAITING
    activity.pet == PetActivity.TOOL -> Live2DAvatarState.TOOL
    activity.pet == PetActivity.THINKING || activity.pet == PetActivity.SUMMARIZING -> Live2DAvatarState.THINKING
    speaking -> Live2DAvatarState.SPEAKING
    activity.pet == PetActivity.COMPLETE -> Live2DAvatarState.SUCCESS
    activity.pet == PetActivity.ERROR -> Live2DAvatarState.ERROR
    else -> Live2DAvatarState.IDLE
}

/** The Live2D module as installed (null: not installed), read off the main thread; follows installs and removals. */
@Composable
private fun rememberLive2DModule(): State<NativeModuleStore.Installed?>? {
    val context = LocalContext.current
    val store = remember { NativeModuleStore.get(context) }
    val changes by store.changes.collectAsState()
    var loaded by remember { mutableStateOf(false) }
    val module = produceState<NativeModuleStore.Installed?>(null, changes) {
        value = withContext(Dispatchers.IO) { store.installed(NativeModuleTrust.LIVE2D) }
        loaded = true
    }
    return if (loaded) module else null
}

/** Whether the Live2D module is installed and on; false until known. */
@Composable
internal fun rememberLive2DUsable(): Boolean = rememberLive2DModule()?.value?.enabled == true

/**
 * A Live2D model drawn in place of a still avatar. [placeholder] shows until the model is on
 * screen, and instead of it whenever it cannot be (module missing, model gone, not [playing]).
 * Nothing is loaded or drawn while it is not [playing].
 */
@Composable
internal fun OrbitLive2DAvatar(
    modelId: String,
    state: Live2DAvatarState,
    playing: Boolean,
    modifier: Modifier = Modifier,
    framing: Live2DFraming? = null,
    /** Told once the model is drawn (null) or could not be ([String] says why). */
    onLoaded: ((String?) -> Unit)? = null,
    placeholder: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val usable = rememberLive2DUsable()
    // Null while it is read; then the model, or why there is none.
    val model by produceState<Result<Live2DModel>?>(null, modelId, usable) {
        value = null
        value = if (usable) withContext(Dispatchers.IO) {
            runCatching {
                Live2DModels(context).get(modelId)
                    ?: error(OrbitModuleText.get(R.string.orbit_live2d_msg_model_missing))
            }
        } else null
    }
    val framings by remember { Live2DFramings.flow(context) }.collectAsState()
    val frame = framing ?: framings?.get(modelId) ?: Live2DFraming()
    var failed by remember(modelId) { mutableStateOf(false) }
    var shown by remember(modelId) { mutableStateOf(false) }
    var view by remember { mutableStateOf<Live2DView?>(null) }
    // The view keeps its callbacks: they reach the caller as it is now.
    val loadedCallback by rememberUpdatedState(onLoaded)
    LaunchedEffect(model) {
        model?.exceptionOrNull()?.let { loadedCallback?.invoke(it.message ?: "") }
    }
    val current = model?.getOrNull()
    Box(modifier, contentAlignment = Alignment.Center) {
        if (current == null || failed || !playing) {
            placeholder()
            return@Box
        }
        if (!shown) placeholder()
        // A view per model: switching to another starts afresh, with this model's state.
        key(modelId) {
        AndroidView(
            factory = { ctx ->
                Live2DView(ctx).apply {
                    // Taps go to the avatar's own button around it.
                    isEnabled = false
                    onError = { reason -> failed = true; loadedCallback?.invoke(reason) }
                    onModelInfo = { loadedCallback?.invoke(null) }
                    // Loaded again after a pause, the model leaves its place to the still picture meanwhile.
                    onShowing = { shown = it }
                    view = this
                }
            },
            update = { v ->
                v.setModel(current.modelJson)
                v.setState(state)
                v.setTransform(frame.scale, frame.offsetX, frame.offsetY)
                // A resting avatar breathes and blinks; fewer frames are plenty for that.
                v.setFps(if (state == Live2DAvatarState.IDLE) 24 else 30)
            },
            onRelease = { v ->
                v.setModel(null)
                if (view === v) view = null
            },
            modifier = Modifier.fillMaxSize(),
        )
        }
    }
    // The mouth follows Orbit's voice: its real loudness when read aloud, a talking rhythm for a voice message.
    val v = view
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(v, playing, lifecycle) {
        if (v == null || !playing) return@LaunchedEffect
        // Only while Orbit is on screen: a voice playing in the background moves no hidden mouth.
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
        SpeechLevel.speaking.collect { speaking ->
            if (!speaking) {
                v.setMouth(0f)
                return@collect
            }
            var t = 0f
            while (SpeechLevel.speaking.value) {
                val value = if (SpeechLevel.measured) SpeechLevel.level.value
                else (abs(sin(t * 9.0)) * 0.7 + abs(sin(t * 3.1)) * 0.3).toFloat()
                v.setMouth(value)
                delay(33)
                t += 0.033f
            }
            v.setMouth(0f)
        }
        }
    }
}

/**
 * Imports Live2D models and frames one for the round avatar; picking one puts a request in
 * Orbit's chat box, and Orbit changes its own avatar, as with every other avatar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitLive2DSheet(orbit: OrbitProfile, onDraft: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val moduleState = rememberLive2DModule()
    val module = moduleState?.value
    val usable = module?.enabled == true
    val store = remember { NativeModuleStore.get(context) }
    val models = remember { Live2DModels(context.applicationContext) }
    var list by remember { mutableStateOf<List<Live2DModel>?>(null) }
    var selected by rememberSaveable(orbit.id) { mutableStateOf(orbit.avatarLive2dId) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<Live2DModel?>(null) }
    // The preview of the picked model: null while it loads, "" once drawn, else why it failed.
    var preview by remember(selected) { mutableStateOf<String?>(null) }
    val framings by remember { Live2DFramings.flow(context) }.collectAsState()
    var framing by remember(selected) { mutableStateOf(selected?.let { framings?.get(it) } ?: Live2DFraming()) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { it != SheetValue.Hidden || !busy })
    suspend fun reload() {
        list = withContext(Dispatchers.IO) { runCatching { models.list() }.getOrDefault(emptyList()) }
        if (selected != null && list?.none { it.id == selected } == true) selected = null
        if (selected == null) selected = list?.firstOrNull()?.id
    }
    LaunchedEffect(Unit) { reload() }
    fun import(block: () -> Live2DModel) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val model = withContext(Dispatchers.IO) { block() }
                reload()
                selected = model.id
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = resources.getString(R.string.orbit_live2d_import_failed, e.message ?: "")
            } finally {
                busy = false
            }
        }
    }
    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) import { models.importZip(uri) }
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) import { models.importDirectoryTree(uri) }
    }
    var moduleMessage by remember { mutableStateOf<String?>(null) }
    var moduleBusy by remember { mutableStateOf(false) }
    val importModule = rememberModuleImporter(onBusy = { moduleBusy = it }, onResult = { moduleMessage = it })

    OrbitModalBottomSheet(onDismissRequest = { if (!busy) onDismiss() }, sheetState = sheetState, dismissEnabled = !busy) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
        ) {
            Text(stringResource(R.string.orbit_live2d_title), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 4.dp))
            Text(stringResource(R.string.orbit_live2d_note, orbitName(orbit)), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 16.dp))
            moduleMessage?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp, start = 4.dp))
            }
            if (moduleState == null) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                return@Column
            }
            if (module != null && !module.enabled) {
                Text(stringResource(R.string.orbit_live2d_module_off), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 12.dp))
                OrbitDialogAction(onClick = { store.setEnabled(NativeModuleTrust.LIVE2D, true) }) {
                    Text(stringResource(R.string.orbit_modules_enable))
                }
                return@Column
            }
            if (!usable) {
                Text(stringResource(R.string.orbit_live2d_needs_module), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 12.dp))
                ModuleDownloadAction(NativeModuleTrust.LIVE2D, module, enabled = !moduleBusy, onMessage = { moduleMessage = it })
                Spacer(Modifier.height(8.dp))
                OrbitDialogAction(enabled = !moduleBusy, onClick = importModule, secondary = true, modifier = Modifier.fillMaxWidth()) {
                    if (moduleBusy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else Text(stringResource(R.string.orbit_modules_import))
                }
                return@Column
            }
            val picked = list?.firstOrNull { it.id == selected }
            if (picked != null) {
                // How it looks in the round avatar, with the framing being set.
                Box(Modifier.fillMaxWidth().padding(bottom = 12.dp), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.size(150.dp).clip(CircleShape).background(Color.White)
                            .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape),
                    ) {
                        OrbitLive2DAvatar(
                            modelId = picked.id,
                            state = Live2DAvatarState.IDLE,
                            playing = true,
                            framing = framing,
                            onLoaded = { reason -> preview = reason?.ifEmpty { "?" } ?: "" },
                            modifier = Modifier.fillMaxSize(),
                            placeholder = {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    if (preview.isNullOrEmpty()) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                }
                            },
                        )
                    }
                }
                preview?.takeIf { it.isNotEmpty() }?.let { reason ->
                    Text(stringResource(R.string.orbit_live2d_preview_failed, reason), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
                }
                FramingSlider(R.string.orbit_live2d_zoom, framing.scale, 0.5f..5f) { framing = framing.copy(scale = it) }
                FramingSlider(R.string.orbit_live2d_up_down, framing.offsetY, -2f..2f) { framing = framing.copy(offsetY = it) }
                FramingSlider(R.string.orbit_live2d_left_right, framing.offsetX, -1f..1f) { framing = framing.copy(offsetX = it) }
            }
            Text(stringResource(R.string.orbit_live2d_models), style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp, bottom = 8.dp, start = 4.dp))
            when {
                list == null -> Unit
                list!!.isEmpty() -> Text(stringResource(R.string.orbit_live2d_empty), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
                else -> Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column {
                        list!!.forEach { model ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .selectable(
                                        selected = model.id == selected,
                                        enabled = !busy,
                                        role = Role.RadioButton,
                                        onClick = { selected = model.id },
                                    )
                                    .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                androidx.compose.material3.RadioButton(selected = model.id == selected, onClick = null)
                                Spacer(Modifier.width(8.dp))
                                Text(model.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                TextButton(enabled = !busy, onClick = { deleting = model }) {
                                    Text(stringResource(R.string.orbit_live2d_delete))
                                }
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = !busy, onClick = { zipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }) {
                    Text(stringResource(R.string.orbit_live2d_import_zip))
                }
                TextButton(enabled = !busy, onClick = { folderPicker.launch(null) }) {
                    Text(stringResource(R.string.orbit_live2d_import_folder))
                }
                if (busy) CircularProgressIndicator(Modifier.align(Alignment.CenterVertically).size(20.dp), strokeWidth = 2.dp)
            }
            error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp, start = 4.dp))
            }
            Spacer(Modifier.size(12.dp))
            val current = picked
            OrbitDialogAction(
                // Only a model that was drawn here can be put on.
                enabled = current != null && !busy && preview == "",
                onClick = {
                    val model = current ?: return@OrbitDialogAction
                    Live2DFramings.set(context, model.id, framing)
                    if (orbit.avatarLive2dId == model.id) {
                        // Already its avatar: only the framing changed, which shows at once.
                        onDismiss()
                    } else {
                        onDraft(resources.getString(R.string.orbit_avatar_draft_live2d, model.name, model.id))
                        scope.launch {
                            try { sheetState.hide() } finally { onDismiss() }
                        }
                    }
                },
            ) {
                Text(stringResource(if (current != null && orbit.avatarLive2dId == current.id) R.string.orbit_live2d_save_framing else R.string.orbit_live2d_use))
            }
        }
    }
    deleting?.let { model ->
        OrbitDialog(
            onDismissRequest = { deleting = null },
            title = stringResource(R.string.orbit_live2d_delete_title, model.name),
            text = { Text(stringResource(R.string.orbit_live2d_delete_text)) },
            confirmButton = {
                OrbitDialogAction(destructive = true, onClick = {
                    deleting = null
                    scope.launch {
                        val removed = withContext(Dispatchers.IO) { runCatching { models.delete(model.id) }.getOrDefault(false) }
                        if (removed) {
                            Live2DFramings.set(context, model.id, null)
                            if (selected == model.id) selected = null
                        } else {
                            error = resources.getString(R.string.orbit_live2d_delete_failed)
                        }
                        reload()
                    }
                }) { Text(stringResource(R.string.orbit_live2d_delete)) }
            },
            dismissButton = {
                OrbitDialogAction(secondary = true, onClick = { deleting = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun FramingSlider(label: Int, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    val name = stringResource(label)
    Column(Modifier.fillMaxWidth()) {
        Text(name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 4.dp))
        Slider(value = value.coerceIn(range), onValueChange = onChange, valueRange = range,
            modifier = Modifier.semantics { contentDescription = name })
    }
}
