package com.ai.assistance.operit.ui.features.chat.components

/**
 * A stored summary by its parts: the [sections] that say what the chat was about, and what the app
 * [attached] after them for the model alone. Whatever fits no known shape stays in the sections as
 * plain text, so nothing of the summary is lost.
 */
internal class SummaryDetails(
    val sections: List<SummarySection>,
    val attached: List<SummaryAttachment>,
    /** The summary as it was written, without what was attached. */
    val text: String,
)

/** [title] is empty for text before the first title. */
internal class SummarySection(val title: String, val blocks: List<SummaryBlock>)

internal sealed interface SummaryBlock

/** One matter of an Orbit summary: where it stands (the first field), then its labelled lines. */
internal class SummaryMatter(val title: String, val fields: List<SummaryField>) : SummaryBlock {
    /** What the matter still waits for, or null when nothing is open. */
    val waiting: SummaryField? = fields.firstOrNull { it.label.lowercase() in WAITING && it.text.trim(' ', '。', '.', '*').lowercase() !in NOTHING }

    private companion object {
        val WAITING = setOf("未决", "open")
        val NOTHING = setOf("", "无", "没有", "暂无", "none", "nothing", "n/a", "-", "—")
    }
}

/** [label] is empty for a line that has none. */
internal class SummaryField(val label: String, val text: String)

/** A list item, its [marker] a dot or its number, or a paragraph when [marker] is empty. */
internal class SummaryText(val marker: String, val indent: Int, val text: String) : SummaryBlock

internal class SummaryAttachment(val kind: Kind, val text: String) {
    /** In the order they are attached. */
    enum class Kind { REVIEW, PACKAGES, NOTES }
}

/** How the attached parts begin (the [notes] by their first sentence); [goOn] is the last line of a summary written in the middle of a task. */
internal class SummaryMarkers(
    val review: Set<String>,
    val packages: Set<String>,
    /** The line under the packages' title. */
    val packagesIntro: Set<String>,
    val notes: Set<String>,
    val goOn: Set<String>,
)

internal fun summaryDetails(content: String, markers: SummaryMarkers): SummaryDetails {
    val whole = content.trim()
    val goOn = markers.goOn.firstOrNull { it.isNotEmpty() && whole.endsWith(it) }.orEmpty()
    val lines = whole.removeSuffix(goOn).trimEnd().lines()
    val body = ArrayList<String>()
    val attached = SummaryAttachment.Kind.entries.associateWith { ArrayList<String>() }
    // Until these lines the text is the summary's own, however much it looks like the review.
    val attachedFrom = lines.indices.firstOrNull { isAttachedLine(lines, it, markers) } ?: lines.size
    val lastBar = (0 until attachedFrom).lastOrNull { isBar(lines[it].trimEnd()) } ?: -1
    val lastTitle = (0 until attachedFrom).lastOrNull { sectionTitle(lines[it].trim()) != null } ?: -1
    var into: SummaryAttachment.Kind? = null
    var ended = false // past the line of "=" that closes the summary
    var fenced = false
    var hasText = false
    lines.forEachIndexed { index, raw ->
        val line = raw.trimEnd()
        val now = into
        if (now == null && line.trimStart().startsWith("```")) fenced = !fenced
        val begins = when {
            markers.notes.any(line::startsWith) -> SummaryAttachment.Kind.NOTES
            line in markers.packages && (ended || isAttachedLine(lines, index, markers)) -> SummaryAttachment.Kind.PACKAGES
            now != null || fenced || !ended && index < lastBar || !(line.endsWith('：') || line.endsWith(':')) -> null
            else -> {
                // The review can carry a title of the user's own; its lines say who spoke.
                val next = lines.getOrNull(index + 1).orEmpty()
                val review = line in markers.review && next.startsWith("- ") ||
                    (if (ended) spoken.containsMatchIn(next) else index > lastTitle && spokenForSure.containsMatchIn(next))
                SummaryAttachment.Kind.REVIEW.takeIf { review }
            }
        }
        if (begins != null && (now == null || begins > now)) {
            into = begins
            // The notes begin with words of their own, the others with a title.
            if (begins == SummaryAttachment.Kind.NOTES) attached.getValue(begins) += line
        } else if (now != null) {
            attached.getValue(now) += line
        } else if (!fenced && isBar(line)) {
            if (hasText && line.all { it == '=' }) ended = true
            body += ""
        } else {
            body += line
            if (line.isNotEmpty()) hasText = true
        }
    }
    if (goOn.isNotEmpty()) attached.getValue(SummaryAttachment.Kind.NOTES).run {
        if (isNotEmpty()) add("")
        add(goOn)
    }
    return SummaryDetails(
        sections = SummaryReader().read(body),
        attached = attached.map { (kind, text) -> SummaryAttachment(kind, text.joinToString("\n").trim()) }.filter { it.text.isNotEmpty() },
        text = body.joinToString("\n").trim(),
    )
}

