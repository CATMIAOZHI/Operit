package com.ai.assistance.operit.ui.features.orbit

import com.ai.assistance.operit.api.chat.protocol.ExecutableToolProtocolParser
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.ui.features.chat.components.part.PersistedToolExecution
import com.ai.assistance.operit.ui.features.chat.components.part.parsePersistedToolExecutions
import com.ai.assistance.operit.util.ChatMarkupRegex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** One tool a piece of work called, as a line of its record. */
internal data class OrbitSubagentStep(
    val tool: String,
    val ok: Boolean,
    /** The first line of what came back; empty when it has no plain words. */
    val line: String,
    /** What tells this call from the next one of the same tool: its command, address, path or words. */
    val ask: String = "",
    /** How a command ended, when it said so and it was not 0. */
    val exitCode: Int? = null,
    val durationMs: Long? = null,
    /** The whole call and what came back, kept only where a step can be opened. */
    val input: String = "",
    val output: String = "",
    /** Whether [input] or [output] was long and lost its middle. */
    val cut: Boolean = false,
)

/** Reads the tool calls out of a stored reply, each with the arguments it was made with. */
internal object OrbitSteps {
    /** A reply's last [count] steps, oldest first, and how many it took in all. */
    class Read(val total: Int, val steps: List<OrbitSubagentStep>)

    /** The steps of the reply [content]. [whole] also keeps what an opened step shows. */
    fun of(content: String, whole: Boolean, count: Int = Int.MAX_VALUE): Read {
        val executions = parsePersistedToolExecutions(content).toSortedMap().values.toList()
        if (executions.isEmpty()) return Read(0, emptyList())
        val calls = callsOf(content, executions.size)
        val from = (executions.size - count).coerceAtLeast(0)
        return Read(executions.size, (from until executions.size).map { step(executions[it], calls[it], whole) })
    }

    private class Call(val tool: String, val params: List<Pair<String, String>>)

