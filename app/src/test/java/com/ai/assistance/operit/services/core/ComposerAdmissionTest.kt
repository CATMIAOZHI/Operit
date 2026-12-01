package com.ai.assistance.operit.services.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerAdmissionTest {
    @Test
    fun switchingDuringPreparationRejectsTheHandoffAndAnyFallback() = runBlocking {
        var selected = "A"
        val admission = ComposerAdmission { selected == "A" }
        val prepared = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val send = async {
            assertTrue(admission.canPrepare())
            prepared.complete(Unit)
            resume.await()
            admission.admit()
        }
        prepared.await()
        selected = "B"
        resume.complete(Unit)
        assertFalse(send.await())
        selected = "A"
        assertFalse(admission.canPrepare())
    }

    @Test
    fun heldSummaryCanFinishAfterItsWindowCloses() {
        var visible = true
        val admission = ComposerAdmission { visible }
        assertTrue(admission.admit())
        visible = false
        assertTrue(admission.admit())
    }

    @Test
    fun firstSendUsesTheCreatedSelectionAndRejectsALaterRoundTripToTheSameChat() {
        val generation = MutableStateFlow(0L)
        // The empty composer has opened its new chat before model preparation starts.
        generation.value = 1L
        val staying = ComposerAdmission.forSelection(generation) { true }
        val preparing = ComposerAdmission.forSelection(generation) { true }
        assertTrue(staying.admit())
        assertTrue(preparing.canPrepare())
        generation.value = 2L
        generation.value = 3L
        assertFalse(preparing.admit())
        assertTrue(staying.admit())
    }

    @Test
    fun inlineRejectionAndLaterCompletionNotifyTheCallerOnce() {
        val results = mutableListOf<Boolean>()
        lateinit var complete: (Boolean) -> Unit
        assertFalse(submitWithComposerResult(results::add) { report ->
            complete = report
            report(false)
            false
        })
        complete(true)
        assertEquals(listOf(false), results)

        results.clear()
        assertTrue(submitWithComposerResult(results::add) { report ->
            complete = report
            true
        })
        assertTrue(results.isEmpty())
        complete(false)
        complete(false)
        assertEquals(listOf(false), results)
    }
}
