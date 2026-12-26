package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipException
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/*
 * A browser extension's package before the engine gets it: which store it comes from, who signed
 * it, what is in it and what it may do. Nothing here touches the engine or the network.
 */

/** Why an extension could not be installed, listed or removed. */
internal enum class BrowserExtensionProblem {
    /** The store has no such extension for this browser. */
    NOT_FOUND,
    /** The network failed. */
    DOWNLOAD,
    /** The file could not be read or written. */
    FILES,
    /** Not a .crx or .zip with an extension in it. */
    NOT_A_PACKAGE,
    /** Changed after it was signed, or not the extension that was asked for. */
    BAD_SIGNATURE,
    TOO_LARGE,
    /** A theme, or an extension of the old kind (Manifest V2), which Chromium no longer runs. */
    UNSUPPORTED,
    /** Made for a newer Chromium. */
    NEEDS_NEWER,
    /** It could take the browser off Orbit's proxy. */
    CONTROLS_NETWORK,
    /** It has a script or page of its own, which this engine cannot load; see [BrowserEngine.loadsExtensionPages]. */
    OWN_PAGES,
    /** The engine refused it. */
    ENGINE,
}

internal class BrowserExtensionException(
    val problem: BrowserExtensionProblem,
    detail: String = problem.name,
    cause: Throwable? = null,
) : Exception(detail, cause)

private fun fail(problem: BrowserExtensionProblem, detail: String, cause: Throwable? = null): Nothing =
    throw BrowserExtensionException(problem, detail, cause)

/** The stores extensions come from; [signer] is the SHA-256 of the key each one signs its packages with. */
internal enum class BrowserExtensionStore(val id: String, val home: String, val signer: String) {
    CHROME(
        "chrome",
        "https://chromewebstore.google.com/",
        "61f7f2a6bfcf74cd0bc1fe2497cc9b04254c658f79f2145392867ea8366367cf",
    ),
    EDGE(
        "edge",
        "https://microsoftedge.microsoft.com/addons/",
        "675bd8eddd385020177ccfeda25103895799fe41eca5c94e61dc13df359da1dc",
    );

    fun packageUrl(extensionId: String, engineVersion: String): String =
        serviceUrl("redirect", engineVersion) + "&x=id%3D$extensionId%26installsource%3Dondemand%26uc"

    /** Answers with the newest version; see [newestVersion]. */
    fun updateUrl(extensionId: String, version: String, engineVersion: String): String =
        serviceUrl("updatecheck", engineVersion) + "&x=id%3D$extensionId%26v%3D$version%26uc"

    private fun serviceUrl(response: String, engineVersion: String): String =
        when (this) {
            CHROME -> "https://clients2.google.com/service/update2/crx"
            EDGE -> "https://edge.microsoft.com/extensionwebstorebase/v1/crx"
        } + "?response=$response&prodversion=$engineVersion&acceptformat=crx3"
}

internal data class BrowserExtensionLink(val store: BrowserExtensionStore, val id: String)

private val EXTENSION_ID = Regex("[a-p]{32}")
private val STORE_PAGE =
    Regex(
        "https://(?:(chromewebstore\\.google\\.com/detail|chrome\\.google\\.com/webstore/detail)|" +
            "microsoftedge\\.microsoft\\.com/addons/detail)/(?:[^/?#\\s]+/)?([a-p]{32})(?![^/?#\\s])",
        RegexOption.IGNORE_CASE,
    )

private fun MatchResult.toExtensionLink() =
    BrowserExtensionLink(
        if (groupValues[1].isEmpty()) BrowserExtensionStore.EDGE else BrowserExtensionStore.CHROME,
        groupValues[2].lowercase(Locale.ROOT),
    )

/** The extension the store page at [url] is about; null for any other page. */
internal fun extensionOfStorePage(url: String): BrowserExtensionLink? = STORE_PAGE.matchAt(url, 0)?.toExtensionLink()

