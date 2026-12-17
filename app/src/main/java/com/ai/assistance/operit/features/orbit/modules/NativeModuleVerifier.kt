package com.ai.assistance.operit.features.orbit.modules

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.zip.ZipFile

/**
 * Checks an Orbit native module package before anything in it is used: its layout, the signature
 * of its manifest, that it is for this device, and, while unpacking, every file's size and hash.
 */
object NativeModuleVerifier {
    const val FORMAT = 1
    /** Raised when the calls between the app and its modules change. */
    const val HOST_API = 1
    const val MANIFEST = "native-manifest.json"
    const val SIGNATURE = "native-manifest.sig"
    const val EXTENSION = ".orbitmod"

    private const val MAX_MANIFEST = 256 * 1024
    private const val MAX_FILES = 2048
    private const val MAX_FILE = 256L * 1024 * 1024
    private const val MAX_TOTAL = 768L * 1024 * 1024
    private val idPattern = Regex("[a-z0-9]+(\\.[a-z0-9_]+)+")
    private val pathPattern = Regex("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*")

    class Rejected(message: String) : Exception(message)

    /** A package whose manifest is signed by a trusted key and fits this device. */
    class Checked(val manifest: NativeModuleManifest, val manifestBytes: ByteArray, val signature: ByteArray)

    /** Whether [file] is a native module package rather than a script plugin. */
    fun isModule(file: File): Boolean = runCatching {
        ZipFile(file).use { it.getEntry(MANIFEST) != null }
    }.getOrDefault(false)

    fun check(file: File, trust: NativeModuleTrust, abis: List<String>, sdkInt: Int): Checked {
        ZipFile(file).use { zip ->
            val names = HashSet<String>()
            zip.entries().asSequence().forEach { entry ->
                if (!names.add(entry.name)) throw Rejected("The package lists ${entry.name} twice")
            }
            if (names.size > MAX_FILES + 64) throw Rejected("The package holds too many files")
            val manifestBytes = zip.getEntry(MANIFEST)?.let { zip.getInputStream(it).use { s -> readLimited(s, MAX_MANIFEST) } }
                ?: throw Rejected("The package has no manifest")
            val signature = zip.getEntry(SIGNATURE)?.let { zip.getInputStream(it).use { s -> readLimited(s, 4096) } }
                ?: throw Rejected("The package is not signed")
            val checked = checkManifest(manifestBytes, signature, trust, abis, sdkInt)
            val listed = checked.manifest.files.mapTo(HashSet()) { it.path }
            names.forEach { name ->
                when {
                    name == MANIFEST || name == SIGNATURE || name in listed -> Unit
                    name.endsWith("/") && listed.any { it.startsWith(name) } -> Unit
                    else -> throw Rejected("$name is not in the manifest")
                }
            }
            checked.manifest.files.forEach { f ->
                val entry = zip.getEntry(f.path) ?: throw Rejected("${f.path} is missing")
                if (entry.isDirectory) throw Rejected("${f.path} is a folder")
            }
            return checked
        }
    }

