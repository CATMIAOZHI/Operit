package com.ai.assistance.operit.features.orbit

import java.net.URLDecoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Two-step verification codes (TOTP, RFC 6238) for keys kept in [OrbitVault]. The key never
 * leaves the vault; only the current code is handed out.
 */
internal object OrbitTotp {
    /** How a saved key makes codes; stored in [OrbitVault.Entry.placement] as `SHA1:6:30`. */
    data class Params(val algorithm: String = "SHA1", val digits: Int = 6, val period: Int = 30) {
        fun encode() = "$algorithm:$digits:$period"
    }

    /** What a QR code, a link or a typed key gave: the key in Base32 and what it is for. */
    data class Parsed(val secret: String, val issuer: String, val account: String, val params: Params)

    class Invalid(val reason: Reason) : IllegalArgumentException(reason.name)
    enum class Reason { NOT_TIME_BASED, BAD_LINK, BAD_KEY, UNSUPPORTED }

    private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    /** 64 bits: shorter keys are not real two-step keys and would be easy to guess. */
    private const val MIN_KEY_BYTES = 8

    /**
     * Add sheets open now. While one is, a key may be on the clipboard, so Orbit's browser does
     * not read the clipboard.
     */
    val adding = java.util.concurrent.atomic.AtomicInteger(0)

    /** True when all of [clip] is [key] itself or a link to it; a longer text that merely contains it is left alone. */
    fun clipHolds(clip: String, key: String): Boolean =
        clip.trim().let { one -> '\n' !in one && '\r' !in one && runCatching { parse(one).secret == key }.getOrDefault(false) }