/** The extension meant by what the user typed or pasted: a store address, also amid other words, or a bare ID. */
internal fun extensionOfText(text: String): BrowserExtensionLink? =
    STORE_PAGE.find(text)?.toExtensionLink()
        ?: text.trim().takeIf(EXTENSION_ID::matches)?.let { BrowserExtensionLink(BrowserExtensionStore.CHROME, it) }

/** Whether the engine names an extension's own storage by [site], rather than a website's. */
internal fun isExtensionSite(site: String): Boolean =
    site.startsWith("chrome-extension:", ignoreCase = true) || EXTENSION_ID.matches(site)

private val UPDATE_VERSION = Regex("<updatecheck\\b[^>]*\\sversion=\"([0-9.]+)\"")

/** The version a store's answer to [BrowserExtensionStore.updateUrl] names; null when there is no newer one. */
internal fun newestVersion(answer: String): String? = UPDATE_VERSION.find(answer)?.groupValues?.get(1)

/** Compares dotted version numbers; missing parts count as 0, so "1.2" and "1.2.0" are the same. */
internal fun compareVersions(a: String, b: String): Int {
    val left = a.split('.')
    val right = b.split('.')
    for (index in 0 until maxOf(left.size, right.size)) {
        val order = (left.getOrNull(index)?.toLongOrNull() ?: 0L).compareTo(right.getOrNull(index)?.toLongOrNull() ?: 0L)
        if (order != 0) return order
    }
    return 0
}

// ----- The signed package (CRX3) -----

private const val MAX_CRX_HEADER = 1 shl 20
private const val MAX_CRX_PROOFS = 8
private val CRX_MAGIC = "Cr24".toByteArray(Charsets.US_ASCII)
private val CRX_SIGNED_CONTEXT = "CRX3 SignedData\u0000".toByteArray(Charsets.US_ASCII)

/** Who signed a package: the extension's own key, which its ID comes from, and the store that published it, if known. */
internal class CrxSigner(val id: String, val publicKey: ByteArray, val store: BrowserExtensionStore?)

private class CrxProof(val key: ByteArray, val signature: ByteArray, val rsa: Boolean)

private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** Chrome writes an ID's 16 bytes as hex with the digits a to p. */
private fun ByteArray.toExtensionId(): String = toHex().map { 'a' + Character.digit(it, 16) }.joinToString("")

internal fun extensionIdOf(publicKey: ByteArray): String = sha256(publicKey).copyOf(16).toExtensionId()

private fun littleEndian(value: Int): ByteArray = ByteArray(4) { (value ushr (8 * it)).toByte() }

private fun DataInputStream.readLittleEndian(): Int = Integer.reverseBytes(readInt())

/** The length-delimited fields of a protocol buffer message, which is all a CRX header has. */
private fun protoFields(message: ByteArray): List<Pair<Int, ByteArray>> {
    val fields = ArrayList<Pair<Int, ByteArray>>()
    var at = 0
    fun varint(): Long {
        var value = 0L
        var shift = 0
        while (true) {
            if (at >= message.size || shift > 63) fail(BrowserExtensionProblem.BAD_SIGNATURE, "broken package header")
            val byte = message[at++].toInt()
            value = value or ((byte and 0x7f).toLong() shl shift)
            if (byte and 0x80 == 0) return value
            shift += 7
        }
    }
    while (at < message.size) {
        val tag = varint()
        val length = when ((tag and 7).toInt()) {
            0 -> { varint(); continue }
            1 -> 8L
            2 -> varint()
            5 -> 4L
            else -> -1L
        }
        if (length < 0 || length > message.size - at) fail(BrowserExtensionProblem.BAD_SIGNATURE, "broken package header")
        if ((tag and 7).toInt() == 2) fields += (tag ushr 3).toInt() to message.copyOfRange(at, at + length.toInt())
        at += length.toInt()
    }
    return fields
}

/**
 * Checks every signature of the CRX3 package [source] and writes the zip inside it to [archive].
 * Null for a plain zip, which nobody signed; [archive] is then left alone. [check] is called all
 * along and may throw to stop it.
 */
