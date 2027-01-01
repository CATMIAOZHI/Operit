package com.ai.assistance.operit.ui.features.chat.components.style.input.common

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import java.io.FilterInputStream
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Attachments on their way into a chat's input box, per chat (null: the draft before a chat is
 * chosen). Sending holds off meanwhile: it would leave them for the next message. Most are there in
 * a moment, but a file pasted from a linked computer is fetched from it first, so the user can stop
 * waiting ([cancel]).
 */
internal object AttachmentsInFlight {
    private class Adding(val job: Job, val cancellable: Boolean)

    private val adding = MutableStateFlow<Map<String?, List<Adding>>>(emptyMap())

    /**
     * Where other apps' files are read. Their app can hold a read up for as long as it likes, also
     * after the user gave the file up, so these wait apart from the threads everything else uses.
     */
    val reading = Dispatchers.IO.limitedParallelism(4)

    /**
     * Runs [add], counted for [chatId] from this call until it ends or is given up. Not
     * [cancellable]: the app's own text, there in a moment, which [cancel] and the bar leave alone.
     */
    fun launch(
        scope: CoroutineScope,
        chatId: String?,
        cancellable: Boolean = true,
        add: suspend CoroutineScope.() -> Unit,
    ): Job {
        val job = scope.launch(start = CoroutineStart.LAZY, block = add)
        adding.update { it + (chatId to it[chatId].orEmpty() + Adding(job, cancellable)) }
        job.invokeOnCompletion { drop(chatId) { it.job === job } }
        job.start()
        return job
    }

    fun pending(chatId: String?): Boolean = chatId in adding.value

    /** Whether [chatId] waits for something [cancel] can give up. */
    fun cancellable(chatId: String?): Flow<Boolean> =
        adding.map { all -> all[chatId].orEmpty().any { it.cancellable } }.distinctUntilChanged()

    /**
     * Gives up the files being added to [chatId]. Sending is free again at once, though an app still
     * fetching its file cannot be interrupted: what it hands over later is thrown away. Call on the
     * main thread, where files are put in the box: each is either given up or already there.
     */
    fun cancel(chatId: String?) {
        val given = adding.value[chatId].orEmpty().filter { it.cancellable }
        drop(chatId) { it in given }
        given.forEach { it.job.cancel() }
    }

    private fun drop(chatId: String?, done: (Adding) -> Boolean) =
        adding.update { all ->
            val left = all[chatId].orEmpty().filterNot(done)
            if (left.isEmpty()) all - chatId else all + (chatId to left)
        }
}

/** This stream, failing as cancelled once [job] is, also when its last read only then came back. */
internal fun InputStream.stoppedWith(job: Job): InputStream =
    object : FilterInputStream(this) {
        override fun read(): Int {
            job.ensureActive()
            return super.read().also { job.ensureActive() }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            job.ensureActive()
            return super.read(b, off, len).also { job.ensureActive() }
        }
    }

/** A file already on the phone is added within this; nothing should flash up for it. */
private const val SHOW_ADDING_AFTER_MS = 400L

/** Says above the input box that an attachment is still coming in, with a button to give it up. */
@Composable
internal fun AddingAttachmentBar(chatId: String?, modifier: Modifier = Modifier) {
    val pending by remember(chatId) { AttachmentsInFlight.cancellable(chatId) }.collectAsState(initial = false)
    var shown by remember(chatId) { mutableStateOf(false) }
    LaunchedEffect(chatId, pending) {
        if (pending) delay(SHOW_ADDING_AFTER_MS)
        shown = pending
    }
    if (!shown) return
    val colors = MaterialTheme.colorScheme
    Surface(modifier = modifier.fillMaxWidth(), color = colors.surfaceVariant, shape = RoundedCornerShape(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(8.dp))
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(R.string.chat_processing_attachment),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { AttachmentsInFlight.cancel(chatId) }, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Default.Close, stringResource(R.string.cancel), Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
}
