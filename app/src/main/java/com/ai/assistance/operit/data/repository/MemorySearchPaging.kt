package com.ai.assistance.operit.data.repository

import com.ai.assistance.operit.data.model.DimensionCount
import com.ai.assistance.operit.data.model.DocumentChunk
import com.ai.assistance.operit.data.model.EmbeddingDimensionUsage
import com.ai.assistance.operit.data.model.Memory
import com.ai.assistance.operit.data.model.Memory_
import io.objectbox.Box
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
import java.util.Date
import java.util.PriorityQueue

internal const val MEMORY_PAGE_SIZE = 128
internal const val FOLDER_PLACEHOLDER = ".folder_placeholder"

internal fun matchesSearchFolder(rawPath: String?, folder: String?, uncategorized: Boolean): Boolean {
    if (!uncategorized && folder == null) return true
    val path = MemoryRepository.normalizeFolderPath(rawPath)
    return if (uncategorized) path == null else path == folder || path?.startsWith("$folder/") == true
}

/** List queries only need IDs. Resolve legacy padded titles and unnormalized folder strings as properties. */
internal fun Box<Memory>.findListedMemoryIds(
    folder: String?, uncategorized: Boolean, placeholderTitle: String, startMs: Long?, endMs: Long?
): List<Long> = store.callInReadTx {
    val folderCondition = if (folder != null || uncategorized) {
        val rawFolders = query().build().use { all ->
            all.property(Memory_.folderPath).distinct(CASE_SENSITIVE).findStrings()
                .filter { matchesSearchFolder(it, folder, uncategorized) }.toTypedArray()
        }
        when {
            rawFolders.isEmpty() && !uncategorized -> return@callInReadTx emptyList()
            rawFolders.isEmpty() -> Memory_.folderPath.isNull()
            uncategorized -> Memory_.folderPath.isNull().or(Memory_.folderPath.oneOf(rawFolders, CASE_SENSITIVE))
            else -> Memory_.folderPath.oneOf(rawFolders, CASE_SENSITIVE)
        }
    } else null
    val possiblePlaceholder = Memory_.title.contains(FOLDER_PLACEHOLDER, CASE_SENSITIVE)
        .or(Memory_.title.contains(placeholderTitle, CASE_SENSITIVE))
    val placeholders = query(possiblePlaceholder).build().use { possible ->
        possible.property(Memory_.title).distinct(CASE_SENSITIVE).findStrings()
            .filter { it.trim() == FOLDER_PLACEHOLDER || it.trim() == placeholderTitle }
    }
    val builder = query()
    if (folderCondition != null) builder.apply(folderCondition)
    if (startMs != null) builder.greaterOrEqual(Memory_.createdAt, Date(startMs))
    if (endMs != null) builder.lessOrEqual(Memory_.createdAt, Date(endMs))
    for (title in placeholders) builder.notEqual(Memory_.title, title, CASE_SENSITIVE)
    // A folder index can supply IDs in a different order from Box.all's original ID scan.
    builder.build().use { it.findIds().apply { sort() }.asList() }
}

// Snapshot ObjectBox's ID order once. Only the current page decodes its embeddings.
internal fun <T> Box<T>.forEachMemoryPageItem(visit: (T) -> Unit) = store.runInReadTx {
    val ids = query().build().use { it.findIds() }
    for (start in ids.indices step MEMORY_PAGE_SIZE) {
        get(ids.copyOfRange(start, minOf(start + MEMORY_PAGE_SIZE, ids.size))).forEach(visit)
    }
}

/** Equal scores keep the order in which their IDs first scored, including at the cutoff. */
internal fun rankedMemoryIds(scores: Map<Long, Double>, limit: Int? = null, threshold: Double? = null): List<Long> {
    val eligible = scores.entries.asSequence().filter { threshold == null || it.value >= threshold }
    if (limit == null || limit >= scores.size) {
        return eligible.sortedByDescending { it.value }.map { it.key }.toList()
    }
    if (limit <= 0) return emptyList()
    data class RankedId(val id: Long, val score: Double, val order: Int)
    val bestFirst = compareByDescending<RankedId> { it.score }.thenBy { it.order }
    val best = PriorityQueue(bestFirst.reversed())
    eligible.forEachIndexed { index, (id, score) ->
        if (best.size < limit) {
            best.add(RankedId(id, score, index))
        } else if (score.compareTo(best.peek().score) > 0) {
            best.poll()
            best.add(RankedId(id, score, index))
        }
    }
    return best.sortedWith(bestFirst).map { it.id }
}

internal fun countEmbeddingDimensions(memoryBox: Box<Memory>, chunkBox: Box<DocumentChunk>): EmbeddingDimensionUsage {
    val memories = DimensionUsageCounts()
    memoryBox.forEachMemoryPageItem { memories.add(it.embedding?.vector?.size ?: 0) }
    val chunks = DimensionUsageCounts()
    chunkBox.forEachMemoryPageItem { chunks.add(it.embedding?.vector?.size ?: 0) }
    return EmbeddingDimensionUsage(
        memoryTotal = memories.total,
        memoryMissing = memories.missing,
        memoryDimensions = memories.dimensions(),
        chunkTotal = chunks.total,
        chunkMissing = chunks.missing,
        chunkDimensions = chunks.dimensions()
    )
}

private class DimensionUsageCounts {
    var total = 0
    var missing = 0
    private val counts = mutableMapOf<Int, Int>()

    fun add(dimension: Int) {
        total++
        if (dimension == 0) missing++ else counts[dimension] = (counts[dimension] ?: 0) + 1
    }

    fun dimensions() = counts.entries.sortedByDescending { it.value }
        .map { DimensionCount(dimension = it.key, count = it.value) }
}