    fun decodeParams(text: String): Params {
        val parts = text.split(':')
        val algorithm = parts.getOrNull(0)?.takeIf { it in ALGORITHMS } ?: "SHA1"
        val digits = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 6..8 } ?: 6
        val period = parts.getOrNull(2)?.toIntOrNull()?.takeIf { it in 10..300 } ?: 30
        return Params(algorithm, digits, period)
    }

    private val ALGORITHMS = setOf("SHA1", "SHA256", "SHA512")

    private fun stripped(text: String) = text.uppercase().filterNot { it == ' ' || it == '-' || it == '\t' || it == '\n' || it == '\r' }

    /** False when [text] has something a key never has, so the user can be told while typing. */
    fun keyChars(text: String): Boolean = stripped(text).trimEnd('=').all { it in BASE32 }

    /** True when [text] carries [key], even written with spaces or dashes in it. */
    fun containsKey(text: String, key: String): Boolean =
        key.isNotEmpty() && (text.contains(key, true) || stripped(text).contains(key))

    /**
     * The key as typed (spaces, dashes, lower case and trailing padding allowed), or null when it
     * is not whole Base32 or too short to be a real key.
     */
    fun normalizeKey(text: String): String? {
        val padded = stripped(text)
        val key = padded.trimEnd('=')
        if (key.isEmpty() || key.length > 256 || key.any { it !in BASE32 }) return null
        // Lengths that cannot end on a whole byte mean a character is missing or one too many.
        if (key.length % 8 in setOf(1, 3, 6)) return null
        if (padded.length != key.length && padded.length % 8 != 0) return null
        return key.takeIf { base32(it).size >= MIN_KEY_BYTES }
    }

    /**
     * A key typed by hand or an `otpauth://totp/...` link (from a QR code). Throws [Invalid] with
     * what is wrong, so the sheet can say it.
     */
    fun parse(text: String): Parsed {
        val trimmed = text.trim()
        if (!trimmed.startsWith("otpauth", ignoreCase = true)) {
            return Parsed(normalizeKey(trimmed) ?: throw Invalid(Reason.BAD_KEY), "", "", Params())
        }
        // Read by hand: some apps put spaces in the label, which a strict URI parser rejects.
        if (!trimmed.startsWith("otpauth://", ignoreCase = true)) throw Invalid(Reason.BAD_LINK)
        val rest = trimmed.substring("otpauth://".length)
        val type = rest.substringBefore('/').substringBefore('?')
        when (type.lowercase()) {
            "totp" -> Unit
            "hotp" -> throw Invalid(Reason.NOT_TIME_BASED)
            else -> throw Invalid(Reason.BAD_LINK)
        }
        val rawPath = rest.substring(type.length).substringBefore('?').removePrefix("/")
        val rawQuery = rest.substringAfter('?', "").substringBefore('#')
        val query = rawQuery.split('&').filter { it.isNotEmpty() }.associate { pair ->
            val name = pair.substringBefore('=').lowercase()
            name to decode(pair.substringAfter('=', ""))
        }
        val secret = normalizeKey(query["secret"].orEmpty()) ?: throw Invalid(Reason.BAD_KEY)
        val algorithm = query["algorithm"]?.uppercase()?.replace("-", "") ?: "SHA1"
        // Missing means the usual value; anything else that cannot be read is not supported.
        val digits = query["digits"]?.let { it.toIntOrNull() ?: throw Invalid(Reason.UNSUPPORTED) } ?: 6
        val period = query["period"]?.let { it.toIntOrNull() ?: throw Invalid(Reason.UNSUPPORTED) } ?: 30
        if (algorithm !in ALGORITHMS || digits !in 6..8 || period !in 10..300) throw Invalid(Reason.UNSUPPORTED)
        // The label is "Issuer:account" or just "account"; the issuer parameter wins when both are there.
        // A plus in the label is a plus (an account like a+b@x.com), unlike in the query.
        val label = decode(rawPath.replace("+", "%2B"))
        val labelIssuer = label.substringBefore(':', "").trim()
        val account = label.substringAfter(':').trim()
        val issuer = query["issuer"]?.trim().orEmpty().ifEmpty { labelIssuer }
        // A name that carries the key would show it wherever the name is shown.
        if (containsKey(issuer, secret) || containsKey(account, secret)) throw Invalid(Reason.BAD_LINK)
        return Parsed(secret, issuer.take(MAX_NAME), account.take(MAX_NAME), Params(algorithm, digits, period))
    }

    const val MAX_NAME = 100

    private fun decode(text: String) = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)

    /** The code for [timeMillis]. */
    fun code(secret: String, params: Params, timeMillis: Long): String {
        val counter = Math.floorDiv(timeMillis / 1000, params.period.toLong())
        val message = ByteArray(8) { i -> (counter ushr (8 * (7 - i))).toByte() }
        val key = base32(secret)
        val mac = Mac.getInstance("Hmac${params.algorithm}")
        mac.init(SecretKeySpec(key, "RAW"))
        val hash = mac.doFinal(message)
        key.fill(0)
        val offset = hash.last().toInt() and 0x0f
        val binary = ((hash[offset].toInt() and 0x7f) shl 24) or
            ((hash[offset + 1].toInt() and 0xff) shl 16) or
            ((hash[offset + 2].toInt() and 0xff) shl 8) or
            (hash[offset + 3].toInt() and 0xff)
        var mod = 1
        repeat(params.digits) { mod *= 10 }
        return (binary % mod).toString().padStart(params.digits, '0')
    }

    /** Seconds the code for [timeMillis] stays valid. */
    fun secondsLeft(params: Params, timeMillis: Long): Int {
        val elapsed = Math.floorMod(timeMillis / 1000, params.period.toLong()).toInt()
        return params.period - elapsed
    }

    /** "123456" as "123 456", easier to read and type. */
    fun grouped(code: String): String = when (code.length) {
        6 -> code.substring(0, 3) + " " + code.substring(3)
        8 -> code.substring(0, 4) + " " + code.substring(4)
        else -> code
    }

    private fun base32(text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(text.length * 5 / 8)
        var buffer = 0
        var bits = 0
        for (c in text) {
            val value = BASE32.indexOf(c)
            require(value >= 0) { "Not Base32" }
            // Only the bits not yet written (at most 12) are kept.
            buffer = ((buffer shl 5) or value) and 0xfff
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }
}
