package com.ai.assistance.operit.data.repository

import com.ai.assistance.operit.core.tools.defaultTool.standard.MemoryQueryToolExecutor.Companion.QuerySnapshotState
import com.ai.assistance.operit.data.model.DimensionCount
import com.ai.assistance.operit.data.model.DocumentChunk
import com.ai.assistance.operit.data.model.Embedding
import com.ai.assistance.operit.data.model.EmbeddingDimensionUsage
import com.ai.assistance.operit.data.model.Memory
import com.ai.assistance.operit.data.model.MyObjectBox
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MemorySearchPagingTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `wildcard ID projection keeps stored order and legacy title folder and time rules`() {
        MyObjectBox.builder().directory(temporaryFolder.newFolder()).build().use { store ->
            val box = store.boxFor(Memory::class.java)
            fun add(title: String, folder: String?, time: Long) =
                box.put(Memory(title = title, folderPath = folder, createdAt = Date(time), embedding = Embedding(FloatArray(1536))))
            val root = add("root", null, 10)
            val nested = add("keep .folder_placeholder suffix", " Work \\ Team ", 20)
            add("  .folder_placeholder\t", "Work", 20)
            val blank = add("empty", " // ", 30)
            val exact = add("exact", "Work", 20)
            add("\t文件夹说明 ", null, 20)
            val lower = add(".FOLDER_PLACEHOLDER", "work", 20)
            val after = add("later", "Work", 21)
            assertEquals(listOf(root, nested, blank, exact, lower, after), box.findListedMemoryIds(null, false, "文件夹说明", null, null))
            assertEquals(listOf(nested, exact), box.findListedMemoryIds("Work", false, "文件夹说明", 20, 20))
            assertEquals(listOf(root, blank), box.findListedMemoryIds("未分类", true, "文件夹说明", null, null))
            assertEquals(emptyList<Long>(), box.findListedMemoryIds("missing", false, "文件夹说明", null, null))
        }
    }

    @Test
    fun `parallel snapshot loads reserve disjoint IDs and release failed or missing rows`() = runBlocking {
        val snapshot = QuerySnapshotState("test")
        val ids = listOf(1L, 2L, 3L)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val first = async(Dispatchers.IO) {
            runCatching {
                snapshot.readUnseen(ids, 1, { reserved ->
                    started.complete(Unit)
                    assertFalse(Thread.holdsLock(snapshot))
                    assertEquals(listOf(1L), reserved)
                    check(release.await(10, TimeUnit.SECONDS))
                    throw IllegalStateException("read failed")
                }) { _, _ -> Unit }
            }.exceptionOrNull()
        }
        try {
            withTimeout(5_000) {
                started.await()
                val second = async(Dispatchers.IO) {
                    snapshot.readUnseen(ids, 2, { reserved ->
                        assertEquals(listOf(2L, 3L), reserved)
                        listOf(Memory(id = 2))
                    }) { excluded, _ -> excluded }
                }
                assertEquals(1, second.await())
            }
        } finally {
            release.countDown()
        }
        assertTrue(first.await() is IllegalStateException)
        val retry = snapshot.readUnseen(ids, 3, { reserved -> reserved.map { Memory(id = it) } }) { excluded, loaded ->
            excluded to loaded.map { it.id }
        }
        assertEquals(1 to listOf(1L, 3L), retry)
    }

    @Test
    fun `bounded ranking matches stable global sort across page boundaries and threshold ties`() {
        val scores = linkedMapOf<Long, Double>()
        val values = listOf(0.0, -0.0, 1.0, 2.0, Double.POSITIVE_INFINITY, Double.NaN)
        (0 until MEMORY_PAGE_SIZE * 3).shuffled(Random(21)).forEach { scores[it.toLong()] = values[it % values.size] }
        for (threshold in listOf(null, 0.0, 1.0, Double.NaN)) {
            val expected = scores.entries.filter { threshold == null || it.value >= threshold }
                .sortedByDescending { it.value }.map { it.key }
            for (limit in listOf(0, 1, 10, 15, MEMORY_PAGE_SIZE, scores.size, Int.MAX_VALUE)) {
                assertEquals(expected.take(limit), rankedMemoryIds(scores, limit, threshold))
            }
            assertEquals(expected, rankedMemoryIds(scores, threshold = threshold))
        }
    }

    @Test
    fun `paged scan preserves ObjectBox order and dimension frequencies including missing vectors`() {
        MyObjectBox.builder().directory(temporaryFolder.newFolder()).build().use { store ->
            val memories = store.boxFor(Memory::class.java)
            val chunks = store.boxFor(DocumentChunk::class.java)
            repeat(MEMORY_PAGE_SIZE + 1) {
                memories.put(Memory(embedding = Embedding(FloatArray(3))))
                memories.put(Memory(embedding = Embedding(FloatArray(2))))
            }
            memories.remove(memories.put(Memory(embedding = Embedding(FloatArray(8)))))
            memories.put(Memory())
            memories.put(Memory(embedding = Embedding(floatArrayOf())))
            chunks.put(DocumentChunk(embedding = Embedding(FloatArray(2))))
            chunks.put(DocumentChunk())
            val ids = mutableListOf<Long>()
            memories.forEachMemoryPageItem { ids.add(it.id) }
            assertEquals(memories.all.map { it.id }, ids)
            val count = MEMORY_PAGE_SIZE + 1
            assertEquals(
                EmbeddingDimensionUsage(count * 2 + 2, 2, listOf(DimensionCount(3, count), DimensionCount(2, count)),
                    2, 1, listOf(DimensionCount(2, 1))),
                countEmbeddingDimensions(memories, chunks)
            )
        }
    }
}
