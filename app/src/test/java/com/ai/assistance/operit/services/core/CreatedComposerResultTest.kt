package com.ai.assistance.operit.services.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CreatedComposerResultTest {
    @Test
    fun closingDuringInsertRestoresToTheCommittedChat() = runBlocking {
        val inserting = CompletableDeferred<Unit>()
        val committed = CompletableDeferred<Unit>()
        val owners = mutableListOf<String?>()
        val request = FirstComposerChat(1, { error("Closed chat must not send") }, owners::add)
        val job = launch {
            request.persist {
                inserting.complete(Unit)
                committed.await()
                "created"
            }
        }
        job.invokeOnCompletion { request.finish() }
        inserting.await()
        job.cancel()
        committed.complete(Unit)
        job.join()
        assertEquals(listOf("created"), owners)
    }

    @Test
    fun firstReadFailureAndSkippedCreationKeepDifferentOwners() = runBlocking {
        val owners = mutableListOf<String?>()
        FirstComposerChat(1, { error("Not ready") }, owners::add).finish()
        val unreadable = FirstComposerChat(1, { error("Not ready") }, owners::add)
        unreadable.persist { "created" }
        unreadable.finish()
        assertEquals(listOf(null, "created"), owners)
    }

    @Test
    fun readyChatHandsOffWithoutReportingARejection() = runBlocking {
        val sent = mutableListOf<String>()
        val ready = FirstComposerChat(1, sent::add) { error("Already handed off") }
        ready.persist { "created" }
        ready.dispatch(1)
        ready.finish()
        assertEquals(listOf("created"), sent)
    }

    @Test
    fun reopeningTheSameFirstChatDuringItsFirstReadKeepsTheDraftUnsent() = runBlocking {
        val owners = mutableListOf<String?>()
        val first = FirstComposerChat(1, { error("Superseded send") }, owners::add)
        first.persist { "created" }
        first.dispatch(3)
        first.finish()
        assertEquals(listOf("created"), owners)
    }

    @Test
    fun localChatAndPersistedChatCanDifferDuringCreation() {
        val selection = CreatedChatSelection(created = "C", previousRuntime = "B", previousPersisted = "A")
        assertEquals(true, selection.canPublish(persisted = "A", selected = "B", opening = "C"))
        assertEquals(false, selection.canPublish(persisted = "D", selected = "B", opening = "C"))
        assertEquals(false, selection.canPublish(persisted = "A", selected = "D", opening = "C"))
        assertEquals(false, selection.canPublish(persisted = "A", selected = "B", opening = "D"))
    }

    @Test
    fun firstChatOnlyPublishesOverTheCapturedEmptySelection() {
        val selection = CreatedChatSelection(created = "C", previousRuntime = null, previousPersisted = null)
        assertEquals(true, selection.canPublish(persisted = null, selected = null, opening = "C"))
        assertEquals(false, selection.canPublish(persisted = "D", selected = null, opening = "C"))
        assertEquals(false, selection.canPublish(persisted = null, selected = null, opening = "D"))
    }

    @Test
    fun firstSendWaitsForItsOwnSelectedAndDisplayedChat() {
        assertNull(createdComposerResult("B", null, null, null, "B", null))
        assertNull(createdComposerResult("B", null, "B", null, null, null))
        assertEquals(true, createdComposerResult("B", null, "B", "B", null, null))
    }

    @Test
    fun newerOpeningRejectsFirstSendEvenBeforeSelectionChanges() {
        assertEquals(false, createdComposerResult("B", null, null, null, "C", null))
        assertEquals(false, createdComposerResult("B", null, "B", "B", "C", null))
        assertEquals(false, createdComposerResult("B", null, "C", "C", null, null))
    }

    @Test
    fun regularCreationWaitsOnOriginalChatAndStopsOnFailure() {
        assertNull(createdComposerResult("B", "A", "A", "A", "B", null))
        assertEquals(false, createdComposerResult("B", "A", "C", "A", "B", null))
        assertEquals(false, createdComposerResult("B", "A", "B", null, null, "B"))
        assertEquals(true, createdComposerResult("B", "A", "B", "B", "B", "A"))
    }
}
