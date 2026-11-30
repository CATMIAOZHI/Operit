package com.ai.assistance.operit.util

/**
 * A 128-bit fingerprint of a text, read straight from its UTF-16 chars (no byte copy), for caches
 * that only need to know whether a long text is the same as before without keeping the text.
 */
internal data class ContentFingerprint(val length: Int, val high: Long, val low: Long) {
    companion object {
        fun of(text: String): ContentFingerprint {
            var high = -0x340d631b7bdddcdbL // FNV-1a 64 offset basis
            var low = -0x61c8864680b583ebL // golden ratio constant
            for (i in text.indices) {
                val c = text[i].code.toLong()
                high = (high xor c) * 0x100000001B3L
                low = (low + c) * -0x3d4d51c2d82b14b1L // odd multiplier
                low = low xor (low ushr 29)
            }
            return ContentFingerprint(text.length, high, low)
        }
    }
}