    /** The manifest's signature, fields and file list; the files themselves are checked as they are unpacked. */
    fun checkManifest(
        manifestBytes: ByteArray, signatureText: ByteArray, trust: NativeModuleTrust, abis: List<String>, sdkInt: Int,
    ): Checked {
        val manifest = runCatching { NativeModuleManifest.parse(manifestBytes) }.getOrElse {
            throw Rejected("The manifest cannot be read")
        }
        if (manifest.format != FORMAT) throw Rejected("Package format ${manifest.format} is not supported")
        if (!idPattern.matches(manifest.id) || manifest.id !in NativeModuleTrust.KNOWN) {
            throw Rejected("Orbit does not know the module ${manifest.id}")
        }
        val key = trust.keyFor(manifest.keyId, manifest.id) ?: throw Rejected("The module is not signed by a trusted key")
        val signature = runCatching { Base64.getDecoder().decode(signatureText.decodeToString().trim()) }.getOrElse {
            throw Rejected("The signature cannot be read")
        }
        val verified = runCatching {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(manifestBytes)
                verify(signature)
            }
        }.getOrDefault(false)
        if (!verified) throw Rejected("The signature does not match")
        if (manifest.hostApi != HOST_API) throw Rejected("The module needs a different Orbit version")
        if (manifest.abi !in abis) throw Rejected("The module is for ${manifest.abi}, this phone runs ${abis.joinToString()}")
        if (manifest.minSdk > sdkInt) throw Rejected("The module needs Android API ${manifest.minSdk}")
        if (manifest.versionCode <= 0) throw Rejected("The module has no version")
        if (manifest.files.isEmpty() || manifest.files.size > MAX_FILES) throw Rejected("The module lists no files")
        val paths = HashSet<String>()
        var total = 0L
        manifest.files.forEach { f ->
            checkPath(f.path, manifest.abi)
            if (!paths.add(f.path)) throw Rejected("${f.path} is listed twice")
            if (f.size < 0 || f.size > MAX_FILE) throw Rejected("${f.path} is too large")
            if (!f.sha256.matches(Regex("[0-9a-f]{64}"))) throw Rejected("${f.path} has no hash")
            total += f.size
        }
        if (total > MAX_TOTAL) throw Rejected("The module is too large")
        if (manifest.libraries.isEmpty()) throw Rejected("The module has no library")
        manifest.libraries.forEach { lib ->
            if (lib !in paths || !lib.startsWith("lib/${manifest.abi}/") || !lib.endsWith(".so")) {
                throw Rejected("$lib is not a library of the module")
            }
        }
        return Checked(manifest, manifestBytes, signatureText)
    }

    private fun checkPath(path: String, abi: String) {
        val ok = pathPattern.matches(path) && path.split('/').none { it == "." || it == ".." } &&
            (path.startsWith("lib/$abi/") || path.startsWith("assets/")) &&
            path != MANIFEST && path != SIGNATURE
        if (!ok) throw Rejected("$path is not a path a module may use")
    }

    /**
     * Unpacks the files of [checked] from [file] into [dir], each checked against its size and hash
     * as it is written, and libraries against the CPU they are for. [dir] must be empty.
     */
    fun extract(file: File, checked: Checked, dir: File) {
        val manifest = checked.manifest
        ZipFile(file).use { zip ->
            manifest.files.forEach { f ->
                val entry = zip.getEntry(f.path) ?: throw Rejected("${f.path} is missing")
                val target = File(dir, f.path)
                if (!target.canonicalPath.startsWith(dir.canonicalPath + File.separator)) throw Rejected("${f.path} leaves the module")
                target.parentFile?.mkdirs()
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                val head = ByteArray(20)
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(target).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (written < head.size) System.arraycopy(buffer, 0, head, written.toInt(), minOf(n.toLong(), head.size - written).toInt())
                            written += n
                            if (written > f.size) throw Rejected("${f.path} is larger than listed")
                            digest.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                        }
                        out.fd.sync()
                    }
                }
                if (written != f.size) throw Rejected("${f.path} has the wrong size")
                if (hex(digest.digest()) != f.sha256) throw Rejected("${f.path} was changed")
                if (f.path in manifest.libraries && !elfFits(head, manifest.abi)) throw Rejected("${f.path} is not built for ${manifest.abi}")
                target.setReadOnly()
            }
        }
    }

    /** Checks the unpacked files of [manifest] in [dir] again, before they are used. */
    fun recheck(dir: File, manifest: NativeModuleManifest) {
        val base = dir.canonicalFile
        manifest.files.forEach { f ->
            val target = File(dir, f.path)
            // A link (to a file outside, or swapped in) is not a file the module unpacked.
            if (target.canonicalFile != File(base, f.path)) throw Rejected("${f.path} is not the module's own file")
            if (!target.isFile || target.length() != f.size) throw Rejected("${f.path} is missing or changed")
            if (sha256(target) != f.sha256) throw Rejected("${f.path} was changed")
        }
    }

    fun sha256(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        hex(digest.digest())
    }

    /** An ELF shared object for [abi]: its class and machine. */
    fun elfFits(head: ByteArray, abi: String): Boolean {
        if (head.size < 20 || head[0] != 0x7f.toByte() || head[1] != 'E'.code.toByte() ||
            head[2] != 'L'.code.toByte() || head[3] != 'F'.code.toByte() || head[5] != 1.toByte()) return false
        val elfClass = head[4].toInt()
        val machine = (head[18].toInt() and 0xff) or ((head[19].toInt() and 0xff) shl 8)
        return when (abi) {
            "arm64-v8a" -> elfClass == 2 && machine == 183
            "x86_64" -> elfClass == 2 && machine == 62
            "armeabi-v7a" -> elfClass == 1 && machine == 40
            "x86" -> elfClass == 1 && machine == 3
            else -> false
        }
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val bytes = input.readNBytesCompat(limit + 1)
        if (bytes.size > limit) throw Rejected("A package file is too large")
        return bytes
    }

    private fun InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < max) {
            val n = read(buffer, 0, minOf(buffer.size, max - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
