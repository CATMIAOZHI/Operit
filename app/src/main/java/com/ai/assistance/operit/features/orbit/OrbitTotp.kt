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

    /** Keys the user copied from Orbit this run, as hashes: Orbit's browser does not read or paste them for Orbit. */
    private val copied = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun digest(key: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** The user copied [key] (their own choice); see [holdsSecret]. */
    fun rememberCopied(key: String) {
        normalizeKey(key)?.let { copied += digest(it) }
    }

    /**
     * True when [text] is or carries a two-step key: a setup link, an export from another
     * authenticator, or a key the user copied from Orbit. Orbit's browser never shows or pastes these.
     */
    fun holdsSecret(text: String): Boolean {
        if (text.contains("otpauth://", true) || text.contains("otpauth-migration:", true)) return true
        val one = text.trim()
        if (one.isEmpty() || one.length > 300 || '\n' in one || '\r' in one) return false
        return normalizeKey(one)?.let { digest(it) in copied } == true
    }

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

    /** An export from Google Authenticator ("Transfer accounts"): one QR code of one or more. */
    fun isMigration(text: String) = text.trim().startsWith("otpauth-migration://", ignoreCase = true)

    /**
     * One QR code of a Google Authenticator export. [batchSize] codes with the same [batchId] make
     * up one export; [unsupported] counts accounts that cannot be used here (counter-based, MD5, broken).
     */
    data class Migration(
        val accounts: List<Parsed>,
        val unsupported: Int,
        val batchIndex: Int,
        val batchSize: Int,
        val batchId: Int,
    )

    /** Reads an `otpauth-migration://offline?data=...` link; throws [Invalid] when it is not a whole one. */
    fun parseMigration(text: String): Migration {
        val trimmed = text.trim()
        if (!isMigration(trimmed)) throw Invalid(Reason.BAD_LINK)
        val raw = trimmed.substringAfter('?', "").substringBefore('#').split('&')
            .firstOrNull { it.substringBefore('=').equals("data", true) }?.substringAfter('=', "")
            ?: throw Invalid(Reason.BAD_LINK)
        // Some apps leave the Base64 plus signs unescaped, which URL decoding would turn into spaces.
        val base64 = decode(raw).replace(' ', '+').replace('-', '+').replace('_', '/').filterNot { it.isWhitespace() }
        val bytes = runCatching {
            java.util.Base64.getDecoder().decode(base64.trimEnd('=').let { it + "=".repeat((4 - it.length % 4) % 4) })
        }.getOrNull() ?: throw Invalid(Reason.BAD_LINK)
        return runCatching { readMigration(bytes) }.getOrElse { throw Invalid(Reason.BAD_LINK) }
    }

    private class Proto(val bytes: ByteArray, var pos: Int = 0, val end: Int = bytes.size) {
        fun more() = pos < end
        fun varint(): Long {
            var shift = 0
            var result = 0L
            while (true) {
                check(pos < end && shift < 64)
                val b = bytes[pos++].toInt()
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }
        fun field(): ByteArray {
            val length = varint()
            check(length in 0..(end - pos).toLong())
            return bytes.copyOfRange(pos, pos + length.toInt()).also { pos += length.toInt() }
        }
        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> pos += 8
                2 -> field()
                5 -> pos += 4
                else -> error("Unknown wire type")
            }
            check(pos <= end)
        }
    }

    private fun readMigration(bytes: ByteArray): Migration {
        val proto = Proto(bytes)
        val accounts = mutableListOf<Parsed>()
        var unsupported = 0
        var batchSize = 1
        var batchIndex = 0
        var batchId = 0
        while (proto.more()) {
            val tag = proto.varint().toInt()
            when (tag ushr 3) {
                1 -> if (tag and 7 == 2) {
                    check(accounts.size + unsupported < 500)
                    readAccount(proto.field())?.let { accounts += it } ?: unsupported++
                } else proto.skip(tag and 7)
                3 -> if (tag and 7 == 0) batchSize = proto.varint().toInt() else proto.skip(tag and 7)
                4 -> if (tag and 7 == 0) batchIndex = proto.varint().toInt() else proto.skip(tag and 7)
                5 -> if (tag and 7 == 0) batchId = proto.varint().toInt() else proto.skip(tag and 7)
                else -> proto.skip(tag and 7)
            }
        }
        check(batchSize in 1..100 && batchIndex in 0 until batchSize)
        return Migration(accounts, unsupported, batchIndex, batchSize, batchId)
    }

    /** One account of an export, or null when it cannot make codes here. */
    private fun readAccount(bytes: ByteArray): Parsed? {
        val proto = Proto(bytes)
        var secret = ByteArray(0)
        var name = ""
        var issuer = ""
        var algorithm = 0
        var digits = 0
        var type = 0
        while (proto.more()) {
            val tag = proto.varint().toInt()
            val wire = tag and 7
            when (tag ushr 3) {
                1 -> if (wire == 2) secret = proto.field() else proto.skip(wire)
                2 -> if (wire == 2) name = proto.field().toString(Charsets.UTF_8) else proto.skip(wire)
                3 -> if (wire == 2) issuer = proto.field().toString(Charsets.UTF_8) else proto.skip(wire)
                4 -> if (wire == 0) algorithm = proto.varint().toInt() else proto.skip(wire)
                5 -> if (wire == 0) digits = proto.varint().toInt() else proto.skip(wire)
                6 -> if (wire == 0) type = proto.varint().toInt() else proto.skip(wire)
                else -> proto.skip(wire)
            }
        }
        // Type 1 counts uses instead of time; unset means the usual time-based kind.
        if (type == 1) return null
        val algo = when (algorithm) { 0, 1 -> "SHA1"; 2 -> "SHA256"; 3 -> "SHA512"; else -> return null }
        val size = when (digits) { 0, 1 -> 6; 2 -> 8; else -> return null }
        val key = normalizeKey(base32Encode(secret)) ?: return null
        secret.fill(0)
        val labelIssuer = name.substringBefore(':', "").trim()
        val account = name.substringAfter(':').trim()
        val site = issuer.trim().ifEmpty { labelIssuer }
        if (containsKey(site, key) || containsKey(account, key)) return null
        return Parsed(key, site.take(MAX_NAME), account.take(MAX_NAME), Params(algo, size, 30))
    }

    /** [bytes] in Base32 without padding, as keys are shown and saved. */
    fun base32Encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = ((buffer shl 8) or (b.toInt() and 0xff)) and 0xffff
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(BASE32[(buffer shr bits) and 31])
            }
        }
        if (bits > 0) out.append(BASE32[(buffer shl (5 - bits)) and 31])
        return out.toString()
    }

    /**
     * The sites a key may fill codes into, as host names: typed as hosts or https addresses and
     * separated by commas, spaces or lines. Null when one of them is not a site.
     */
    fun siteHosts(text: String): List<String>? {
        val parts = text.split(',', '，', ' ', '\n', ';').map { it.trim() }.filter { it.isNotEmpty() }
        val hosts = parts.map { part ->
            val host = if (part.contains("://")) {
                if (!part.startsWith("https://", true)) return null
                part.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
            } else part.substringBefore('/').substringBefore(':')
            host.lowercase().removePrefix("www.").takeIf { SITE.matches(it) } ?: return null
        }.distinct()
        return hosts.takeIf { it.size <= MAX_SITES }
    }

    const val MAX_SITES = 5
    private val SITE = Regex("[a-z0-9-]+(\\.[a-z0-9-]+)*\\.[a-z][a-z0-9-]+")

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
