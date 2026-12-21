package com.ai.assistance.operit.core.tools.phone

/**
 * Which app is on which display, from `dumpsys activity activities` filtered to its display
 * sections: the top activity of each display, the displays holding a floating (small window) task,
 * and the displays with an activity line that could not be read.
 */
internal class PhoneWindows(
    val top: Map<Int, Pair<String, String>>,
    val floating: Set<Int>,
    val unread: Set<Int> = emptySet(),
    /** The displays the dump has a section for. */
    val seen: Set<Int> = top.keys + floating + unread,
) {
    /**
     * Surely no app on [display]: the list was read (other screens' apps were recognized), it has a
     * section for this display, and no app there.
     */
    fun empty(display: Int) = display in seen && display !in top && display !in unread && top.isNotEmpty()

    companion object {
        /** The lines [parse] needs, for `grep -E`. */
        const val GREP = "Display #|ResumedActivity|Hist | mode=|Supervisor state"

        private val displayLine = Regex("""Display #(\d+)""")
        private val record = Regex("""ActivityRecord\{\S+ u\d+ ([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)""")
        private val resumedLine = Regex("""^\s*(top|m)?ResumedActivity\s*[:=]""")
        /**
         * The phone's single resumed activity, printed after all displays (two spaces in): it belongs
         * to none of them. Older Android versions print a display's own one further in, inside its section.
         */
        private val globalResumedLine = Regex("""^  ResumedActivity\s*:""")
        /** The next section of the dump; nothing after it is about a display's activities. */
        private val supervisorLine = Regex("""^Activity(Task|Stack)Supervisor state""")
        private val floatingTask = Regex("""\smode=(freeform|pinned)\b""")

        fun parse(dump: String): PhoneWindows {
            val resumed = mutableMapOf<Int, Pair<String, String>>()
            val first = mutableMapOf<Int, Pair<String, String>>()
            val floating = mutableSetOf<Int>()
            val unread = mutableSetOf<Int>()
            val seen = mutableSetOf<Int>()
            var display: Int? = null
            for (line in dump.lineSequence()) {
                if (supervisorLine.containsMatchIn(line)) break
                val header = displayLine.find(line)
                if (header != null) {
                    display = header.groupValues[1].toInt()
                    seen += display
                    continue
                }
                // The display sections are over: later lines (the global resumed activity, tasks listed
                // again elsewhere) would otherwise count for the last display, an empty one included.
                if (globalResumedLine.containsMatchIn(line)) {
                    display = null
                    continue
                }
                val current = display ?: continue
                if (floatingTask.containsMatchIn(line)) {
                    floating += current
                    continue
                }
                val match = record.find(line)
                if (match == null) {
                    if ("ActivityRecord{" in line) unread += current
                    continue
                }
                val activity = match.groupValues[1] to match.groupValues[2]
                if (resumedLine.containsMatchIn(line)) resumed.putIfAbsent(current, activity)
                else if ("Hist" in line) first.putIfAbsent(current, activity)
            }
            return PhoneWindows(first + resumed, floating, unread, seen)
        }
    }
}
