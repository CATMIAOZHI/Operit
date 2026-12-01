package com.ai.assistance.operit.core.agent.collaboration

import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CollaborationStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private class Files : CollaborationFileAccess {
        val writes = mutableListOf<String>()
        val reads = mutableListOf<File>()
        /** How many archived entries were written in all. */
        var archivedEntriesWritten = 0
        var failManifest = false
        var silentlyDropManifest = false
        var failPublishedDirectorySync = false
        private var manifestPublished = false
        override fun exists(file: File) = file.exists()
        override fun open(file: File) = file.inputStream().also { reads.add(file) }
        override fun write(file: File, encode: (OutputStream) -> Unit) {
            if (failManifest && file.name == "manifest.json") error("disk failure")
            file.parentFile!!.mkdirs()
            if (silentlyDropManifest && file.name == "manifest.json") {
                File(file.path + ".new").outputStream().use(encode)
                return
            }
            file.outputStream().use(encode)
            manifestPublished = file.name == "manifest.json"
            writes.add(file.name)
            if (file.parentFile.name == CollaborationStore.DIRECTORY)
                archivedEntriesWritten += Regex("\"archived\":true").findAll(file.readText()).count()
        }

        override fun syncDirectory(directory: File) {
            val published = manifestPublished
            manifestPublished = false
            if (published && failPublishedDirectorySync) throw IOException("directory sync failed after rename")
        }
    }
    private fun agent(root: String) = CollaborationAgent(root, "/root", root)

    @Test fun `silent manifest rename failure preserves the pre-migration generation until retry`() {
        val files = Files()
        val dir = File(temp.root, CollaborationStore.DIRECTORY).apply { mkdirs() }
        val legacy = File(temp.root, CollaborationStore.LEGACY).apply { writeText("{}") }
        val segment = File(dir, "11111111-1111-1111-1111-111111111111.json")
        val original = agent("r").copy(systemPrompt = "旧内容")
        segment.writeText(Json.encodeToString(CollaborationState(agents = listOf(original))))
        val manifest = File(dir, "manifest.json")
        val oldManifest = """{"version":3,"trees":{"r":"${segment.name}"}}"""
        manifest.writeText(oldManifest)
        val store = CollaborationStore(temp.root, files)
        val index = store.loadIndex()
        val next = index.update(index.agents.single().copy(lastError = "updated"))
        files.silentlyDropManifest = true
        assertThrows(IOException::class.java) { store.save(next) }
        assertEquals(oldManifest, manifest.readText())
        assertTrue(segment.isFile)
        assertTrue(legacy.isFile)
        assertEquals(original, CollaborationStore(temp.root, files).load().agents.single())
        files.silentlyDropManifest = false
        store.save(next)
        assertEquals(original.copy(lastError = "updated"), CollaborationStore(temp.root, files).load().agents.single())
        assertFalse(segment.exists())
        assertFalse(legacy.exists())
    }

    @Test fun `failed directory sync keeps both generations and permits republishing the old state`() {
        val files = Files()
        val store = CollaborationStore(temp.root, files)
        val original = agent("r").copy(finalAnswer = "old")
        val old = store.save(CollaborationState(agents = listOf(original)))
        val oldEntry = old.agents.single()
        val dir = File(temp.root, CollaborationStore.DIRECTORY)
        val oldPayload = File(dir, "details/${oldEntry.answerFile}")
        val oldSegment = dir.listFiles()!!.single { it.isFile && it.name != "manifest.json" }
        files.failPublishedDirectorySync = true
        val changed = old.update(oldEntry.copy(finalAnswer = "new", answerFile = null))
        assertThrows(IOException::class.java) { store.save(changed) }
        assertTrue(oldPayload.isFile)
        assertTrue(oldSegment.isFile)
        val reopened = CollaborationStore(temp.root, files)
        val visible = reopened.loadIndex()
        assertEquals("new", reopened.details(visible.agents.single()).finalAnswer)
        reopened.save(visible)
        assertTrue(oldPayload.isFile)
        assertTrue(oldSegment.isFile)
        files.failPublishedDirectorySync = false
        store.save(old)
        assertEquals(original, CollaborationStore(temp.root, files).load().agents.single())
    }

    @Test fun `completed payload stays on disk across queued mail failed commit retry and resume`() {
        val files = Files()
        val store = CollaborationStore(temp.root, files)
        val worker = CollaborationAgent("a", "/root/worker", "w", systemPrompt = "worker instructions",
            inheritedSystem = "parent instructions", inheritedHistory = listOf(CollaborationTurn("USER", "long 会话")),
            status = CollaborationStatus.COMPLETED, finalAnswer = "answer")
        val mail = AgentMessage("notification", worker.path, "/root", AgentMessageKind.FINAL_ANSWER, "answer")
        val finished = CollaborationState(agents = listOf(agent("a"), worker)).enqueue("a", mail)
        val index = store.save(finished)
        val cold = index.find("a", worker.path)!!
        assertTrue(cold.systemPrompt.isEmpty() && cold.inheritedHistory.isEmpty())
        assertNull(cold.finalAnswer)
        assertNotNull(cold.detailFile)
        val next = index.acknowledge("a", "/root", setOf(mail.id)).enqueue("a",
            AgentMessage("followup", "/root", worker.path, AgentMessageKind.NEW_TASK, "continue"))
        files.failManifest = true
        assertThrows(IllegalStateException::class.java) { store.save(next) }
        val old = CollaborationStore(temp.root, files).load()
        assertEquals(listOf(mail), old.find("a", "/root")!!.messages)
        assertEquals(worker.fullSystemPrompt(), old.find("a", worker.path)!!.fullSystemPrompt())
        files.failManifest = false
        val committed = store.save(next)
        assertEquals(cold.detailFile, committed.find("a", worker.path)!!.detailFile)
        assertEquals(cold.answerFile, committed.find("a", worker.path)!!.answerFile)
        files.reads.clear()
        val restart = CollaborationStore(temp.root, files)
        val restored = restart.loadIndex()
        assertFalse(files.reads.any { it.parentFile.name == "details" })
        val resumed = restart.details(restored.find("a", worker.path)!!)
        assertEquals(worker.fullSystemPrompt(), resumed.fullSystemPrompt())
        assertEquals(worker.inheritedHistory, resumed.inheritedHistory)
        assertEquals(worker.finalAnswer, resumed.finalAnswer)
        assertEquals(listOf("followup"), resumed.messages.map { it.id })
        assertTrue(restored.find("a", "/root")!!.messages.isEmpty())
        val running = restart.save(restored.update(resumed.copy(status = CollaborationStatus.RUNNING)))
        assertEquals(cold.detailFile, running.find("a", worker.path)!!.detailFile)
        val archived = restart.save(running.archive(setOf(worker.chatId)))
        assertNull(archived.agents.single { it.archived }.detailFile)
        assertNull(CollaborationStore(temp.root, files).load().agents.single { it.archived }.finalAnswer)
    }

    @Test fun `same tree metadata never opens peer payloads and a followup reads only its context`() {
        val files = Files()
        val store = CollaborationStore(temp.root, files)
        val workers = (1..12).map { i -> CollaborationAgent("a", "/root/w$i", "w$i",
            status = CollaborationStatus.COMPLETED, systemPrompt = "上下文$i".repeat(1024), finalAnswer = "answer$i") }
        val index = store.save(CollaborationState(agents = listOf(agent("a")) + workers))
        val worker = index.find("a", "/root/w2")!!
        files.reads.clear()
        files.writes.clear()
        val next = index.enqueue("a", AgentMessage("id", "/root", worker.path, AgentMessageKind.NEW_TASK, "resume"))
        val queued = store.save(next)
        val entry = queued.find("a", worker.path)!!
        val running = store.save(queued.update(entry.copy(status = CollaborationStatus.RUNNING)))
        assertEquals(listOf("manifest.json", "manifest.json"), files.reads.map { it.name })
        assertEquals(4, files.writes.size) // Two lightweight tree generations and their manifests.
        val active = running.find("a", worker.path)!!
        files.reads.clear()
        assertEquals(workers[1].systemPrompt, store.context(active).systemPrompt)
        assertEquals(workers[1].systemPrompt, store.context(active).systemPrompt)
        assertEquals(listOf(worker.detailFile), files.reads.map { it.name })
        files.reads.clear()
        val completed = store.save(running.update(active.copy(status = CollaborationStatus.COMPLETED,
            finalAnswer = "second answer", answerFile = null)))
        assertEquals(listOf("manifest.json"), files.reads.map { it.name })
        assertEquals(worker.detailFile, completed.find("a", worker.path)!!.detailFile)
        val backup = temp.newFolder("payload-backup")
        store.copyForBackup(backup)
        val recovered = CollaborationStore(backup, files).load().find("a", worker.path)!!
        assertEquals("second answer", recovered.finalAnswer)
        assertEquals(workers[1].systemPrompt, recovered.systemPrompt)
    }

    @Test fun `first indexed legacy migration retains cold fields and rolls back its mailbox`() {
        val files = Files()
        val worker = CollaborationAgent("a", "/root/worker", "w", status = CollaborationStatus.COMPLETED,
            systemPrompt = "旧提示", finalAnswer = "旧结果", inheritedHistory = listOf(CollaborationTurn("USER", "旧记录")))
        val state = CollaborationState(agents = listOf(agent("a"), worker))
        val legacyFile = File(temp.root, CollaborationStore.LEGACY)
        legacyFile.writeText(Json.encodeToString(state))
        val store = CollaborationStore(temp.root, files)
        val indexed = store.loadIndex()
        assertTrue(indexed.find("a", worker.path)!!.inheritedHistory.isEmpty())
        val message = AgentMessage("one", "/root", worker.path, AgentMessageKind.MESSAGE, "新消息")
        val next = indexed.enqueue("a", message)
        files.failManifest = true
        assertThrows(IllegalStateException::class.java) { store.save(next) }
        assertTrue(legacyFile.isFile)
        assertEquals(state, CollaborationStore(temp.root, files).load())
        files.failManifest = false
        store.save(next)
        assertFalse(legacyFile.exists())
        assertEquals(worker.copy(messages = listOf(message)),
            CollaborationStore(temp.root, files).load().find("a", worker.path))
    }

    @Test fun `failed terminal notification cannot expose new bytes or collect a shared context`() {
        val files = Files()
        val store = CollaborationStore(temp.root, files)
        val a = CollaborationAgent("r", "/root/a", "a", systemPrompt = "同一份", status = CollaborationStatus.RUNNING)
        val b = a.copy(path = "/root/b", chatId = "b")
        val active = store.save(CollaborationState(agents = listOf(agent("r"), a, b)))
        val first = active.find("r", a.path)!!
        val second = active.find("r", b.path)!!
        assertEquals(first.detailFile, second.detailFile)
        val mail = AgentMessage("id", a.path, "/root", AgentMessageKind.FINAL_ANSWER, "done")
        val finished = active.update(first.copy(status = CollaborationStatus.COMPLETED, finalAnswer = "done"))
            .enqueue("r", mail)
        files.failManifest = true
        assertThrows(IllegalStateException::class.java) { store.save(finished) }
        val afterCrash = CollaborationStore(temp.root, files).load()
        assertEquals(a, afterCrash.find("r", a.path))
        assertTrue(afterCrash.find("r", "/root")!!.messages.isEmpty())
        files.failManifest = false
        val retried = store.save(finished)
        assertEquals(listOf(mail), retried.find("r", "/root")!!.messages)
        assertEquals("done", store.details(retried.find("r", a.path)!!).finalAnswer)
        store.save(retried.acknowledge("r", "/root", setOf(mail.id)).archive(setOf(a.chatId)))
        assertEquals(b, CollaborationStore(temp.root, files).load().find("r", b.path))
    }

    @Test fun `one changed tree does not rewrite other histories`() {
        val files = Files()
        val store = CollaborationStore(temp.root, files)
        val a = agent("a")
        val state = CollaborationState(agents = listOf(a, agent("b")))
        store.save(state)
        files.writes.clear()
        store.save(state.update(a.copy(finalAnswer = "finished")))
        assertEquals(3, files.writes.size) // Answer content, one tree and one manifest.
        files.writes.clear()
        store.save(state.update(a.copy(finalAnswer = "finished")))
        assertTrue(files.writes.isEmpty())
        assertEquals("finished", CollaborationStore(temp.root, files).load().find("a", "/root")!!.finalAnswer)
    }

    @Test fun `archived agents live in their own file and are not rewritten by live work`() {
        val files = Files()
        val store = CollaborationStore(temp.root, files)
        val root = agent("a")
        val old = CollaborationAgent("a", "/root/old", "old-chat", inheritedHistory =
            listOf(CollaborationTurn("USER", "long history")), systemPrompt = "prompt")
        val worker = CollaborationAgent("a", "/root/worker", "worker-chat")
        val archived = CollaborationState(agents = listOf(root, old, worker)).archive(setOf("old-chat"))
        val slim = archived.agents.single { it.archived }
        assertTrue(slim.inheritedHistory.isEmpty() && slim.systemPrompt.isEmpty())
        store.save(archived)
        files.writes.clear()
        val busy = archived.update(worker.copy(status = CollaborationStatus.RUNNING))
        store.save(busy)
        assertEquals(2, files.writes.size) // the live tree and the manifest; the archive stays
        val loaded = CollaborationStore(temp.root, files).load()
        assertEquals(busy.agents.toSet(), loaded.agents.toSet())
        assertNull(loaded.find("a", "/root/old"))
        val backup = temp.newFolder("backup")
        store.copyForBackup(backup)
        assertEquals(busy.agents.toSet(), CollaborationStore(backup, files).load().agents.toSet())
    }

    @Test fun `failed multi tree commit leaves old generation readable and can retry`() {
        val files = Files()
        val store = CollaborationStore(temp.root, files)
        val old = CollaborationState(agents = listOf(agent("a"), agent("b")))
        store.save(old)
        val next = old.copy(agents = old.agents.map { it.copy(status = CollaborationStatus.INTERRUPTED) })
        files.failManifest = true
        assertThrows(IllegalStateException::class.java) { store.save(next) }
        assertEquals(old, CollaborationStore(temp.root, files).load())
        files.failManifest = false
        store.save(next)
        assertEquals(next, CollaborationStore(temp.root, files).load())
    }

    @Test fun `legacy migration deletion and backup remain complete`() {
        val files = Files()
        val old = CollaborationState(agents = listOf(agent("a"), agent("b")))
        File(temp.root, CollaborationStore.LEGACY).writeText(Json.encodeToString(old))
        val store = CollaborationStore(temp.root, files)
        assertEquals(old, store.load())
        store.save(old)
        val backup = temp.newFolder("backup")
        store.copyForBackup(backup)
        store.save(CollaborationState())
        assertEquals(old, CollaborationStore(backup, files).load())
        assertTrue(CollaborationStore(temp.root, files).load().agents.isEmpty())
        assertFalse(File(temp.root, CollaborationStore.LEGACY).exists())
    }

    @Test fun `corrupt manifest cannot fall back to stale legacy`() {
        val files = Files()
        File(temp.root, CollaborationStore.LEGACY).writeText(Json.encodeToString(CollaborationState()))
        val dir = File(temp.root, CollaborationStore.DIRECTORY).apply { mkdirs() }
        File(dir, "manifest.json").writeText("""{"version":1,"trees":{"a":"../outside.json"}}""")
        assertThrows(IllegalArgumentException::class.java) { CollaborationStore(temp.root, files).load() }
    }

    @Test fun `archiving one agent at a time writes the past about log n times`() {
        val files = Files()
        val store = CollaborationStore(temp.root, files)
        val workers = (1..256).map { CollaborationAgent("a", "/root/w$it", "w$it") }
        var state = CollaborationState(agents = listOf(agent("a")) + workers)
        store.save(state)
        files.writes.clear()
        files.archivedEntriesWritten = 0
        workers.forEach { state = state.archive(setOf(it.chatId)); store.save(state) }
        // A full rewrite each time would write 256 * 257 / 2 = 32896 entries; segments keep it near n log n.
        val n = workers.size
        assertTrue("archived entries written: ${files.archivedEntriesWritten}", files.archivedEntriesWritten <= n * 10)
        val dir = File(temp.root, CollaborationStore.DIRECTORY)
        assertTrue(dir.listFiles()!!.size <= 12)
        assertEquals(state.agents.toSet(), CollaborationStore(temp.root, files).load().agents.toSet())
        val backup = temp.newFolder("segments-backup")
        store.copyForBackup(backup)
        assertEquals(state.agents.toSet(), CollaborationStore(backup, files).load().agents.toSet())
    }

    @Test fun `version 2 single archive file loads and moves to segments`() {
        val files = Files()
        val dir = File(temp.root, CollaborationStore.DIRECTORY).apply { mkdirs() }
        val live = agent("a")
        val old = CollaborationState(agents = listOf(live, CollaborationAgent("a", "/root/old", "old"))).archive(setOf("old"))
        File(dir, "11111111-1111-1111-1111-111111111111.json").writeText(Json.encodeToString(CollaborationState(agents = listOf(live))))
        File(dir, "22222222-2222-2222-2222-222222222222.json").writeText(Json.encodeToString(CollaborationState(agents = old.agents.filter { it.archived })))
        File(dir, "manifest.json").writeText(
            """{"version":2,"trees":{"a":"11111111-1111-1111-1111-111111111111.json"},"archives":{"a":"22222222-2222-2222-2222-222222222222.json"}}""",
        )
        val store = CollaborationStore(temp.root, files)
        assertEquals(old.agents.toSet(), store.load().agents.toSet())
        val next = CollaborationState(agents = old.agents + CollaborationAgent("a", "/root/new", "new")).archive(setOf("new"))
        store.save(next)
        assertTrue(File(dir, "manifest.json").readText().contains("\"version\":4"))
        assertEquals(next.agents.toSet(), CollaborationStore(temp.root, files).load().agents.toSet())
    }

    @Test fun `legacy restore replaces newer format instead of being shadowed`() {
        val files = Files()
        CollaborationStore(temp.root, files).save(CollaborationState(agents = listOf(agent("new"))))
        val backup = temp.newFolder("legacy-backup")
        val restored = CollaborationState(agents = listOf(agent("restored")))
        File(backup, CollaborationStore.LEGACY).writeText(Json.encodeToString(restored))
        CollaborationStore.prepareRestore(backup, temp.root)
        File(backup, CollaborationStore.LEGACY).copyTo(File(temp.root, CollaborationStore.LEGACY))
        assertEquals(restored, CollaborationStore(temp.root, files).load())
    }
}