internal fun openCrx(source: File, archive: File, check: () -> Unit = {}): CrxSigner? {
    try {
        return DataInputStream(source.inputStream().buffered(64 * 1024)).use { input ->
            val magic = ByteArray(4).also(input::readFully)
            if (magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte()) return null
            if (!magic.contentEquals(CRX_MAGIC) || input.readLittleEndian() != 3) {
                fail(BrowserExtensionProblem.NOT_A_PACKAGE, "neither a CRX3 package nor a zip")
            }
            val size = input.readLittleEndian()
            if (size !in 1..MAX_CRX_HEADER) fail(BrowserExtensionProblem.NOT_A_PACKAGE, "broken package header")
            val header = protoFields(ByteArray(size).also(input::readFully))
            val signed = header.firstOrNull { it.first == 10_000 }?.second
                ?: fail(BrowserExtensionProblem.BAD_SIGNATURE, "nothing signed")
            val id = protoFields(signed).firstOrNull { it.first == 1 }?.second?.takeIf { it.size == 16 }
                ?: fail(BrowserExtensionProblem.BAD_SIGNATURE, "no ID")
            val proofs = header.filter { it.first == 2 || it.first == 3 }.map { (field, bytes) ->
                val parts = protoFields(bytes).toMap()
                CrxProof(
                    parts[1] ?: fail(BrowserExtensionProblem.BAD_SIGNATURE, "a signature without its key"),
                    parts[2] ?: fail(BrowserExtensionProblem.BAD_SIGNATURE, "a key without its signature"),
                    rsa = field == 2,
                )
            }
            // The ID stands for a key: that key must be among the signers.
            val own = proofs.firstOrNull { sha256(it.key).copyOf(16).contentEquals(id) }
            if (own == null || proofs.size > MAX_CRX_PROOFS) fail(BrowserExtensionProblem.BAD_SIGNATURE, "not signed by its own key")
            val checks = proofs.map { proof ->
                Signature.getInstance(if (proof.rsa) "SHA256withRSA" else "SHA256withECDSA").apply {
                    initVerify(KeyFactory.getInstance(if (proof.rsa) "RSA" else "EC").generatePublic(X509EncodedKeySpec(proof.key)))
                    update(CRX_SIGNED_CONTEXT)
                    update(littleEndian(signed.size))
                    update(signed)
                }
            }
            archive.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check()
                    checks.forEach { it.update(buffer, 0, count) }
                    out.write(buffer, 0, count)
                }
            }
            if (!checks.zip(proofs).all { (signature, proof) -> signature.verify(proof.signature) }) {
                fail(BrowserExtensionProblem.BAD_SIGNATURE, "the package was changed after it was signed")
            }
            val signers = proofs.map { sha256(it.key).toHex() }
            CrxSigner(id.toExtensionId(), own.key, BrowserExtensionStore.entries.firstOrNull { it.signer in signers })
        }
    } catch (e: EOFException) {
        fail(BrowserExtensionProblem.NOT_A_PACKAGE, "the package ends too early", e)
    } catch (e: GeneralSecurityException) {
        fail(BrowserExtensionProblem.BAD_SIGNATURE, "a signature could not be checked: ${e.message}", e)
    }
}

// ----- Its files -----

private const val MANIFEST = "manifest.json"
private const val MAX_FILES = 20_000
private const val MAX_UNPACKED_BYTES = 500L shl 20
private const val MAX_TEXT_BYTES = 4L shl 20

/** The store's own checksums and what desktop systems leave in a zip: Chromium takes no unpacked extension with them. */
private fun isLeftOut(path: String): Boolean =
    path.startsWith("_metadata/") || path.startsWith("__MACOSX/") || path.startsWith(".git/") || path.substringAfterLast('/') == ".DS_Store"

/**
 * Writes the extension in the zip [archive] to the new folder [target]. The extension may be the
 * whole zip or its one folder with a manifest, as projects publish them. [check] is called all
 * along and may throw to stop it.
 */
