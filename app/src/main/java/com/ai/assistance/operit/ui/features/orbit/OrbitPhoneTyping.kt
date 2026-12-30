package com.ai.assistance.operit.ui.features.orbit

import android.content.ClipboardManager
import android.content.Context
import android.view.KeyEvent
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.agent.ShowerController
import com.ai.assistance.operit.core.tools.phone.PhoneBackgroundControl
import com.ai.assistance.operit.core.tools.phone.PhoneTextInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What the user writes for the background screen [id] (its connection: [key]) while they control it.
 * Android shows no keyboard for a screen that must not take the focus from the user's own, so the
 * words are written here and go in where the cursor is there. Text on its way goes on when the
 * keyboard or the window is put away. Used on the main thread.
 */
@Stable
internal class OrbitPhoneTyping(context: Context, private val scope: CoroutineScope, private val id: String, private val key: String) {
    private val context = context.applicationContext
    var open by mutableStateOf(false)
        private set
    /** Asked for by hand; opens once it is known what the field there is for. */
    var opening by mutableStateOf(false)
        private set
    var words by mutableStateOf("")
        private set
    /** The field there is for a password, as far as is known. */
    var secret by mutableStateOf(false)
        private set
    /** Text is going in, also from a window closed since: nothing else may be typed or touched in between. */
    private val busy get() = id in PhoneBackgroundControl.filling.value
    private var looking: Job? = null
    /** The user tapped there: until it is known what for, nothing is written, as it could be a password in the open. */
    var unsure by mutableStateOf(false)
        private set
    /** One question at a time, as one already asked cannot be taken back. */
    private val asking = Mutex()

    /** Opened by hand, for whichever field has the cursor there. */
    fun open() {
        opening = true
        look {
            val field = asking.withLock { ShowerController.fieldAt(key) }
            if (field != 0) isFor(password = field == 2)
            open = true
        }
    }

    /** The user tapped there: on a text field this brings up the keyboard, as it would on the phone itself. */
    fun tapped(x: Int, y: Int) {
        unsure = true
        look {
            for (wait in listOf(120L, 250L, 400L)) {
                delay(wait)
                val field = asking.withLock { ShowerController.fieldAt(key, x, y) }
                if (field != 0) {
                    isFor(password = field == 2)
                    open = true
                    break
                }
            }
        }
    }

    /** Only the latest look counts. */
    private fun look(at: suspend () -> Unit) {
        looking?.cancel()
        looking = scope.launch {
            at()
            unsure = false
            opening = false
        }
    }

    private fun isFor(password: Boolean) {
        // Written for the other kind of field; a password never shows in the open.
        if (secret != password) words = ""
        secret = password
    }

    fun write(text: String) {
        if (!unsure) words = text
    }

    fun close() {
        looking?.cancel()
        unsure = false
        opening = false
        open = false
        if (secret) words = ""
    }

    /** The screen is not the user's any more. */
    fun reset() {
        close()
        words = ""
        secret = false
    }

    suspend fun press(code: Int) = PhoneBackgroundControl.userInput(id) { ShowerController.key(it, code) }

    fun send() {
        val text = words
        val hidden = secret
        if (text.isEmpty() || busy || unsure) return
        // Written from now on is new.
        words = ""
        put(failed = { password ->
            if (password) secret = true
            // A password comes back only as dots.
            if (!hidden && !password || open && secret) words = text + words
        }) { PhoneBackgroundControl.userText(id, text, hidden) }
    }

