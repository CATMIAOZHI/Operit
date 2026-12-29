package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.stream.DisplayTextStream
import com.ai.assistance.operit.util.stream.MutableSharedStreamImpl
import com.ai.assistance.operit.util.stream.Stream
import com.ai.assistance.operit.util.stream.TextStreamEventCarrier
import com.ai.assistance.operit.util.stream.TextStreamEvent
import com.ai.assistance.operit.util.stream.TextStreamEventType
import com.ai.assistance.operit.util.stream.TextStreamRevisionTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun rememberRevisableTextStream(sourceStream: Stream<String>?): Stream<String>? {
    val carrier = sourceStream as? TextStreamEventCarrier ?: return sourceStream

    val initialDisplayStream = remember(sourceStream) {
        DisplayTextStream()
    }
    var displayStream by remember(sourceStream) {
        mutableStateOf<Stream<String>>(initialDisplayStream)
    }

    LaunchedEffect(sourceStream) {
        withContext(Dispatchers.Default) {
            collectRevisableDisplayStream(sourceStream, carrier, initialDisplayStream) {
                withContext(Dispatchers.Main.immediate) { displayStream = it }
            }
        }
    }

    // Only the persisted final message (sourceStream == null) switches to static rendering.
    // EOF can reach this observer before that message, while message.content is still stale.
    return displayStream
}

/** Collects the text with its savepoints and rollbacks, each handed over before the text that follows it. */
internal suspend fun Stream<String>.collectWithRevisions(
    carrier: TextStreamEventCarrier? = this as? TextStreamEventCarrier,
    onEvent: suspend (TextStreamEvent) -> Unit,
    onText: suspend (String) -> Unit,
) {
    val channel = carrier?.eventChannel
    var processedRevisionEventCount = 0
    var processedReplayCharCount = 0
    // Events read ahead of the text. A long run has thousands, so they are fetched once, not per chunk.
    var fetched: List<TextStreamEvent> = emptyList()
    var next = 0

    suspend fun drainDueRevisionEvents() {
        if (channel == null) return
        while (true) {
            if (next == fetched.size) {
                if (channel.replayCount <= processedRevisionEventCount) break
                fetched = (channel as? MutableSharedStreamImpl<TextStreamEvent>)
                    ?.replayFrom(processedRevisionEventCount)
                    ?: channel.replayCache.drop(processedRevisionEventCount)
                next = 0
                if (fetched.isEmpty()) break
            }
            val event = fetched[next]
            if (event.replayCharCount?.let { it > processedReplayCharCount } == true) {
                break
            }
            processedRevisionEventCount++
            next++
            onEvent(event)
        }
    }

    collect { chunk ->
        drainDueRevisionEvents()
        processedReplayCharCount += chunk.length
        onText(chunk)
    }
    drainDueRevisionEvents()
}

internal suspend fun collectRevisableDisplayStream(
    sourceStream: Stream<String>,
    carrier: TextStreamEventCarrier,
    initialDisplayStream: DisplayTextStream,
    onReplacement: suspend (Stream<String>) -> Unit,
) {
    val tracker = TextStreamRevisionTracker()
    var currentDisplayStream = initialDisplayStream

    var failure: Throwable? = null
    try {
        sourceStream.collectWithRevisions(carrier, onEvent = { event ->
            when (event.eventType) {
                TextStreamEventType.SAVEPOINT -> tracker.savepoint(event.id)
                TextStreamEventType.ROLLBACK -> tracker.rollback(event.id)?.toString()?.let { snapshot ->
                    val previousDisplayStream = currentDisplayStream
                    val replacementStream =
                        DisplayTextStream()
                    if (snapshot.isNotEmpty()) {
                        replacementStream.emit(snapshot)
                    }
                    currentDisplayStream = replacementStream
                    onReplacement(replacementStream)
                    previousDisplayStream.close()
                }
            }
        }) { chunk ->
            tracker.append(chunk)
            currentDisplayStream.emit(chunk)
        }
    } catch (error: Exception) {
        failure = error
        if (error is CancellationException) throw error
        // The service owns the turn error; this observer must not crash the UI.
        AppLogger.w("RevisableTextStream", "Display stream ended with an error", error)
    } finally {
        currentDisplayStream.close(failure)
    }
}