internal fun unpackExtension(archive: File, target: File, maxBytes: Long = MAX_UNPACKED_BYTES, check: () -> Unit = {}) {
    try {
        ZipFile(archive).use { zip ->
            if (zip.size() > MAX_FILES) fail(BrowserExtensionProblem.TOO_LARGE, "${zip.size()} files")
            val files = zip.entries().asSequence().filterNot { it.isDirectory }.toList()
            val manifest = files.map { it.name }.filter { it == MANIFEST || it.endsWith("/$MANIFEST") }.minByOrNull { name -> name.count { it == '/' } }
            val root = manifest?.removeSuffix(MANIFEST)?.takeIf { folder -> folder.count { it == '/' } <= 1 }
                ?: fail(BrowserExtensionProblem.NOT_A_PACKAGE, "no manifest")
            target.mkdirs()
            val home = target.canonicalFile
            var total = 0L
            val buffer = ByteArray(64 * 1024)
            for (entry in files) {
                if (!entry.name.startsWith(root)) continue
                check()
                val path = entry.name.removePrefix(root)
                if (isLeftOut(path)) continue
                val file = File(home, path).canonicalFile
                if ('\\' in path || !file.toPath().startsWith(home.toPath()) || file == home) {
                    fail(BrowserExtensionProblem.NOT_A_PACKAGE, "a file outside the extension")
                }
                file.parentFile?.mkdirs()
                zip.getInputStream(entry).use { input ->
                    file.outputStream().use { out ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            check()
                            total += count
                            if (total > maxBytes) fail(BrowserExtensionProblem.TOO_LARGE, "more than $maxBytes bytes")
                            out.write(buffer, 0, count)
                        }
                    }
                }
            }
        }
    } catch (e: ZipException) {
        fail(BrowserExtensionProblem.NOT_A_PACKAGE, "the zip could not be read: ${e.message}", e)
    }
}

private fun readJson(file: File): JSONObject {
    if (file.length() > MAX_TEXT_BYTES) throw IOException("${file.name} is too long")
    return JSONObject(file.readText().removePrefix("\uFEFF"))
}

private fun JSONArray?.texts(): List<String> = if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) as? String }

/** With one of these an extension sets the browser's proxy or how calls find their way, over Orbit's own setting. */
private val NETWORK_PERMISSIONS = setOf("proxy", "privacy")

/** Whether [manifest] names a background script, popup or settings page: the engine opens these by the extension's own address. */
private fun namesOwnPage(manifest: JSONObject): Boolean =
    listOf(
        manifest.optJSONObject("background")?.optString("service_worker"),
        manifest.optJSONObject("action")?.optString("default_popup"),
        manifest.optJSONObject("options_ui")?.optString("page"),
        manifest.optString("options_page"),
        manifest.optString("devtools_page"),
    ).any { !it.isNullOrEmpty() }

/**
 * Checks that the extension unpacked in [dir] can run here and gives it the ID it has in its store
 * (an unpacked extension otherwise gets one from its folder). Returns the ID. The manifest is
 * written out again, so the engine reads just what was checked here. [loadsPages]: see
 * [BrowserEngine.loadsExtensionPages].
 */
