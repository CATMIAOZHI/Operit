package com.ai.assistance.operit.features.orbit

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Host-only ciphertext; intentionally outside both Android and Operit's files/shared_prefs backups. */
internal class OrbitSecretFile(
    private val file: File,
    private val maxPlainBytes: Int = 1_900_000,
    private val key: () -> SecretKey
) {
    fun delete() { Files.deleteIfExists(file.toPath()) }
    /** Whether anything is stored, without decrypting it. */
    fun exists(): Boolean = file.exists()
    /** Changes when the stored file does (time and size), read without decrypting it; 0 when there is none. */
    fun stamp(): Long = if (file.exists()) file.lastModified() * 31 + file.length() else 0L
    internal fun readRawBytes(): ByteArray? {
        val size = file.length()
        if (size == 0L && !file.exists()) return null
        require(size in 30L..(maxPlainBytes.toLong() + 29)) { "Invalid protected store" }
        return try {
            Files.readAllBytes(file.toPath())
        } catch (_: java.nio.file.NoSuchFileException) {
            null
        }
    }
    internal fun decryptBytes(bytes: ByteArray): String {
        require(bytes.size.toLong() in 30L..(maxPlainBytes.toLong() + 29)) { "Invalid protected store" }
        require(bytes[0] == 1.toByte()) { "Invalid protected store" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        cipher.updateAAD(file.name.toByteArray())
        return cipher.doFinal(bytes.copyOfRange(13, bytes.size)).toString(Charsets.UTF_8)
    }
    fun read(): String? = readRawBytes()?.let(::decryptBytes)

    fun write(text: String) {
        val plain = text.toByteArray(Charsets.UTF_8)
        require(plain.size <= maxPlainBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(file.name.toByteArray())
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
        check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
        val temporary = File.createTempFile(".secret-", ".tmp", file.parentFile)
        try {
            temporary.outputStream().use { it.write(bytes); it.fd.sync() }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temporary.delete() }
    }

    companion object {
        private const val ALIAS = "operit.orbit.host.secrets.v1"
        /** Keystore marks of sends already started, one per approval ([OrbitApprovals]). */
        const val SENT_PREFIX = "operit.orbit.sent."
        @Volatile private var cachedAndroidKey: SecretKey? = null
        private fun androidKey(): SecretKey {
            cachedAndroidKey?.let { return it }
            return synchronized(this) {
                cachedAndroidKey?.let { return it }
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val resolved = (store.getKey(ALIAS, null) as? SecretKey)
                    ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                        init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                    }.generateKey()
                cachedAndroidKey = resolved
                resolved
            }
        }
        fun forBrowserDownloads(context: Context): OrbitSecretFile =
            // Existing download journals had no connector-sized limit; preserve their capacity.
            OrbitSecretFile(File(context.noBackupFilesDir, "browser-downloads-v1.bin"),
                maxPlainBytes = Int.MAX_VALUE - 29, key = ::androidKey)

        /**
         * One of an Orbit's private stores (its forget plan, its vault), kept
         * encrypted outside backups. [kind] names the store; one file per Orbit and kind.
         */
        fun forOrbit(context: Context, orbitId: String, kind: String, maxPlainBytes: Int = 1_900_000): OrbitSecretFile {
            require(orbitId.matches(Regex("[a-zA-Z0-9-]{1,64}")) && kind.matches(Regex("[a-z]{1,20}"))) { "Bad store name" }
            return OrbitSecretFile(File(context.noBackupFilesDir, "orbit-$kind-$orbitId.bin"), maxPlainBytes, key = ::androidKey)
        }

        /** Every private store of one Orbit, for when the Orbit is deleted. */
        fun deleteAllForOrbit(context: Context, orbitId: String, excludeKinds: Set<String> = emptySet()) {
            val excluded = excludeKinds.mapTo(HashSet()) { "orbit-$it-$orbitId.bin" }
            context.noBackupFilesDir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("orbit-") && it.name.endsWith("-$orbitId.bin") && it.name !in excluded }
                ?.forEach { Files.deleteIfExists(it.toPath()) }
            runCatching {
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                store.aliases().toList().filter { it.startsWith("$SENT_PREFIX$orbitId.") }.forEach { store.deleteEntry(it) }
            }
        }

        /** Removes stores older versions kept and nothing reads any more (the old "forgotten" list). */
        fun deleteRetired(context: Context, orbitId: String) {
            RETIRED.forEach { kind -> Files.deleteIfExists(forOrbit(context, orbitId, kind).file.toPath()) }
        }

        private val RETIRED = listOf("forgotten")
    }
}