/** Whether the packages or the notes begin at line [index], in the app's own words: a section may have the same title. */
private fun isAttachedLine(lines: List<String>, index: Int, markers: SummaryMarkers): Boolean {
    val line = lines[index].trimEnd()
    return line in markers.packages && lines.getOrNull(index + 1)?.trimEnd() in markers.packagesIntro || markers.notes.any(line::startsWith)
}

private fun isBar(line: String) = line.startsWith(BAR) && line.endsWith(BAR)

/** Where a line's closing "(#12 12-19, #15 12-19)" begins: it points back into the chat. The text's end without one. */
internal fun summarySourceStart(text: String): Int {
    val source = sourceAtEnd.find(text) ?: return text.length
    return text.substring(0, source.range.first).trimEnd().length
}

private const val BAR = "====="
private val sourceAtEnd = Regex("""[（(]#\d[^（）()]*[）)][。.]?\s*$""")
private val spoken = Regex("""^- [^:：]{1,60}: """)
// How AIMessageManager names the user, and an AI without a name of its own.
private val spokenForSure = Regex("""^- (user|AI): """)
private val listLine = Regex("""^\s*+(?:[-*+•]|(\d{1,3}[.)]))\s++(.+)$""")
private const val LEAD = "结论|Conclusion"
// The labels OrbitSummary asks for, which a model may set in bold.
private val labelled = Regex(
    """^(\*\*)?($LEAD|关键标识|决定|未决|约束|Identifiers?|Decisions?|Open|Constraints?)(\*\*)?\s*[:：](.*)$""", RegexOption.IGNORE_CASE,
)
private val lead = Regex(LEAD, RegexOption.IGNORE_CASE)

/** A labelled line's label and what it says, or null. The bold may end before the colon, after it or later on. */
private fun labelOf(line: String): Pair<String, StringBuilder>? {
    val (bold, label, closed, said) = labelled.matchEntire(line)?.destructured ?: return null
    val text = said.trim()
    return label to StringBuilder(when {
        bold.isEmpty() || closed.isNotEmpty() -> text
        text.startsWith("**") -> text.removePrefix("**").trimStart()
        else -> "**$text"
    })
}

/** The title in a line of its own like "【事项】" or "[Matters]", or null. */
private fun sectionTitle(line: String): String? {
    val bare = line.trimStart('#', ' ').trim('*', ' ', ':', '：')
    val chinese = bare.startsWith('【') && bare.endsWith('】')
    if (!chinese && !(bare.startsWith('[') && bare.endsWith(']'))) return null
    val title = bare.substring(1, bare.length - 1).trim()
    return title.takeIf { it.length in 2..60 && it.none { c -> c in "【】[]" } && (chinese || ':' !in it) }
}

/** A heading, or a line all in bold. */
private fun isHeading(line: String) = line.startsWith('#') && line.trimStart('#').startsWith(' ') ||
    line.length > 4 && line.startsWith("**") && line.indexOf("**", 2) == line.length - 2

/** How deep a list item lies, two spaces a level. */
private fun indentOf(raw: String) = ((raw.length - raw.trimStart().length) / 2).coerceAtMost(3)

private fun isRule(line: String) = line.length >= 3 && line[0] in "-*_" && line.all { it == line[0] }

/** Reads the summary's own lines into sections; one use each. */
private class SummaryReader {
    private val sections = ArrayList<SummarySection>()
    private var title = ""
    private var blocks = ArrayList<SummaryBlock>()