internal fun adoptExtension(dir: File, signer: CrxSigner?, engineVersion: String, loadsPages: Boolean = true): String {
    val file = File(dir, MANIFEST)
    val manifest = try {
        readJson(file)
    } catch (e: JSONException) {
        fail(BrowserExtensionProblem.NOT_A_PACKAGE, "the manifest is no JSON: ${e.message}", e)
    }
    if (manifest.optInt("manifest_version") != 3 || manifest.has("theme")) {
        fail(BrowserExtensionProblem.UNSUPPORTED, "manifest_version ${manifest.opt("manifest_version")}")
    }
    val oldest = manifest.optString("minimum_chrome_version")
    if (oldest.isNotBlank() && compareVersions(oldest, engineVersion) > 0) fail(BrowserExtensionProblem.NEEDS_NEWER, "needs $oldest")
    val permissions = manifest.optJSONArray("permissions").texts()
    if (permissions.any { it in NETWORK_PERMISSIONS }) {
        fail(BrowserExtensionProblem.CONTROLS_NETWORK, "asks for ${permissions.filter { it in NETWORK_PERMISSIONS }}")
    }
    if (!loadsPages && namesOwnPage(manifest)) fail(BrowserExtensionProblem.OWN_PAGES, "this engine loads no script or page of an extension's own")
    // One it may only ask for later goes, so it is never granted.
    manifest.optJSONArray("optional_permissions")?.let { optional ->
        val kept = (0 until optional.length()).map { optional.get(it) }.filterNot { it in NETWORK_PERMISSIONS }
        manifest.put("optional_permissions", JSONArray(kept))
    }
    // Nobody vouches for the key a plain zip names, so it gets an ID of Orbit's own: it never takes
    // the place, or the data, of a signed extension. The same zip in a newer version gets the same one.
    val key = signer?.publicKey
        ?: sha256("orbit-extension:${manifest.optString("key").ifBlank { ExtensionTexts(dir, manifest, emptyList()).of("name") }}".toByteArray())
    manifest.put("key", Base64.getEncoder().encodeToString(key))
    file.writeText(manifest.toString())
    return extensionIdOf(key)
}

// ----- What it says about itself -----

/** What an extension may do besides changing pages, in the words the user is asked with. */
internal enum class BrowserExtensionPower {
    ACTIVE_PAGE, BLOCKING, SIGN_INS, HISTORY, BOOKMARKS, DOWNLOADS, CLIPBOARD, CLIPBOARD_WRITE, NOTIFICATIONS, LOCATION, EXTENSIONS, CONTROL
}

private val POWERS = mapOf(
    "activeTab" to BrowserExtensionPower.ACTIVE_PAGE,
    "declarativeNetRequest" to BrowserExtensionPower.BLOCKING,
    "declarativeNetRequestWithHostAccess" to BrowserExtensionPower.BLOCKING,
    "cookies" to BrowserExtensionPower.SIGN_INS,
    "tabs" to BrowserExtensionPower.HISTORY,
    "webNavigation" to BrowserExtensionPower.HISTORY,
    "history" to BrowserExtensionPower.HISTORY,
    "topSites" to BrowserExtensionPower.HISTORY,
    "bookmarks" to BrowserExtensionPower.BOOKMARKS,
    "downloads" to BrowserExtensionPower.DOWNLOADS,
    "clipboardRead" to BrowserExtensionPower.CLIPBOARD,
    "clipboardWrite" to BrowserExtensionPower.CLIPBOARD_WRITE,
    "notifications" to BrowserExtensionPower.NOTIFICATIONS,
    "geolocation" to BrowserExtensionPower.LOCATION,
    "management" to BrowserExtensionPower.EXTENSIONS,
    "debugger" to BrowserExtensionPower.CONTROL,
)

/**
 * What needs no word: the extension's own storage, buttons and timers, and tools that only reach
 * the pages it is said to read and change anyway.
 */
private val PLAIN_PERMISSIONS = setOf(
    "alarms", "background", "commands", "contextMenus", "declarativeContent", "offscreen", "scripting", "sidePanel",
    "storage", "unlimitedStorage", "webRequest", "webRequestAuthProvider", "webRequestBlocking",
)

/** Which pages an extension reads and changes, and its other [powers]. */
internal data class BrowserExtensionAccess(
    val allSites: Boolean = false,
    val sites: List<String> = emptyList(),
    val powers: Set<BrowserExtensionPower> = emptySet(),
    /** Permissions there are no words for, by Chromium's name. */
    val others: List<String> = emptyList(),
)

internal data class BrowserExtensionAbout(
    val name: String,
    val version: String,
    val description: String = "",
    val icon: File? = null,
    /** Its settings, and what its button in a computer's browser opens; as addresses for a tab. */
    val optionsUrl: String? = null,
    val popupUrl: String? = null,
    val access: BrowserExtensionAccess = BrowserExtensionAccess(),
)