    private val resultStart = Regex("<(${ChatMarkupRegex.TOOL_RESULT_TAG_NAME_REGEX_SOURCE})\\b([^<>]*)>", RegexOption.IGNORE_CASE)
    private val finalMark = Regex("""\bfinal="true"""", RegexOption.IGNORE_CASE)
    private val indexMark = Regex("""\binvocation_index="(\d+)"""", RegexOption.IGNORE_CASE)

    /**
     * The call behind each result, by the result's place among all results. The results of a round of
     * calls are saved right after what the model wrote in that round, so the text between results is
     * read just as it was when the calls ran, and calls and results are matched round by round. A call
     * that never ran can only leave its own round without arguments, and a whole result the model
     * quotes leaves the reply without any: none are better than another's.
     */
    private fun callsOf(content: String, results: Int): Map<Int, Call> {
        // Each round's calls with the (invocation index, tool name) of the results after them.
        val rounds = mutableListOf<Pair<List<AITool>, List<Pair<Int, String>>>>()
        var calls = emptyList<AITool>()
        var answers = mutableListOf<Pair<Int, String>>()
        /** Takes in what stands before a result; false when a call could not run there, as in an open code block. */
        fun wrote(text: String): Boolean {
            if (text.isBlank()) return true
            val read = ExecutableToolProtocolParser.parse(text + PROBE).map { it.tool }
            if (read.lastOrNull()?.name != PROBE_NAME) return false
            val made = read.dropLast(1)
            if (made.isEmpty()) return true
            if (answers.isNotEmpty()) {
                rounds.add(calls to answers)
                answers = mutableListOf()
                calls = made
            } else calls = calls + made
            return true
        }
        var at = 0
        // A tag that is not closed from here on is not closed further on either, so it is looked for once.
        val unclosed = HashSet<String>()
        var start = resultStart.find(content)
        while (start != null) {
            val (tag, attributes) = start.destructured
            // Only what the app itself saves carries both marks; a result the model quotes is its own text.
            val index = indexMark.find(attributes)?.groupValues?.get(1)?.toIntOrNull()
                ?.takeIf { finalMark.containsMatchIn(attributes) }
            val closing = "</$tag>"
            val end = if (index == null || tag in unclosed) -1 else content.indexOf(closing, start.range.last + 1)
            if (index == null || end < 0) {
                // Text full of broken results is not worth a search to its end for each of them.
                if (index != null && unclosed.add(tag) && unclosed.size > MAX_UNCLOSED) return emptyMap()
                start = resultStart.find(content, start.range.last + 1)
                continue
            }
            // The app saves results only after calls it could run, so this one is quoted.
            if (!wrote(content.substring(at, start.range.first))) return emptyMap()
            at = end + closing.length
            answers.add(index to ChatMarkupRegex.nameAttr.find(attributes)?.groupValues?.get(1).orEmpty())
            start = resultStart.find(content, at)
        }
        if (answers.isNotEmpty()) rounds.add(calls to answers)
        val places = rounds.flatMap { it.second }.map { it.first }.sorted()
        // Some result is not where this expects it, or two claim one place.
        if (places.size != results) return emptyMap()
        val found = HashMap<Int, Call>()
        for ((asked, answered) in rounds) {
            val read = asked.map(::call)
            val sorted = answered.sortedBy { it.first }
            if (read.size == sorted.size) {
                sorted.forEachIndexed { i, (index, _) -> found[places.binarySearch(index)] = read[i] }
            } else for ((index, name) in sorted) {
                if (sorted.count { it.second == name } != 1) continue
                read.singleOrNull { it.tool == name }?.let { found[places.binarySearch(index)] = it }
            }
        }
        return found
    }

    /** A call with its arguments; one made through the package proxy reads as the tool it reached. */
    private fun call(tool: AITool): Call {
        val params = tool.parameters.map { it.name to it.value }
        if (tool.name != "package_proxy" && tool.name != "proxy") return Call(tool.name, params)
        val target = params.firstOrNull { it.first == "tool_name" }?.second?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Call(tool.name, params)
        val inner = json(params.firstOrNull { it.first == "params" }?.second.orEmpty())
            ?.map { (key, value) -> key to value.words() }
        return Call(target, inner ?: params.filter { it.first != "tool_name" })
    }

    private fun step(execution: PersistedToolExecution, call: Call?, whole: Boolean): OrbitSubagentStep {
        // A failure is saved inside one error tag; the same tag in a command's log is part of the log.
        val said = if (execution.success) execution.resultText
            else execution.resultText.removePrefix("<error>").removeSuffix("</error>").trim()
        val data = json(said)
        // A command's own log; the terminal's screen stands in while the log is empty.
        val log = data?.let { fields ->
            listOf("output", "screen").firstNotNullOfOrNull { key -> fields[key]?.words()?.takeIf { it.isNotBlank() } }
        }
        val isData = said.trimStart().take(1).let { it == "{" || it == "[" }
        val input = if (whole) call?.let(::written).orEmpty() else ""
        val output = if (whole) (log ?: said).trim() else ""
        return OrbitSubagentStep(
            tool = execution.toolName.ifBlank { call?.tool.orEmpty() }.ifBlank { "tool" },
            ok = execution.success,
            // Other data is left to the opened step, where it can be read whole.
            line = OrbitSubagents.line(log ?: if (isData) "" else said),
            ask = call?.let(::askOf).orEmpty(),
            exitCode = (data?.get("exitCode") as? JsonPrimitive)?.intOrNull?.takeIf { it != 0 },
            durationMs = execution.durationMs,
            input = ends(input),
            output = ends(output),
            cut = input.length > WHOLE_LENGTH || output.length > WHOLE_LENGTH,
        )
    }

    /** The arguments that say what a call was for, the most telling first. */
    private val telling = listOf("command", "code", "url", "query", "keyword", "keywords", "pattern", "path", "file_path",
        "input", "text", "message", "title", "name", "goal", "package_name")
    /** Arguments that say what kind of call it was, shown before the one it was for. */
    private val kinds = listOf("action", "control")
    /** Arguments that only say how a call runs or which one it follows. */
    private val quiet = setOf("sessionid", "session_id", "runid", "run_id", "timeoutms", "timeout_ms", "yieldms", "yield_ms",
        "background", "environment")

    private fun askOf(call: Call): String {
        return askOf(call.params)
    }

    /** In a few words, what a call made with [params] was for. */
    fun askOf(params: List<Pair<String, String>>): String {
        val given = params.filter { it.second.isNotEmpty() }
        val kind = kinds.firstNotNullOfOrNull { key -> given.firstOrNull { it.first == key }?.second }
        val main = telling.firstNotNullOfOrNull { key -> given.firstOrNull { it.first == key }?.second }
            ?: given.firstOrNull { it.first !in kinds && it.first.lowercase() !in quiet }?.second
        val text = listOfNotNull(kind, main).joinToString(" · ") { visible(it.take(ASK_LENGTH * 2)).trim() }.replace(spaces, " ")
        return if (text.length > ASK_LENGTH) text.take(ASK_LENGTH).trimEnd() + "…" else text
    }

    /** [params] with the ones that say what the call was for first, and those that only say how it runs last. */
    fun byWeight(params: List<Pair<String, String>>): List<Pair<String, String>> = params.sortedBy { (name, _) ->
        val key = name.lowercase()
        when {
            key in kinds -> 0
            key in telling -> 1 + telling.indexOf(key)
            key in quiet -> telling.size + 2
            else -> telling.size + 1
        }
    }

    /** How a command ended, when its result says so and it was not 0. */
    fun exitCodeOf(result: String): Int? =
        // Read without parsing a long log; inside the log itself the quotes are escaped.
        if (!result.trimStart().startsWith("{")) null
        else exitCode.find(result)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it != 0 }

    private val exitCode = Regex(""""exitCode"\s*:\s*(-?\d+)""")

    /** The whole call: a lone argument as it is, several each after its name. */
    private fun written(call: Call): String {
        val given = call.params.filter { it.second.isNotEmpty() }
        return given.singleOrNull()?.let { visible(it.second) }
            ?: given.joinToString("\n") { (name, value) -> "$name: ${visible(value)}" }
    }

    /** Text of only spaces and line ends (Enter typed in a terminal) written so it can be seen. */
    private fun visible(text: String): String =
        if (text.isNotBlank()) text else "\"" + text.replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t") + "\""

    /** A long text by its start and its end, where a log tells how it went. */
    private fun ends(text: String): String =
        if (text.length <= WHOLE_LENGTH) text
        else text.take(HEAD_LENGTH).trimEnd() + "\n…\n" + text.takeLast(WHOLE_LENGTH - HEAD_LENGTH).trimStart()

    private fun json(text: String): JsonObject? =
        if (!text.trimStart().startsWith("{")) null
        else runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun JsonElement.words(): String = if (this is JsonPrimitive) contentOrNull.orEmpty() else toString()

    private val spaces = Regex("\\s+")
    private const val ASK_LENGTH = 200
    /** Keeps a record of hundreds of steps small; the full record below them has every word. */
    private const val WHOLE_LENGTH = 3_000
    private const val HEAD_LENGTH = 1_500
    private const val MAX_UNCLOSED = 8
    /** A call put after a text to see whether calls run there; the dot lets it start in the middle of a line. */
    private const val PROBE_NAME = "orbit_probe"
    private const val PROBE = ".<tool name=\"$PROBE_NAME\"></tool>"
}
