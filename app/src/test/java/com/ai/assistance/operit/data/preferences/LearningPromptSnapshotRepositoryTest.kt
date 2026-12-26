package com.ai.assistance.operit.data.preferences

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import android.content.Context
import android.content.SharedPreferences
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class LearningPromptSnapshotRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    private fun repo(chat: String) = LearningPromptSnapshotRepository(folder.root, chat)

    @Test fun `a bound lane skips private prompt files and a new epoch reads them again`() = runBlocking {
        val snapshot = repo("orbit")
        var reads = 0
        suspend fun compose(lane: String) =
            snapshot.resolveSystem(emptyMap(), "true:FULL", lane, emptySet()) {
                reads++
                "private file version $reads" to mapOf("runtime" to "side chat material")
            }
        assertEquals("private file version 1", compose("main"))
        assertEquals("private file version 1", compose("main"))
        assertEquals("private file version 2", compose("voice"))
        snapshot.beginEpoch("next summary")
        assertEquals("private file version 3", compose("main"))
        assertEquals(3, reads)
    }

    @Test fun `a concurrent build or delete invalidates the current prompt read session`() = runBlocking {
        val retired = setOf("old")
        LearningPromptSnapshotRepository.withPromptReads {
            repo("chat").bindSystem("first", emptyMap(), protocol = "new")
            assertEquals("first", repo("chat").boundSystem("new", "main", retired))
            LearningPromptSnapshotRepository.withPromptReads {
                repo("chat").delete()
                repo("chat").bindSystem("second", emptyMap(), protocol = "new")
            }
            assertEquals("second", repo("chat").boundSystem("new", "main", retired))
            assertNull(repo("chat").boundSystem("new", "voice", retired))
            assertNull(repo("chat").boundSystem("next", "main", setOf("new")))
        }
    }

    @Test fun `an app update rebuilds the prefix once and a summary epoch keeps the build`() = runBlocking {
        fun build(version: String) = LearningPromptSnapshotRepository(folder.root, "chat", version)
        build("1").bindMemoryScope("global")
        assertEquals("old tools", build("1").bindSystem("old tools", emptyMap()))
        assertEquals("old tools", build("1").latestSystem()?.system)
        assertNull(build("2").latestSystem())
        build("2").bindMemoryScope("global")
        assertEquals("new tools", build("2").bindSystem("new tools", emptyMap()))
        build("2").beginEpoch("summary")
        assertEquals("after summary", build("2").bindSystem("after summary", emptyMap()))
        build("2").bindMemoryScope("global")
        assertEquals("after summary", build("2").bindSystem("later candidate", emptyMap()))
    }

    @Test fun `a prefix from another build asks for nothing because the next message replaces it`() = runBlocking {
        fun build(version: String) = LearningPromptSnapshotRepository(folder.root, "chat", version)
        build("1").bindMemoryScope("global")
        build("1").bindSystem("old rules", emptyMap())
        build("1").markChatChanged()
        assertTrue(build("1").status(mock()).needsRebuild)
        assertEquals(LearningPromptSnapshotRepository.Status(false, false), build("2").status(mock()))
    }

    @Test fun `accepted persona revision clears stale prefix while unchanged revision preserves cache`() = runBlocking {
        repo("orbit").bindMemoryScope("orbit-a", "soul-v1")
        repo("orbit").beginEpoch("")
        assertEquals("old persona", repo("orbit").bindSystem("old persona", emptyMap()))
        repo("orbit").bindMemoryScope("orbit-a", "soul-v1")
        assertEquals("old persona", repo("orbit").bindSystem("candidate", emptyMap()))
        repo("orbit").bindMemoryScope("orbit-a", "soul-v2")
        repo("orbit").beginEpoch("")
        assertEquals("new persona", repo("orbit").bindSystem("new persona", emptyMap()))
        repo("orbit").bindMemoryScope("orbit-a", "soul-v2")
        assertEquals("new persona", repo("orbit").bindSystem("later candidate", emptyMap()))
    }

    @Test fun `private scope migration replaces global user skills and complete system without affecting other chats`() = runBlocking {
        for (chat in listOf("orbit", "ordinary")) {
            repo(chat).beginEpoch("")
            repo(chat).getOrPut("user") { "global user" }
            repo(chat).getOrPut("skill_catalog") { "global learned skill" }
            repo(chat).bindSystem("global system", emptyMap())
        }
        repo("orbit").bindMemoryScope("orbit-a")
        repo("orbit").beginEpoch("")
        assertEquals("private user", repo("orbit").getOrPut("user") { "private user" })
        assertEquals("private skill", repo("orbit").getOrPut("skill_catalog") { "private skill" })
        assertEquals("private system", repo("orbit").bindSystem("private system", emptyMap()))
        repo("orbit").bindMemoryScope("orbit-a")
        assertEquals("private system", repo("orbit").bindSystem("replacement", emptyMap()))
        repo("orbit").beginEpoch("compressed")
        repo("orbit").bindMemoryScope("orbit-a")
        assertEquals("compressed system", repo("orbit").bindSystem("compressed system", emptyMap()))
        assertEquals("global system", repo("ordinary").bindSystem("replacement", emptyMap()))
    }

    @Test fun `configuration changes flag only their chat while dynamic candidates remain frozen`() = runBlocking {
        val context = mock<Context>()
        val prefs = mock<SharedPreferences>()
        whenever(context.getSharedPreferences(any(), any())).thenReturn(prefs)
        whenever(prefs.getString(any(), any())).thenReturn("")
        for (chat in listOf("a", "b")) {
            repo(chat).bindMemoryScope("global")
            repo(chat).trackConfiguration("workspace", "")
            repo(chat).bindSystem("original", emptyMap())
        }
        repo("a").bindSystem("dynamic worldbook", emptyMap())
        assertFalse(repo("a").status(context).needsRebuild)
        repo("a").trackConfiguration("workspace", "new rule")
        assertTrue(repo("a").status(context).needsRebuild)
        assertFalse(repo("b").status(context).needsRebuild)
        assertEquals("original", repo("a").bindSystem("new system", emptyMap()))
        repo("a").beginEpoch("summary")
        repo("a").trackConfiguration("workspace", "")
        repo("a").bindSystem("fresh", emptyMap())
        assertFalse(repo("a").status(context).needsRebuild)
        repo("a").markChatChanged()
        assertTrue(repo("a").status(context).needsRebuild)
    }

    @Test fun `old chats retain complete prefixes after restart while new chats use latest`() = runBlocking {
        repo("old").beginEpoch("")
        assertEquals("v1", repo("old").bindSystem("v1", mapOf("user" to "one")))
        assertEquals("v1", repo("old").bindSystem("v2", mapOf("user" to "two")))
        repo("new").beginEpoch("")
        assertEquals("v2", repo("new").bindSystem("v2", mapOf("user" to "two")))
        assertEquals("v1", repo("old").bindSystem("v3", emptyMap()))
    }

    @Test fun `confirmed rebuild affects only selected chat and reloads learnable inputs`() = runBlocking {
        listOf("a", "b").forEach {
            repo(it).beginEpoch("")
            repo(it).getOrPut("notes") { "old notes" }
            repo(it).bindSystem("old system", emptyMap())
        }
        repo("a").delete()
        repo("a").beginEpoch("")
        assertEquals("new notes", repo("a").getOrPut("notes") { "new notes" })
        assertEquals("new system", repo("a").bindSystem("new system", emptyMap()))
        assertEquals("old notes", repo("b").getOrPut("notes") { "new notes" })
        assertEquals("old system", repo("b").bindSystem("new system", emptyMap()))
    }

    @Test fun `successful compression refreshes once and other chats remain unchanged`() = runBlocking {
        listOf("a", "b").forEach {
            repo(it).beginEpoch("")
            repo(it).getOrPut("skill_catalog") { "v1" }
            repo(it).bindSystem("v1", emptyMap())
        }
        repo("a").beginEpoch("persisted summary")
        assertEquals("v2", repo("a").getOrPut("skill_catalog") { "v2" })
        assertEquals("v2", repo("a").bindSystem("v2", emptyMap()))
        repo("a").beginEpoch("persisted summary")
        assertEquals("v2", repo("a").bindSystem("v3", emptyMap()))
        assertEquals("v1", repo("b").bindSystem("v3", emptyMap()))
    }

    @Test fun `group members have separate identities in one chat and protocol changes require rebuild`() = runBlocking {
        repo("group").beginEpoch("")
        repo("group").bindSystem("Alice", emptyMap(), "native", "alice")
        assertEquals("Bob", repo("group").bindSystem("Bob", emptyMap(), "native", "bob"))
        assertEquals("Alice", repo("group").bindSystem("new Alice", emptyMap(), "native", "alice"))
        try {
            repo("group").bindSystem("Alice XML", emptyMap(), "xml", "alice")
            fail("Incompatible tool instructions must not be sent")
        } catch (_: LearningPromptSnapshotRepository.IncompatiblePrefixException) { }
        repo("group").delete()
        assertEquals("Alice XML", repo("group").bindSystem("Alice XML", emptyMap(), "xml", "alice"))
    }

    @Test fun `a prompt saved under a retired protocol is rebuilt once`() = runBlocking {
        repo("cli").beginEpoch("")
        repo("cli").bindSystem("cli prompt", emptyMap(), "true:CLI")
        val retired = setOf("true:CLI", "false:CLI")
        assertEquals("full prompt", repo("cli").bindSystem("full prompt", emptyMap(), "true:FULL", retiredProtocols = retired))
        assertEquals("full prompt", repo("cli").bindSystem("later", emptyMap(), "true:FULL", retiredProtocols = retired))
    }

    @Test fun `manual changes mark existing chats pending without changing their prefixes`() = runBlocking {
        val context = mock<Context>()
        val prefs = mock<SharedPreferences>()
        val revisions = mutableMapOf("user" to "one")
        whenever(context.getSharedPreferences(any(), any())).thenReturn(prefs)
        whenever(prefs.getString(any(), any())).thenAnswer { revisions[it.getArgument<String>(0)].orEmpty() }
        listOf("old", "new").forEach { repo(it).bindMemoryScope("global") }
        repo("old").bindSystem("original", revisions.toMap())
        assertFalse(repo("old").status(context).needsRebuild)
        revisions["user"]="two"
        assertTrue(repo("old").status(context).needsRebuild)
        assertEquals("original", repo("old").bindSystem("updated", revisions.toMap()))
        repo("new").bindSystem("updated", revisions.toMap())
        assertFalse(repo("new").status(context).needsRebuild)
        assertTrue(repo("old").status(context).needsRebuild)
    }

    @Test fun `package settings changes notify existing snapshots until rebuild or compression`() = runBlocking {
        val context = mock<Context>()
        val prefs = mock<SharedPreferences>()
        val revisions = mutableMapOf("settings" to "packages-enabled")
        whenever(context.getSharedPreferences(any(), any())).thenReturn(prefs)
        whenever(prefs.getString(any(), any())).thenAnswer { revisions[it.getArgument<String>(0)].orEmpty() }
        listOf("old", "new").forEach { repo(it).bindMemoryScope("global") }
        repo("old").beginEpoch("")
        repo("old").bindSystem("old package catalog", revisions.toMap())
        revisions["settings"] = "packages-disabled"
        assertTrue(repo("old").status(context).needsRebuild)
        assertEquals("old package catalog", repo("old").bindSystem("new catalog", revisions.toMap()))
        repo("new").bindSystem("new catalog", revisions.toMap())
        assertFalse(repo("new").status(context).needsRebuild)
        repo("old").beginEpoch("persisted summary")
        repo("old").bindSystem("new catalog", revisions.toMap())
        assertFalse(repo("old").status(context).needsRebuild)
    }
}