    /** Puts what the user copied in at the cursor there. */
    fun paste() {
        val copied = context.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }
        if (copied == null) say(R.string.orbit_phone_paste_empty)
        else put { PhoneBackgroundControl.userPaste(id, copied.getItemAt(0).text?.toString()) }
    }

    private fun put(failed: (password: Boolean) -> Unit = {}, input: suspend () -> PhoneTextInput.Put?) {
        if (busy) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Half a text would be worse than all of it: once begun, only giving up the screen stops it.
            withContext(NonCancellable) {
                when (input()) {
                    PhoneTextInput.Put.FAILED -> { failed(false); say(R.string.orbit_phone_typing_failed) }
                    PhoneTextInput.Put.NOT_FOR_PASSWORD -> { failed(true); say(R.string.orbit_phone_typing_password) }
                    PhoneTextInput.Put.DONE, null -> Unit
                }
            }
        }
    }

    private fun say(text: Int) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
}

/** The keyboard's bar for [typing]: what is written, and, while nothing is, the keys that act there themselves. [busy]: text is going in. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OrbitPhoneTypingBar(typing: OrbitPhoneTyping, busy: Boolean) {
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }
    // Put away with the keyboard's own key, the bar goes with it.
    val shown = rememberUpdatedState(WindowInsets.isImeVisible)
    LaunchedEffect(typing) {
        snapshotFlow { shown.value }.dropWhile { !it }.first { !it }
        typing.close()
    }
    val secret = typing.secret
    val unsure = typing.unsure
    val ready = typing.words.isNotEmpty() && !busy
    // Mostly known before this shows.
    val dim by animateFloatAsState(if (unsure) 0.38f else 1f, tween(120, delayMillis = if (unsure) 200 else 0), label = "phoneTypingUnsure")
    val slow by remember { derivedStateOf { dim < 0.7f } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (typing.words.isEmpty()) {
            ThereKey(typing, !busy, KeyEvent.KEYCODE_DEL, "delete", stringResource(R.string.orbit_phone_typing_delete), repeats = true)
            ThereKey(typing, !busy, KeyEvent.KEYCODE_ENTER, "corner-down-left", stringResource(R.string.orbit_phone_typing_return))
        }
        Surface(shape = RoundedCornerShape(24.dp), color = colors.surfaceVariant, modifier = Modifier.weight(1f).graphicsLayer { alpha = dim }) {
            BasicTextField(
                typing.words, typing::write, Modifier.fillMaxWidth().focusRequester(focus),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                maxLines = if (secret) 1 else 3, singleLine = secret,
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = !secret, keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text, imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { typing.send() }),
            ) { field ->
                Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                    if (typing.words.isEmpty()) Text(stringResource(if (slow) R.string.orbit_phone_typing_looking else R.string.orbit_phone_typing_hint),
                        maxLines = 1, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                    field()
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Surface(
            onClick = typing::send, modifier = Modifier.graphicsLayer { alpha = dim }, enabled = ready && !unsure, shape = RoundedCornerShape(24.dp),
            color = if (ready) colors.primary else colors.onSurface.copy(alpha = 0.12f),
            contentColor = if (ready) colors.onPrimary else colors.onSurface.copy(alpha = 0.38f),
        ) {
            Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 18.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.orbit_phone_typing_put), style = MaterialTheme.typography.titleSmall)
            }
        }
    }
}

/** A key pressed on the background screen itself; [repeats] while it is held down. */
@Composable
private fun ThereKey(typing: OrbitPhoneTyping, enabled: Boolean, code: Int, icon: String, label: String, repeats: Boolean = false) {
    val scope = rememberCoroutineScope()
    val touch = remember { MutableInteractionSource() }
    val held by touch.collectIsPressedAsState()
    var repeated by remember { mutableStateOf(false) }
    if (repeats) LaunchedEffect(held) {
        if (!held) {
            // Letting go also counts as a click.
            delay(100)
            repeated = false
            return@LaunchedEffect
        }
        delay(450)
        repeated = true
        while (true) {
            typing.press(code)
            delay(50)
        }
    }
    IconButton(onClick = { if (!repeated) scope.launch { typing.press(code) } }, enabled = enabled, interactionSource = touch) {
        Icon(orbitIcon(icon), label, Modifier.size(22.dp))
    }
}