/** The manifest's texts, in the first language of [languages] the extension has, else its default one. */
private class ExtensionTexts(private val dir: File, private val manifest: JSONObject, private val languages: List<String>) {
    private val messages: List<Map<String, String>> by lazy {
        val folders = File(dir, "_locales").list().orEmpty().associateBy { it.lowercase(Locale.ROOT) }
        (languages + manifest.optString("default_locale") + "en").distinct()
            .mapNotNull { folders[it.replace('-', '_').lowercase(Locale.ROOT)] }
            .mapNotNull { folder ->
                runCatching {
                    val json = readJson(File(dir, "_locales/$folder/messages.json"))
                    json.keys().asSequence().associate { it.lowercase(Locale.ROOT) to json.optJSONObject(it)?.optString("message").orEmpty() }
                }.getOrNull()
            }
    }

    fun of(field: String): String =
        MESSAGE.replace(manifest.optString(field)) { match ->
            val key = match.groupValues[1].lowercase(Locale.ROOT)
            messages.firstNotNullOfOrNull { it[key]?.takeIf(String::isNotBlank) }.orEmpty()
        }.trim()

    private companion object {
        val MESSAGE = Regex("__MSG_([A-Za-z0-9_@]+)__")
    }
}

/** The names Chrome keeps [locale]'s texts under, closest first. */
internal fun extensionLanguages(locale: Locale): List<String> =
    buildList {
        if (locale.country.isNotEmpty()) add("${locale.language}_${locale.country}")
        if (locale.language == "zh") add(if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) "zh_TW" else "zh_CN")
        add(locale.language)
    }.distinct()

/** The host a match pattern is about, without its wildcard; "*" for all, null when it is about no website. */
private fun hostOfPattern(pattern: String): String? {
    if (pattern == "<all_urls>") return "*"
    val scheme = pattern.substringBefore("://", "")
    if (scheme !in setOf("*", "http", "https")) return null
    return pattern.substringAfter("://").substringBefore('/').removePrefix("*.").ifEmpty { null }
}

/** What the extension [id] unpacked in [dir] says about itself. */
internal fun readExtension(dir: File, id: String, languages: List<String>): BrowserExtensionAbout {
    val manifest = readJson(File(dir, MANIFEST))
    val texts = ExtensionTexts(dir, manifest, languages)
    val icons = manifest.optJSONObject("icons")
    val icon = icons?.keys()?.asSequence()?.mapNotNull { key -> key.toIntOrNull()?.let { it to icons.optString(key) } }
        ?.filter { it.first <= 256 }?.maxByOrNull { it.first }?.second
    fun page(path: String?): String? =
        path?.trimStart('/')?.takeIf { it.isNotBlank() && "://" !in it }?.let { "chrome-extension://$id/$it" }
    val hosts = buildList {
        addAll(manifest.optJSONArray("host_permissions").texts())
        val scripts = manifest.optJSONArray("content_scripts")
        for (index in 0 until (scripts?.length() ?: 0)) addAll(scripts?.optJSONObject(index)?.optJSONArray("matches").texts())
    }.mapNotNull(::hostOfPattern).distinct()
    val permissions = manifest.optJSONArray("permissions").texts()
    return BrowserExtensionAbout(
        name = texts.of("name").ifBlank { id },
        version = manifest.optString("version"),
        description = texts.of("description"),
        icon = icon?.let { File(dir, it.trimStart('/')).canonicalFile }?.takeIf { it.toPath().startsWith(dir.canonicalFile.toPath()) },
        optionsUrl = page(manifest.optJSONObject("options_ui")?.optString("page")?.ifBlank { null } ?: manifest.optString("options_page")),
        popupUrl = page(manifest.optJSONObject("action")?.optString("default_popup")),
        access = BrowserExtensionAccess(
            allSites = "*" in hosts,
            sites = if ("*" in hosts) emptyList() else hosts,
            powers = permissions.mapNotNullTo(sortedSetOf()) { POWERS[it] }
                // Said already when it may change every page.
                .apply { if ("*" in hosts) remove(BrowserExtensionPower.ACTIVE_PAGE) },
            others = permissions.filterNot { it in POWERS || it in PLAIN_PERMISSIONS }.distinct(),
        ),
    )
}
