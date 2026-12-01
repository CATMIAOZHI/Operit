package com.ai.assistance.operit.ui.floating

import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.services.ChatServiceCore
import com.ai.assistance.operit.services.FloatingChatService
import com.ai.assistance.operit.services.core.InitialChatLoadFailure
import com.ai.assistance.operit.services.core.ChatHistoryDelegate
import com.ai.assistance.operit.integrations.externalchat.readyScreenOcrChat
import com.ai.assistance.operit.services.core.AttachmentDelegate
import com.ai.assistance.operit.services.floating.FloatingWindowState
import com.ai.assistance.operit.ui.floating.ui.screenocr.screen.addScreenSelection
import com.ai.assistance.operit.ui.floating.ui.fullscreen.screen.clearScreenSelections
import com.ai.assistance.operit.ui.floating.ui.fullscreen.screen.retryVoiceHistory
import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class FloatingScreenSelectionTest {
    private val selection = AttachmentInfo("crop.png", "crop.png", "image/png", 1L)

    private fun window(context: FloatContext, entry: FloatingScreenOcrEntry): FloatingWindowState {
        val window = mock<FloatingWindowState>()
        whenever(context.windowState).thenReturn(window)
        whenever(window.screenOcrEntry).thenReturn(mutableStateOf(entry))
        whenever(window.currentMode).thenReturn(mutableStateOf(FloatingMode.SCREEN_OCR))
        return window
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun externalRequestWaitsForTheOpeningChatBeforeItChoosesTheSendAndCaptureId() = runTest {
        val core = mock<ChatServiceCore>()
        val history = mock<ChatHistoryDelegate>()
        val selected = MutableStateFlow<String?>("old")
        val shown = MutableStateFlow<String?>("old")
        val opening = MutableStateFlow<String?>("new")
        whenever(core.getChatHistoryDelegate()).thenReturn(history)
        whenever(core.currentChatId).thenReturn(selected)
        whenever(core.displayedChatId).thenReturn(shown)
        whenever(history.openingChatId).thenReturn(opening)
        whenever(history.initialSelectionResolved).thenReturn(MutableStateFlow(true))
        whenever(history.initialLoadFailure).thenReturn(MutableStateFlow(null))
        val result = async { readyScreenOcrChat(core) }
        runCurrent()
        assertFalse(result.isCompleted)
        selected.value = "new"
        runCurrent()
        assertFalse(result.isCompleted)
        shown.value = "new"
        assertEquals("new", result.await())
    }

    @Test fun externalEntryWaitsForItsRequestedChatThenPinsTheReadyCore() {
        val entry = FloatingScreenOcrEntry()
        val old = FloatingComposerTarget(mock(), "old")
        val intended = FloatingComposerTarget(mock(), "new")
        entry.bind(old)
        assertEquals(null, entry.target)
        entry.routed(intended.core, "new")
        entry.bind(old)
        entry.bind(old.copy(chatId = "new"))
        entry.bind(null)
        assertEquals(null, entry.target)
        entry.bind(intended)
        entry.bind(intended.copy(core = old.core))
        assertEquals(intended, entry.target)
    }

    @Test fun lateCropCannotAttachAfterChatSwitchOrCoreReplacement() {
        val context = mock<FloatContext>()
        val original = FloatingComposerTarget(mock(), "a")
        val entry = FloatingScreenOcrEntry(target = original)
        window(context, entry)
        val replacement = mock<ChatServiceCore>()
        whenever(context.currentMode).thenReturn(FloatingMode.SCREEN_OCR)
        whenever(context.isComposerTargetCurrent(original)).thenCallRealMethod()
        for (newTarget in listOf(original.copy(chatId = "b"), original.copy(core = replacement))) {
            whenever(context.composerTarget).thenReturn(newTarget)
            assertFalse(context.addScreenSelection(entry, selection))
        }
        verifyNoInteractions(original.core, replacement)
    }

    @Test fun captureForReadyEmptyChatUsesItsNullDraftSlot() {
        val context = mock<FloatContext>()
        val target = FloatingComposerTarget(mock(), null)
        val entry = FloatingScreenOcrEntry().apply { routed(target.core, null); bind(target) }
        val window = window(context, entry)
        val attachments = AttachmentDelegate(mock(), mock())
        whenever(context.currentMode).thenReturn(FloatingMode.SCREEN_OCR)
        whenever(context.isComposerTargetCurrent(target)).thenReturn(true)
        whenever(target.core.getAttachmentDelegate()).thenReturn(attachments)
        assertTrue(context.addScreenSelection(entry, selection))
        assertEquals(selection.copy(isScreenSelection = true), attachments.attachmentsFor(null).single())
        window.screenOcrEntry.value = FloatingScreenOcrEntry(target = target)
        assertFalse(context.addScreenSelection(entry, selection))
    }

    @Test fun clearingCropsUsesTheShownInstancesAndKeepsOtherImagesAndChats() {
        val context = mock<FloatContext>()
        val target = FloatingComposerTarget(mock(), "A")
        val entry = FloatingScreenOcrEntry(target = target)
        window(context, entry)
        val attachments = AttachmentDelegate(mock(), mock())
        whenever(target.core.getAttachmentDelegate()).thenReturn(attachments)
        whenever(context.isComposerTargetCurrent(target)).thenReturn(true)
        val photo = selection.copy(filePath = "other.png")
        attachments.addAttachments(listOf(photo), "A")
        assertTrue(context.addScreenSelection(entry, selection))
        val shown = attachments.attachmentsFor("A")
        val crop = shown.single { it.isScreenSelection }
        assertFalse(crop.fileName == photo.fileName)
        attachments.addAttachments(listOf(crop), "B")

        val replacement = crop.copy()
        attachments.updateAttachments(listOf(photo, replacement), "A")
        context.clearScreenSelections(target, shown)
        assertSame(replacement, attachments.attachmentsFor("A").single { it.isScreenSelection })
        whenever(context.isComposerTargetCurrent(target)).thenReturn(false)
        context.clearScreenSelections(target, attachments.attachmentsFor("A"))
        assertSame(replacement, attachments.attachmentsFor("A").single { it.isScreenSelection })
        whenever(context.isComposerTargetCurrent(target)).thenReturn(true)
        context.clearScreenSelections(target, attachments.attachmentsFor("A"))
        assertSame(photo, attachments.attachmentsFor("A").single())
        assertSame(crop, attachments.attachmentsFor("B").single())
        attachments.updateAttachments(listOf(crop), "A")
        context.clearScreenSelections(target, attachments.attachmentsFor("A"))
        assertTrue(attachments.attachmentsFor("A").isEmpty())
    }

    @Test fun screenSelectionProvenanceStaysOutOfSerializedAttachments() {
        val gson = com.google.gson.Gson()
        val json = gson.toJson(selection)
        assertEquals(json, gson.toJson(selection.copy(isScreenSelection = true)))
        assertFalse(gson.fromJson(json, AttachmentInfo::class.java).isScreenSelection)
    }

    @Test fun voiceHistoryRetryUsesTheDisplayedCoreAndTheOriginalFailureGeneration() {
        val context = mock<FloatContext>()
        val service = mock<FloatingChatService>()
        val core = mock<ChatServiceCore>()
        val replacement = mock<ChatServiceCore>()
        val history = mock<ChatHistoryDelegate>()
        val failure = InitialChatLoadFailure("A", 8)
        whenever(context.chatService).thenReturn(service)
        whenever(core.getChatHistoryDelegate()).thenReturn(history)
        whenever(service.getChatCoreOrNull()).thenReturn(replacement)
        context.retryVoiceHistory(core, failure)
        verifyNoInteractions(history)
        whenever(service.getChatCoreOrNull()).thenReturn(core)
        context.retryVoiceHistory(core, failure)
        verify(history).retryInitialLoad(failure)
    }
}
