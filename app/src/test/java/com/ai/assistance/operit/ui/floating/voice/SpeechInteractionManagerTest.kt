package com.ai.assistance.operit.ui.floating.voice

import android.content.Context
import android.view.View
import android.view.inputmethod.InputMethodManager
import com.ai.assistance.operit.api.speech.SpeechService
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class SpeechInteractionManagerTest {
    private fun composerContext(): Context {
        val context = mock<Context>()
        val keyboard = mock<InputMethodManager>()
        whenever(context.getSystemService(Context.INPUT_METHOD_SERVICE)).thenReturn(keyboard)
        whenever(context.getString(any<Int>())).thenReturn("status")
        return context
    }

    @Test
    fun constructingManagerDoesNotLoadRecognitionProfile() = runTest {
        val context = composerContext()
        val manager = SpeechInteractionManager(context, backgroundScope, { _, _ -> }, {})
        try {
            testScheduler.runCurrent()
            assertNull(manager.speechService)
            assertEquals(SpeechService.RecognitionState.UNINITIALIZED, manager.recognitionStateFlow.value)
            assertEquals(SpeechService.RecognitionResult(""), manager.recognitionResultFlow.value)
            assertEquals(SpeechService.RecognitionError(0, ""), manager.recognitionErrorFlow.value)
            assertEquals(0f, manager.volumeLevelFlow.value, 0f)
        } finally {
            manager.cleanup()
        }
        verify(context, never()).applicationContext
    }

    @Test
    fun releasingDuringSlowLoadDoesNotStartTheMicrophoneLater() = runTest {
        mockStatic(AppLogger::class.java).use {
            val pending = CompletableDeferred<SpeechService>()
            val manager = SpeechInteractionManager(composerContext(), backgroundScope, { _, _ -> }, {},
                loadRecognizer = { withContext(NonCancellable) { pending.await() } })
            try {
                manager.claimFocusWithoutKeyboard(mock<View>())
                manager.startListening(captureEarly = true)
                testScheduler.runCurrent()
                assertTrue(manager.isPreparing)
                manager.stopListening(isCancel = true)
                pending.complete(mock<SpeechService>())
                testScheduler.runCurrent()
                assertNull(manager.speechService)
                assertFalse(manager.isPreparing || manager.isRecording || manager.isProcessingSpeech)
            } finally {
                pending.cancel()
                manager.cleanup()
            }
        }
    }

    @Test
    fun failedLoadCanBeRetriedOnTheNextPress() = runTest {
        mockStatic(AppLogger::class.java).use {
            var attempts = 0
            var failures = 0
            val retry = CompletableDeferred<SpeechService>()
            val manager = SpeechInteractionManager(composerContext(), backgroundScope, { _, _ -> }, {},
                loadRecognizer = {
                    if (++attempts == 1) error("profile unavailable")
                    retry.await()
                })
            try {
                manager.claimFocusWithoutKeyboard(mock<View>())
                manager.startListening(onStartFailure = { failures++ })
                testScheduler.runCurrent()
                assertEquals(1, failures)
                assertFalse(manager.isPreparing)
                manager.startListening(onStartFailure = { failures++ })
                testScheduler.runCurrent()
                assertEquals(2, attempts)
                assertEquals(1, failures)
                assertTrue(manager.isPreparing)
                manager.stopListening(isCancel = true)
                testScheduler.runCurrent()
            } finally {
                retry.cancel()
                manager.cleanup()
            }
        }
    }
}