    private var matterTitle = ""
    private var matterIndent = 0
    private val fields = ArrayList<Pair<String, StringBuilder>>()
    private var marker = ""
    private var indent = 0
    private var text: StringBuilder? = null

    fun read(lines: List<String>): List<SummarySection> {
        var fenced = false
        var gap = true // a blank line came before
        for (raw in lines) {
            val line = raw.trim()
            val fence = line.startsWith("```")
            if (fence || fenced) {
                if (fence) fenced = !fenced
                // Code belongs to what it stands under.
                val open = text ?: fields.lastOrNull()?.second
                if (open != null) open.append('\n').append(raw) else begin("", 0, raw)
                gap = false
                continue
            }
            if (line.isEmpty()) { endText(); gap = true; continue }
            val section = sectionTitle(line)
            if (section != null) { endSection(); title = section; gap = true; continue }
            if (isRule(line)) { endText(); endMatter(); gap = true; continue }
            val item = listLine.matchEntire(raw)
            val said = item?.groupValues?.get(2)?.trim() ?: line
            val label = labelOf(said)
            val heading = isHeading(said)
            when {
                label != null && lead.matches(label.first) -> {
                    endText()
                    endMatter()
                    matterIndent = indentOf(raw)
                    matterTitle = takeTitle(gap, matterIndent)
                    fields += label
                }
                label != null && fields.isNotEmpty() -> fields += label
                // An item further out is the next matter's name, or something else.
                fields.isNotEmpty() && !gap && !heading && (item == null || indentOf(raw) >= matterIndent) ->
                    if (item != null) fields += "" to StringBuilder(said) else fields.last().second.append('\n').append(line)
                item != null || heading || text == null -> {
                    endMatter()
                    begin(
                        marker = if (item == null) "" else item.groupValues[1].ifEmpty { "•" },
                        indent = if (item == null) 0 else indentOf(raw),
                        first = said,
                    )
                    if (heading) endText()
                }
                else -> text?.append('\n')?.append(line)
            }
            gap = false
        }
        endSection()
        return sections
    }

    private fun begin(marker: String, indent: Int, first: String) {
        endText()
        this.marker = marker
        this.indent = indent
        text = StringBuilder(first)
    }

    private fun endText() {
        val all = text?.toString() ?: return
        text = null
        put(marker, indent, all)
    }

    /** A very long text is drawn in pieces, so the list stays smooth. */
    private fun put(marker: String, indent: Int, text: String) {
        val parts = if (text.length > LONG) rawChunks(text) else listOf(text)
        parts.forEachIndexed { index, part -> blocks += SummaryText(if (index == 0) marker else "", indent, part) }
    }

    /** The line right above a matter is its name, unless it is a sentence or an item beside it. */
    private fun takeTitle(gap: Boolean, indent: Int): String {
        val block = blocks.lastOrNull() as? SummaryText ?: return ""
        val above = block.text
        if (block.marker.isNotEmpty() && block.indent >= indent && !isHeading(above)) return ""
        val names = above.length <= 80 && '\n' !in above && above.isNotEmpty() && above.last() !in "。.！!？?；;" && (!gap || isHeading(above))
        if (!names) return ""
        blocks.removeAt(blocks.lastIndex)
        return above.trimStart('#', ' ').trim('*', ' ', ':', '：')
    }

    private fun endMatter() {
        if (fields.isEmpty()) return
        // A line on its own, or more than one card can hold, reads as a list.
        if (fields.size == 1 && matterTitle.isEmpty() || fields.size > MANY || fields.sumOf { it.second.length } > LONG) {
            if (matterTitle.isNotEmpty()) put("", 0, matterTitle)
            fields.forEach { (label, text) ->
                put("•", 0, if (label.isEmpty()) text.toString() else label + (if (label[0].code < 128) ": " else "：") + text)
            }
        } else blocks += SummaryMatter(matterTitle, fields.map { (label, text) -> SummaryField(label, text.toString().trim()) })
        fields.clear()
        matterTitle = ""
    }

    private fun endSection() {
        endText()
        endMatter()
        if (title.isNotEmpty() || blocks.isNotEmpty()) sections += SummarySection(title, blocks)
        blocks = ArrayList()
    }

    private companion object {
        const val LONG = 4000
        const val MANY = 20
    }
}
