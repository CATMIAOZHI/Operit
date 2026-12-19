package com.ai.assistance.operit.features.orbit

import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * A vault backup the user takes to a new phone. The vault itself is sealed with a key that never
 * leaves this phone, so it is left out of ordinary backups; this file is sealed with a password
 * the user picks instead (PBKDF2-SHA256, then AES-256-GCM), and opens anywhere with it.
 */
internal object OrbitVaultBackup {
    private const val FORMAT = "orbit-vault-backup"
    private const val VERSION = 1
    const val ITERATIONS = 210_000
    const val MIN_PASSWORD = 8
    /** More than a full vault of the longest values (100 OAuth logins); a bigger file is not one of these. */
    const val MAX_BYTES = 16 * 1024 * 1024

    class WrongPassword : IllegalArgumentException("Wrong password or damaged file")
    class NotBackup : IllegalArgumentException("Not a vault backup")

    private fun header(iterations: Int) = "$FORMAT:$VERSION:$iterations".toByteArray(Charsets.UTF_8)

    private fun key(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(bytes, "AES").also { bytes.fill(0) }
        } finally {
            spec.clearPassword()
        }
    }

    fun seal(plain: String, password: CharArray, iterations: Int = ITERATIONS): ByteArray {
        require(password.size >= MIN_PASSWORD) { "Password too short" }
        val random = SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt, iterations), GCMParameterSpec(128, iv))
        cipher.updateAAD(header(iterations))
        val data = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val b64 = Base64.getEncoder()
        return JSONObject().put("format", FORMAT).put("version", VERSION).put("kdf", "PBKDF2WithHmacSHA256")
            .put("iterations", iterations).put("salt", b64.encodeToString(salt)).put("iv", b64.encodeToString(iv))
            .put("data", b64.encodeToString(data)).toString().toByteArray(Charsets.UTF_8)
    }

    /** True when [bytes] looks like one of these files, so the right message can be shown before asking for a password. */
    fun isBackup(bytes: ByteArray): Boolean = runCatching {
        bytes.size <= MAX_BYTES && JSONObject(bytes.toString(Charsets.UTF_8)).optString("format") == FORMAT
    }.getOrDefault(false)

    fun open(bytes: ByteArray, password: CharArray): String {
        if (!isBackup(bytes)) throw NotBackup()
        val o = JSONObject(bytes.toString(Charsets.UTF_8))
        if (o.optInt("version") != VERSION || o.optString("kdf") != "PBKDF2WithHmacSHA256") throw NotBackup()
        val iterations = o.optInt("iterations")
        // A tampered count could make opening take forever or be no protection at all.
        if (iterations !in 100_000..2_000_000) throw NotBackup()
        val b64 = Base64.getDecoder()
        val salt = runCatching { b64.decode(o.getString("salt")) }.getOrNull() ?: throw NotBackup()
        val iv = runCatching { b64.decode(o.getString("iv")) }.getOrNull() ?: throw NotBackup()
        val data = runCatching { b64.decode(o.getString("data")) }.getOrNull() ?: throw NotBackup()
        if (salt.size != 16 || iv.size != 12) throw NotBackup()
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(password, salt, iterations), GCMParameterSpec(128, iv))
            cipher.updateAAD(header(iterations))
            cipher.doFinal(data).toString(Charsets.UTF_8)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw WrongPassword()
        }
    }
}
