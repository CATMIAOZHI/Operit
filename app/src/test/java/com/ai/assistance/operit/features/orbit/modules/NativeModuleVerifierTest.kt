package com.ai.assistance.operit.features.orbit.modules

import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A module is used only when it is signed by a trusted key, fits the phone and is exactly what it lists. */
class NativeModuleVerifierTest {
    @get:Rule val folder = TemporaryFolder()

    private fun keys(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private val signer = keys()
    private val trust = NativeModuleTrust(mapOf("test" to (signer.public to NativeModuleTrust.KNOWN)))

    /** An ELF header for arm64 shared objects, padded. */
    private val library = ByteArray(128).also {
        it[0] = 0x7f; it[1] = 'E'.code.toByte(); it[2] = 'L'.code.toByte(); it[3] = 'F'.code.toByte()
        it[4] = 2; it[5] = 1; it[18] = 183.toByte()
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun pack(
        id: String = NativeModuleTrust.PROXY,
        abi: String = "arm64-v8a",
        listedPath: String = "lib/arm64-v8a/libcore.so",
        listed: ByteArray = library,
        packed: ByteArray = library,
        key: KeyPair = signer,
    ): File {
        val manifest = NativeModuleManifest(
            format = NativeModuleVerifier.FORMAT, id = id, title = "t", version = "1", versionCode = 1,
            hostApi = NativeModuleVerifier.HOST_API, minSdk = 26, abi = abi, keyId = "test",
            libraries = listOf(listedPath),
            files = listOf(NativeModuleFile(listedPath, listed.size.toLong(), sha(listed))),
            license = "",
        )
        val bytes = Json.encodeToString(NativeModuleManifest.serializer(), manifest).toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").apply { initSign(key.private); update(bytes) }.sign()
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(NativeModuleVerifier.MANIFEST)); zip.write(bytes); zip.closeEntry()
            zip.putNextEntry(ZipEntry(NativeModuleVerifier.SIGNATURE)); zip.write(Base64.getEncoder().encode(signature)); zip.closeEntry()
            zip.putNextEntry(ZipEntry(listedPath)); zip.write(packed); zip.closeEntry()
        }
        return file
    }

    private fun check(file: File) = NativeModuleVerifier.check(file, trust, listOf("arm64-v8a"), 34)

    @Test
    fun aSignedModuleUnpacksExactly() {
        val file = pack()
        val checked = check(file)
        assertEquals(NativeModuleTrust.PROXY, checked.manifest.id)
        val dir = folder.newFolder()
        NativeModuleVerifier.extract(file, checked, dir)
        assertArrayEquals(library, File(dir, "lib/arm64-v8a/libcore.so").readBytes())
        NativeModuleVerifier.recheck(dir, checked.manifest)
    }

    @Test
    fun aChangedFileIsRefused() {
        val other = library.copyOf().also { it[100] = 1 }
        val file = pack(packed = other)
        val checked = check(file)
        assertThrows(NativeModuleVerifier.Rejected::class.java) { NativeModuleVerifier.extract(file, checked, folder.newFolder()) }
    }

    @Test
    fun aFileChangedAfterInstallIsRefused() {
        val file = pack()
        val checked = check(file)
        val dir = folder.newFolder()
        NativeModuleVerifier.extract(file, checked, dir)
        File(dir, "lib/arm64-v8a/libcore.so").apply { setWritable(true); writeBytes(library.copyOf().also { it[90] = 9 }) }
        assertThrows(Exception::class.java) { NativeModuleVerifier.recheck(dir, checked.manifest) }
    }

    @Test
    fun anotherKeyIsRefused() {
        assertThrows(NativeModuleVerifier.Rejected::class.java) { check(pack(key = keys())) }
    }

    @Test
    fun anUnknownModuleIsRefused() {
        assertThrows(NativeModuleVerifier.Rejected::class.java) { check(pack(id = "orbit.other")) }
    }

    @Test
    fun anotherAbiIsRefused() {
        assertThrows(NativeModuleVerifier.Rejected::class.java) { check(pack(abi = "x86_64", listedPath = "lib/x86_64/libcore.so")) }
    }

    @Test
    fun aPathLeavingTheModuleIsRefused() {
        assertThrows(NativeModuleVerifier.Rejected::class.java) { check(pack(listedPath = "lib/arm64-v8a/../../evil.so")) }
    }
}
