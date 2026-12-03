package com.ai.assistance.operit.features.orbit

import org.json.JSONObject

/**
 * Compiled multi-pattern redactor for [OrbitVault.redact].
 *
 * Scans an input once with an Aho-Corasick automaton (char or UTF-8 byte) to discover which
 * secret variants actually appear. When nothing matches—the common case for tool output and
 * HTTP responses—it returns the untouched input in O(N) with zero heap allocations inside the
 * scan loop. When any variant matches, it applies replacements only for the matched variants
 * (plus any variant containing a mask character/UTF-8 sequence, so chained matches across
 * inserted masks stay bit-for-bit identical to folding over all variants in descending length
 * order).
 *
 * Instances carry no global static cache: long-lived reuse lives strictly inside
 * [OrbitVault.envCache] under the Orbit vault lock, while one-off callers keep a request-scoped
 * instance that becomes eligible for GC as soon as the request completes.
 */
internal class OrbitVaultRedactor private constructor(
    private val forms: Array<String>,
) {
    val isEmpty: Boolean get() = forms.isEmpty()
    private val maxFormLength: Int = forms.firstOrNull()?.length ?: 0
    private val totalFormChars: Long = forms.sumOf { it.length.toLong() }
    private val useCharAutomaton: Boolean =
        forms.size > DIRECT_SCAN_THRESHOLD && totalFormChars <= MAX_AUTOMATON_CHARS
    private val hasMaskChar: Boolean = forms.any { it.indexOf(MASK_CHAR) >= 0 }
    private val charAutomaton: CharAutomaton by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CharAutomaton(forms)
    }

    private val byteForms: Array<ByteArray> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        Array(forms.size) { forms[it].toByteArray(Charsets.UTF_8) }
    }
    private val useByteAutomaton: Boolean by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        forms.size > DIRECT_SCAN_THRESHOLD && byteForms.sumOf { it.size.toLong() } <= MAX_AUTOMATON_BYTES
    }
    private val maskByteFormFlags: BooleanArray by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BooleanArray(byteForms.size) { containsMaskSequence(byteForms[it]) }
    }
    private val hasMaskBytes: Boolean by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        maskByteFormFlags.any { it }
    }
    private val byteAutomaton: ByteAutomaton by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ByteAutomaton(byteForms)
    }

    fun redact(text: String, maxChars: Int = Int.MAX_VALUE): String {
        if (maxChars <= 0 || forms.isEmpty()) return text.take(maxChars)
        val limit = minOf(text.length.toLong(), maxChars.toLong() + maxFormLength.toLong()).toInt()
        val input = if (limit >= text.length) text else text.substring(0, limit)
        if (input.isEmpty()) return input
        if (!useCharAutomaton) {
            var acc = input
            for (form in forms) {
                if (acc.indexOf(form) >= 0) acc = acc.replace(form, MASK)
            }
            return if (acc.length <= maxChars) acc else acc.substring(0, maxChars)
        }
        val matched = charAutomaton.findMatches(input)
            ?: return if (input.length <= maxChars) input else input.substring(0, maxChars)
        var acc = input
        for (i in forms.indices) {
            if (!matched[i] && !(hasMaskChar && forms[i].indexOf(MASK_CHAR) >= 0)) continue
            acc = acc.replace(forms[i], MASK)
        }
        return if (acc.length <= maxChars) acc else acc.substring(0, maxChars)
    }

    fun redact(bytes: ByteArray, maxSize: Int = Int.MAX_VALUE): ByteArray {
        if (forms.isEmpty() || bytes.isEmpty()) return bytes
        if (!useByteAutomaton) {
            var acc = bytes
            for (needle in byteForms) {
                acc = replaceBytes(acc, needle, MASK_BYTES, maxSize)
            }
            return acc
        }
        val matched = byteAutomaton.findMatches(bytes) ?: return bytes
        val targets = byteForms
        var acc = bytes
        val checkMaskBytes = hasMaskBytes
        val maskFlags = if (checkMaskBytes) maskByteFormFlags else null
        for (i in targets.indices) {
            if (!matched[i] && !(checkMaskBytes && maskFlags!![i])) continue
            acc = replaceBytes(acc, targets[i], MASK_BYTES, maxSize)
        }
        return acc
    }

    private class CharAutomaton(forms: Array<String>) {
        private val formCount = forms.size
        private val rootAscii = IntArray(128)
        private val rootNonAsciiChars: CharArray
        private val rootNonAsciiNext: IntArray
        private val edgeStart: IntArray
        private val edgeCount: IntArray
        private val edgeChars: CharArray
        private val edgeNext: IntArray
        private val fail: IntArray
        private val matchForm: IntArray
        private val dictLink: IntArray
        private val firstHit: IntArray

        init {
            val transitions = ArrayList<HashMap<Char, Int>>(64)
            val matchList = ArrayList<Int>(64)
            transitions.add(HashMap())
            matchList.add(-1)

            for (formIdx in forms.indices) {
                val pattern = forms[formIdx]
                if (pattern.isEmpty()) continue
                var state = 0
                for (ch in pattern) {
                    val map = transitions[state]
                    val next = map[ch]
                    if (next != null) {
                        state = next
                    } else {
                        val created = transitions.size
                        map[ch] = created
                        transitions.add(HashMap())
                        matchList.add(-1)
                        state = created
                    }
                }
                if (matchList[state] < 0) matchList[state] = formIdx
            }

            val nodeCount = transitions.size
            var nonAsciiCount = 0
            for ((ch, next) in transitions[0]) {
                if (ch.code < 128) {
                    rootAscii[ch.code] = next
                } else {
                    nonAsciiCount++
                }
            }
            if (nonAsciiCount == 0) {
                rootNonAsciiChars = EMPTY_CHARS
                rootNonAsciiNext = EMPTY_INTS
            } else {
                val sorted = transitions[0].entries.filter { it.key.code >= 128 }.sortedBy { it.key }
                rootNonAsciiChars = CharArray(sorted.size) { sorted[it].key }
                rootNonAsciiNext = IntArray(sorted.size) { sorted[it].value }
            }

            edgeStart = IntArray(nodeCount)
            edgeCount = IntArray(nodeCount)
            var totalNonRootEdges = 0
            for (s in 1 until nodeCount) totalNonRootEdges += transitions[s].size
            edgeChars = CharArray(totalNonRootEdges)
            edgeNext = IntArray(totalNonRootEdges)
            var cursor = 0
            for (s in 1 until nodeCount) {
                val map = transitions[s]
                edgeStart[s] = cursor
                edgeCount[s] = map.size
                if (map.size == 1) {
                    val entry = map.entries.first()
                    edgeChars[cursor] = entry.key
                    edgeNext[cursor] = entry.value
                    cursor++
                } else if (map.size > 1) {
                    val entries = map.entries.sortedBy { it.key }
                    for (entry in entries) {
                        edgeChars[cursor] = entry.key
                        edgeNext[cursor] = entry.value
                        cursor++
                    }
                }
            }

            fail = IntArray(nodeCount)
            matchForm = IntArray(nodeCount) { matchList[it] }
            dictLink = IntArray(nodeCount) { -1 }
            firstHit = IntArray(nodeCount) { -1 }

            val queue = IntArray(nodeCount)
            var head = 0
            var tail = 0
            for (next in transitions[0].values) {
                fail[next] = 0
                firstHit[next] = if (matchForm[next] >= 0) next else -1
                queue[tail++] = next
            }
            while (head < tail) {
                val u = queue[head++]
                val start = edgeStart[u]
                val end = start + edgeCount[u]
                for (e in start until end) {
                    val ch = edgeChars[e]
                    val v = edgeNext[e]
                    var f = fail[u]
                    var resolved = -1
                    while (f != 0) {
                        resolved = stepNonRoot(f, ch)
                        if (resolved >= 0) break
                        f = fail[f]
                    }
                    if (resolved < 0) resolved = stepRoot(ch)
                    fail[v] = resolved
                    val link = if (matchForm[resolved] >= 0) resolved else dictLink[resolved]
                    dictLink[v] = link
                    firstHit[v] = if (matchForm[v] >= 0) v else link
                    queue[tail++] = v
                }
            }
        }

        private fun stepRoot(c: Char): Int {
            if (c.code < 128) return rootAscii[c.code]
            val chars = rootNonAsciiChars
            val count = chars.size
            if (count == 0) return 0
            if (count == 1) return if (chars[0] == c) rootNonAsciiNext[0] else 0
            if (count <= 8) {
                for (i in 0 until count) {
                    val ec = chars[i]
                    if (ec == c) return rootNonAsciiNext[i]
                    if (ec > c) return 0
                }
                return 0
            }
            var lo = 0
            var hi = count - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val ec = chars[mid]
                when {
                    ec < c -> lo = mid + 1
                    ec > c -> hi = mid - 1
                    else -> return rootNonAsciiNext[mid]
                }
            }
            return 0
        }

        private fun stepNonRoot(state: Int, c: Char): Int {
            val count = edgeCount[state]
            if (count == 0) return -1
            val start = edgeStart[state]
            if (count == 1) return if (edgeChars[start] == c) edgeNext[start] else -1
            if (count <= 8) {
                val end = start + count
                for (i in start until end) {
                    val ec = edgeChars[i]
                    if (ec == c) return edgeNext[i]
                    if (ec > c) return -1
                }
                return -1
            }
            var lo = start
            var hi = start + count - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val ec = edgeChars[mid]
                when {
                    ec < c -> lo = mid + 1
                    ec > c -> hi = mid - 1
                    else -> return edgeNext[mid]
                }
            }
            return -1
        }

        fun findMatches(input: String): BooleanArray? {
            var state = 0
            var matched: BooleanArray? = null
            val n = input.length
            var i = 0
            while (i < n) {
                val c = input[i]
                if (state == 0) {
                    state = stepRoot(c)
                } else {
                    var next = stepNonRoot(state, c)
                    while (next < 0) {
                        state = fail[state]
                        if (state == 0) {
                            next = stepRoot(c)
                            break
                        }
                        next = stepNonRoot(state, c)
                    }
                    state = next
                }
                var hit = firstHit[state]
                if (hit >= 0) {
                    val bits = matched ?: BooleanArray(formCount).also { matched = it }
                    while (hit >= 0) {
                        val idx = matchForm[hit]
                        if (bits[idx]) break
                        bits[idx] = true
                        hit = dictLink[hit]
                    }
                }
                i++
            }
            return matched
        }
    }

    private class ByteAutomaton(forms: Array<ByteArray>) {
        private val formCount = forms.size
        private val rootTable = IntArray(256)
        private val edgeStart: IntArray
        private val edgeCount: IntArray
        private val edgeBytes: IntArray
        private val edgeNext: IntArray
        private val fail: IntArray
        private val matchForm: IntArray
        private val dictLink: IntArray
        private val firstHit: IntArray

        init {
            val transitions = ArrayList<HashMap<Int, Int>>(64)
            val matchList = ArrayList<Int>(64)
            transitions.add(HashMap())
            matchList.add(-1)

            for (formIdx in forms.indices) {
                val pattern = forms[formIdx]
                if (pattern.isEmpty()) continue
                var state = 0
                for (b in pattern) {
                    val unsigned = b.toInt() and 0xFF
                    val map = transitions[state]
                    val next = map[unsigned]
                    if (next != null) {
                        state = next
                    } else {
                        val created = transitions.size
                        map[unsigned] = created
                        transitions.add(HashMap())
                        matchList.add(-1)
                        state = created
                    }
                }
                if (matchList[state] < 0) matchList[state] = formIdx
            }

            val nodeCount = transitions.size
            for ((b, next) in transitions[0]) {
                rootTable[b] = next
            }

            edgeStart = IntArray(nodeCount)
            edgeCount = IntArray(nodeCount)
            var totalNonRootEdges = 0
            for (s in 1 until nodeCount) totalNonRootEdges += transitions[s].size
            edgeBytes = IntArray(totalNonRootEdges)
            edgeNext = IntArray(totalNonRootEdges)
            var cursor = 0
            for (s in 1 until nodeCount) {
                val map = transitions[s]
                edgeStart[s] = cursor
                edgeCount[s] = map.size
                if (map.size == 1) {
                    val entry = map.entries.first()
                    edgeBytes[cursor] = entry.key
                    edgeNext[cursor] = entry.value
                    cursor++
                } else if (map.size > 1) {
                    val entries = map.entries.sortedBy { it.key }
                    for (entry in entries) {
                        edgeBytes[cursor] = entry.key
                        edgeNext[cursor] = entry.value
                        cursor++
                    }
                }
            }

            fail = IntArray(nodeCount)
            matchForm = IntArray(nodeCount) { matchList[it] }
            dictLink = IntArray(nodeCount) { -1 }
            firstHit = IntArray(nodeCount) { -1 }

            val queue = IntArray(nodeCount)
            var head = 0
            var tail = 0
            for (next in transitions[0].values) {
                fail[next] = 0
                firstHit[next] = if (matchForm[next] >= 0) next else -1
                queue[tail++] = next
            }
            while (head < tail) {
                val u = queue[head++]
                val start = edgeStart[u]
                val end = start + edgeCount[u]
                for (e in start until end) {
                    val b = edgeBytes[e]
                    val v = edgeNext[e]
                    var f = fail[u]
                    var resolved = -1
                    while (f != 0) {
                        resolved = stepNonRoot(f, b)
                        if (resolved >= 0) break
                        f = fail[f]
                    }
                    if (resolved < 0) resolved = rootTable[b]
                    fail[v] = resolved
                    val link = if (matchForm[resolved] >= 0) resolved else dictLink[resolved]
                    dictLink[v] = link
                    firstHit[v] = if (matchForm[v] >= 0) v else link
                    queue[tail++] = v
                }
            }
        }

        private fun stepNonRoot(state: Int, b: Int): Int {
            val count = edgeCount[state]
            if (count == 0) return -1
            val start = edgeStart[state]
            if (count == 1) return if (edgeBytes[start] == b) edgeNext[start] else -1
            if (count <= 8) {
                val end = start + count
                for (i in start until end) {
                    val eb = edgeBytes[i]
                    if (eb == b) return edgeNext[i]
                    if (eb > b) return -1
                }
                return -1
            }
            var lo = start
            var hi = start + count - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val eb = edgeBytes[mid]
                when {
                    eb < b -> lo = mid + 1
                    eb > b -> hi = mid - 1
                    else -> return edgeNext[mid]
                }
            }
            return -1
        }

        fun findMatches(bytes: ByteArray): BooleanArray? {
            var state = 0
            var matched: BooleanArray? = null
            val n = bytes.size
            var i = 0
            while (i < n) {
                val b = bytes[i].toInt() and 0xFF
                if (state == 0) {
                    state = rootTable[b]
                } else {
                    var next = stepNonRoot(state, b)
                    while (next < 0) {
                        state = fail[state]
                        if (state == 0) {
                            next = rootTable[b]
                            break
                        }
                        next = stepNonRoot(state, b)
                    }
                    state = next
                }
                var hit = firstHit[state]
                if (hit >= 0) {
                    val bits = matched ?: BooleanArray(formCount).also { matched = it }
                    while (hit >= 0) {
                        val idx = matchForm[hit]
                        if (bits[idx]) break
                        bits[idx] = true
                        hit = dictLink[hit]
                    }
                }
                i++
            }
            return matched
        }
    }

    companion object {
        private const val MASK = "••••"
        private const val MASK_CHAR = '•'
        private val MASK_BYTES = MASK.toByteArray(Charsets.UTF_8)
        private val MASK_CHAR_BYTES = MASK_CHAR.toString().toByteArray(Charsets.UTF_8)
        private val EMPTY_CHARS = CharArray(0)
        private val EMPTY_INTS = IntArray(0)
        private val whitespaceRun = Regex("\\s+")
        private const val DIRECT_SCAN_THRESHOLD = 4
        // Caps Trie construction memory (~1 MB) even if a vault holds many max-length secrets.
        private const val MAX_AUTOMATON_CHARS = 32_768L
        private const val MAX_AUTOMATON_BYTES = 32_768L
        private val EMPTY = OrbitVaultRedactor(emptyArray())

        fun compile(secrets: Collection<String>): OrbitVaultRedactor {
            if (secrets.isEmpty()) return EMPTY
            val unique = normalizeSecrets(secrets)
            if (unique.isEmpty()) return EMPTY
            val forms = buildForms(unique)
            return if (forms.isEmpty()) EMPTY else OrbitVaultRedactor(forms)
        }

        fun redact(text: String, secrets: Collection<String>, maxChars: Int): String {
            if (maxChars <= 0 || secrets.isEmpty()) return text.take(maxChars)
            return compile(secrets).redact(text, maxChars)
        }

        fun redact(bytes: ByteArray, secrets: Collection<String>, maxSize: Int): ByteArray {
            if (bytes.isEmpty() || secrets.isEmpty()) return bytes
            return compile(secrets).redact(bytes, maxSize)
        }

        private fun normalizeSecrets(secrets: Collection<String>): List<String> {
            val seen = LinkedHashSet<String>(secrets.size)
            for (s in secrets) {
                if (s.isNotEmpty()) seen.add(s)
            }
            return if (seen.isEmpty()) emptyList() else ArrayList(seen)
        }

        private fun buildForms(secrets: List<String>): Array<String> {
            val set = LinkedHashSet<String>(secrets.size * 4)
            for (secret in secrets) {
                appendVariants(secret, set)
            }
            if (set.isEmpty()) return emptyArray()
            return set.toTypedArray().apply { sortByDescending { it.length } }
        }

        private fun appendVariants(secret: String, out: MutableSet<String>) {
            val minLen = minOf(4, secret.length)
            fun add(v: String?) {
                if (v != null && v.isNotEmpty() && v.length >= minLen) out.add(v)
            }
            add(secret)
            val encoded = runCatching { java.net.URLEncoder.encode(secret, "UTF-8") }.getOrNull()
            add(encoded)
            if (encoded != null && encoded.indexOf('+') >= 0) add(encoded.replace("+", "%20"))
            // How the terminal proxy writes a key into a URL path.
            add(OrbitVaultBroker.encodePathSegment(secret))
            if (secret.indexOfAny(HTML_ESCAPE_CHARS) >= 0) {
                add(
                    secret.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                        .replace("\"", "&quot;").replace("'", "&#39;")
                )
            }
            val quoted = JSONObject.quote(secret)
            add(quoted.substring(1, quoted.length - 1))
            // Keep regex replacement unconditional so Android ICU \s handles Unicode whitespace (e.g. U+00A0).
            add(secret.trim().replace(whitespaceRun, " "))
        }

        private val HTML_ESCAPE_CHARS = charArrayOf('&', '<', '>', '"', '\'')

        /**
         * True when [bytes] contains the full UTF-8 sequence of '•' (E2 80 A2). Because every
         * variant is valid UTF-8 and UTF-8 is self-synchronizing, a variant can match across an
         * inserted "••••" mask only if it contains that full 3-byte sequence (avoiding false
         * positives on unrelated CJK characters that happen to share continuation byte 0x80).
         */
        private fun containsMaskSequence(bytes: ByteArray): Boolean {
            val b0 = MASK_CHAR_BYTES[0]
            val b1 = MASK_CHAR_BYTES[1]
            val b2 = MASK_CHAR_BYTES[2]
            val last = bytes.size - 3
            var i = 0
            while (i <= last) {
                if (bytes[i] == b0 && bytes[i + 1] == b1 && bytes[i + 2] == b2) return true
                i++
            }
            return false
        }

        internal fun replaceBytes(source: ByteArray, needle: ByteArray, replacement: ByteArray, maxSize: Int): ByteArray {
            if (needle.isEmpty() || source.size < needle.size) return source
            var out: java.io.ByteArrayOutputStream? = null
            var copied = 0
            var i = 0
            val last = source.size - needle.size
            val first = needle[0]
            while (i <= last) {
                if (source[i] != first) {
                    i++
                    continue
                }
                var j = 1
                while (j < needle.size && source[i + j] == needle[j]) j++
                if (j == needle.size) {
                    val o = out ?: java.io.ByteArrayOutputStream(source.size).also { out = it }
                    o.write(source, copied, i - copied)
                    o.write(replacement)
                    if (o.size() > maxSize) throw OrbitVault.TooLarge()
                    i += needle.size
                    copied = i
                } else i++
            }
            val o = out ?: return source
            o.write(source, copied, source.size - copied)
            if (o.size() > maxSize) throw OrbitVault.TooLarge()
            return o.toByteArray()
        }
    }
}
