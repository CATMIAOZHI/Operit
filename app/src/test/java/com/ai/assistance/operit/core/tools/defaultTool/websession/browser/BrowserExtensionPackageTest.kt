package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrowserExtensionPackageTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val id = "ddkjiahejlhfcafbddmgiahcphecmpfh"

    private fun problemOf(block: () -> Unit): BrowserExtensionProblem? =
        try {
            block()
            null
        } catch (e: BrowserExtensionException) {
            e.problem
        }

    private fun zip(vararg files: Pair<String, String>): ByteArray =
        ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                files.forEach { (name, text) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
            }
        }.toByteArray()

    private fun file(bytes: ByteArray): File = temp.newFile().apply { writeBytes(bytes) }

    private fun unpacked(vararg files: Pair<String, String>): File =
        File(temp.root, "ext-${System.nanoTime()}").also { unpackExtension(file(zip(*files)), it) }

    // ----- A CRX3 package as Chrome writes it -----

    private fun varint(value: Int): ByteArray =
        ByteArrayOutputStream().also {
            var left = value
            while (left >= 0x80) {
                it.write(left and 0x7f or 0x80)
                left = left ushr 7
            }
            it.write(left)
        }.toByteArray()

    private fun field(number: Int, bytes: ByteArray) = varint(number shl 3 or 2) + varint(bytes.size) + bytes

    private fun int(value: Int) = ByteArray(4) { (value ushr (8 * it)).toByte() }

    private fun rsaKey(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun crx(archive: ByteArray, own: KeyPair, signedId: ByteArray? = null): ByteArray {
        val crxId = signedId ?: MessageDigest.getInstance("SHA-256").digest(own.public.encoded).copyOf(16)
        val signed = field(1, crxId)
        val store = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        fun proof(number: Int, algorithm: String, keys: KeyPair): ByteArray {
            val signature = Signature.getInstance(algorithm).apply {
                initSign(keys.private)
                update("CRX3 SignedData\u0000".toByteArray())
                update(int(signed.size))
                update(signed)
                update(archive)
            }.sign()
            return field(number, field(1, keys.public.encoded) + field(2, signature))
        }
        val header = proof(2, "SHA256withRSA", own) + proof(3, "SHA256withECDSA", store) + field(10_000, signed)
        return "Cr24".toByteArray() + int(3) + int(header.size) + header + archive
    }

    @Test
    fun signedPackageGivesItsIdAndArchive() {
        val keys = rsaKey()
        val archive = zip("manifest.json" to "{}")
        val out = temp.newFile()
        val signer = openCrx(file(crx(archive, keys)), out)!!
        assertEquals(extensionIdOf(keys.public.encoded), signer.id)
        assertArrayEquals(keys.public.encoded, signer.publicKey)
        assertNull("a key of nobody's is no store", signer.store)
        assertArrayEquals(archive, out.readBytes())
    }

    @Test
    fun changedOrBorrowedPackageIsRefused() {
        val keys = rsaKey()
        val changed = crx(zip("manifest.json" to "{}"), keys).also { it[it.size - 1] = (it.last() + 1).toByte() }
        assertEquals(BrowserExtensionProblem.BAD_SIGNATURE, problemOf { openCrx(file(changed), temp.newFile()) })
        // Signed by one key while naming the ID of another.
        val borrowed = crx(zip("manifest.json" to "{}"), keys, signedId = ByteArray(16) { 7 })
        assertEquals(BrowserExtensionProblem.BAD_SIGNATURE, problemOf { openCrx(file(borrowed), temp.newFile()) })
        val cut = crx(zip("manifest.json" to "{}"), keys).copyOf(40)
        assertEquals(BrowserExtensionProblem.NOT_A_PACKAGE, problemOf { openCrx(file(cut), temp.newFile()) })
    }

    @Test
    fun plainZipHasNoSignerAndOtherFilesAreNoPackage() {
        assertNull(openCrx(file(zip("manifest.json" to "{}")), temp.newFile()))
        assertEquals(BrowserExtensionProblem.NOT_A_PACKAGE, problemOf { openCrx(file("<html></html>".toByteArray()), temp.newFile()) })
    }

    @Test
    fun unpacksTheFolderWithTheManifest() {
        val dir = unpacked(
            "ublock/manifest.json" to "{}",
            "ublock/js/a.js" to "1",
            "ublock/_metadata/verified_contents.json" to "x",
            "__MACOSX/ublock/manifest.json" to "x",
        )
        assertEquals(listOf("js/a.js", "manifest.json"), dir.walk().filter { it.isFile }.map { it.relativeTo(dir).invariantSeparatorsPath }.sorted().toList())
    }

    @Test
    fun refusesFilesOutsideTheExtensionAndTooMuch() {
        val target = File(temp.root, "in/target")
        assertEquals(
            BrowserExtensionProblem.NOT_A_PACKAGE,
            problemOf { unpackExtension(file(zip("manifest.json" to "{}", "../../escaped.txt" to "x")), target) },
        )
        assertFalse(File(temp.root, "escaped.txt").exists())
        assertEquals(
            BrowserExtensionProblem.TOO_LARGE,
            problemOf { unpackExtension(file(zip("manifest.json" to "{}", "big" to "x".repeat(2000))), File(temp.root, "big"), maxBytes = 1000) },
        )
        assertEquals(BrowserExtensionProblem.NOT_A_PACKAGE, problemOf { unpackExtension(file(zip("readme.txt" to "x")), File(temp.root, "none")) })
    }

    @Test
    fun adoptedExtensionKeepsItsStoreId() {
        val key = rsaKey().public.encoded
        val dir = unpacked("manifest.json" to """{"manifest_version":3,"name":"A","version":"1"}""")
        val adopted = adoptExtension(dir, CrxSigner(extensionIdOf(key), key, BrowserExtensionStore.CHROME), "158.0.1.1")
        assertEquals(extensionIdOf(key), adopted)
        // The engine derives the same ID from the key now in the manifest.
        val written = java.util.Base64.getDecoder().decode(JSONObject(File(dir, "manifest.json").readText()).getString("key"))
        assertEquals(adopted, extensionIdOf(written))
    }

    @Test
    fun unsignedZipsOfOneExtensionShareAnId() {
        val first = adoptExtension(unpacked("manifest.json" to """{"manifest_version":3,"name":"A","version":"1"}"""), null, "158")
        val second = adoptExtension(unpacked("manifest.json" to """{"manifest_version":3,"name":"A","version":"2"}"""), null, "158")
        val other = adoptExtension(unpacked("manifest.json" to """{"manifest_version":3,"name":"B","version":"1"}"""), null, "158")
        assertEquals(first, second)
        assertFalse(first == other)
    }

    @Test
    fun unsignedZipNeverTakesASignedExtensionsPlace() {
        val key = rsaKey().public.encoded
        val named = java.util.Base64.getEncoder().encodeToString(key)
        val manifest = """{"manifest_version":3,"name":"A","version":"1","key":"$named"}"""
        val zip = adoptExtension(unpacked("manifest.json" to manifest), null, "158")
        assertFalse(extensionIdOf(key) == zip)
        assertEquals("a newer zip of it is the same extension", zip, adoptExtension(unpacked("manifest.json" to manifest), null, "158"))
    }

    @Test
    fun stopsWhenAsked() {
        class Stopped : RuntimeException()
        val stop: () -> Unit = { throw Stopped() }
        assertThrows(Stopped::class.java) { openCrx(file(crx(zip("manifest.json" to "{}"), rsaKey())), temp.newFile(), stop) }
        assertThrows(Stopped::class.java) { unpackExtension(file(zip("manifest.json" to "{}")), File(temp.root, "stopped"), check = stop) }
    }

    @Test
    fun refusesWhatCannotOrMustNotRun() {
        fun adopt(manifest: String) = problemOf { adoptExtension(unpacked("manifest.json" to manifest), null, "158.0.8127.108") }
        assertEquals(BrowserExtensionProblem.UNSUPPORTED, adopt("""{"manifest_version":2,"name":"A"}"""))
        assertEquals(BrowserExtensionProblem.UNSUPPORTED, adopt("""{"manifest_version":3,"name":"A","theme":{}}"""))
        assertEquals(BrowserExtensionProblem.NEEDS_NEWER, adopt("""{"manifest_version":3,"name":"A","minimum_chrome_version":"159"}"""))
        assertNull(adopt("""{"manifest_version":3,"name":"A","minimum_chrome_version":"158.0.8127"}"""))
        assertEquals(BrowserExtensionProblem.CONTROLS_NETWORK, adopt("""{"manifest_version":3,"name":"A","permissions":["storage","proxy"]}"""))
        assertEquals(BrowserExtensionProblem.CONTROLS_NETWORK, adopt("""{"manifest_version":3,"name":"A","permissions":["privacy"]}"""))
        assertEquals(BrowserExtensionProblem.NOT_A_PACKAGE, adopt("no json"))
    }

    /** The engine of 0.24.0 knows no address of an extension's own. */
    @Test
    fun refusesOwnPagesWhereTheEngineLoadsNone() {
        fun adopt(fields: String, loadsPages: Boolean = false) = problemOf {
            adoptExtension(unpacked("manifest.json" to """{"manifest_version":3,"name":"A"$fields}"""), null, "158", loadsPages)
        }
        val worker = ""","background":{"service_worker":"background.js"}"""
        assertEquals(BrowserExtensionProblem.OWN_PAGES, adopt(worker))
        assertEquals(BrowserExtensionProblem.OWN_PAGES, adopt(""","action":{"default_popup":"popup.html"}"""))
        assertEquals(BrowserExtensionProblem.OWN_PAGES, adopt(""","options_ui":{"page":"options.html"}"""))
        assertNull(adopt(""","action":{},"content_scripts":[{"matches":["<all_urls>"],"js":["a.js"]}]"""))
        assertNull(adopt(worker, loadsPages = true))
    }

    @Test
    fun networkPermissionsCannotBeAskedForLater() {
        val dir = unpacked("manifest.json" to """{"manifest_version":3,"name":"A","optional_permissions":["privacy","bookmarks","proxy"]}""")
        adoptExtension(dir, null, "158")
        assertEquals("""["bookmarks"]""", JSONObject(File(dir, "manifest.json").readText()).getJSONArray("optional_permissions").toString())
    }

    @Test
    fun readsTextsInTheUsersLanguageAndWhatItMayDo() {
        val dir = unpacked(
            "manifest.json" to """{
                "manifest_version":3,"name":"__MSG_extName__","description":"__MSG_onlyEnglish__","version":"1.2",
                "default_locale":"en","icons":{"16":"a.png","128":"/img/b.png"},
                "action":{"default_popup":"popup.html"},"options_ui":{"page":"options.html"},
                "permissions":["storage","tabs","cookies"],
                "host_permissions":["https://*.example.com/*"],
                "content_scripts":[{"matches":["*://example.org/a/*","https://*.example.com/x"]}]}""",
            "_locales/en/messages.json" to """{"extname":{"message":"Cost $5"},"onlyEnglish":{"message":"English"}}""",
            "_locales/zh_CN/messages.json" to """{"extName":{"message":"扩展"}}""",
        )
        val chinese = readExtension(dir, id, extensionLanguages(Locale.SIMPLIFIED_CHINESE))
        assertEquals("扩展", chinese.name)
        assertEquals("English", chinese.description)
        assertEquals("Cost $5", readExtension(dir, id, extensionLanguages(Locale.FRANCE)).name)
        assertEquals(File(dir, "img/b.png").canonicalFile, chinese.icon)
        assertEquals("chrome-extension://$id/popup.html", chinese.popupUrl)
        assertEquals("chrome-extension://$id/options.html", chinese.optionsUrl)
        assertEquals(
            BrowserExtensionAccess(
                allSites = false,
                sites = listOf("example.com", "example.org"),
                powers = setOf(BrowserExtensionPower.SIGN_INS, BrowserExtensionPower.HISTORY),
            ),
            chinese.access,
        )
    }

    @Test
    fun permissionsWithoutWordsAreNamed() {
        val dir = unpacked(
            "manifest.json" to """{"manifest_version":3,"name":"A","permissions":["storage","bookmarks","clipboardWrite","tabCapture"]}""",
        )
        assertEquals(
            BrowserExtensionAccess(
                powers = setOf(BrowserExtensionPower.BOOKMARKS, BrowserExtensionPower.CLIPBOARD_WRITE),
                others = listOf("tabCapture"),
            ),
            readExtension(dir, id, emptyList()).access,
        )
    }

    @Test
    fun workOnTheCurrentPageIsSaid() {
        fun powers(manifest: String) = readExtension(unpacked("manifest.json" to manifest), id, emptyList()).access.powers
        assertEquals(
            setOf(BrowserExtensionPower.ACTIVE_PAGE),
            powers("""{"manifest_version":3,"name":"A","permissions":["activeTab","scripting"]}"""),
        )
        assertEquals(
            "said already",
            emptySet<BrowserExtensionPower>(),
            powers("""{"manifest_version":3,"name":"A","permissions":["activeTab"],"host_permissions":["<all_urls>"]}"""),
        )
    }

    @Test
    fun everySiteIsSaidAsSuch() {
        listOf("<all_urls>", "*://*/*", "https://*/*").forEach { pattern ->
            val dir = unpacked("manifest.json" to """{"manifest_version":3,"name":"A","host_permissions":["$pattern","https://a.com/*"]}""")
            assertEquals(BrowserExtensionAccess(allSites = true), readExtension(dir, id, emptyList()).access)
        }
    }

    @Test
    fun iconOutsideTheExtensionIsIgnored() {
        val dir = unpacked("manifest.json" to """{"manifest_version":3,"name":"A","icons":{"16":"../../x.png"}}""")
        assertNull(readExtension(dir, id, emptyList()).icon)
    }

    @Test
    fun findsTheExtensionOfAStoreAddress() {
        val chrome = BrowserExtensionLink(BrowserExtensionStore.CHROME, id)
        assertEquals(chrome, extensionOfStorePage("https://chromewebstore.google.com/detail/ublock-origin-lite/$id?hl=zh-CN"))
        assertEquals(chrome, extensionOfStorePage("https://chromewebstore.google.com/detail/$id"))
        assertEquals(chrome, extensionOfStorePage("https://chrome.google.com/webstore/detail/x/$id"))
        assertEquals(
            BrowserExtensionLink(BrowserExtensionStore.EDGE, id),
            extensionOfStorePage("https://microsoftedge.microsoft.com/addons/detail/ublock/$id"),
        )
        assertNull(extensionOfStorePage("https://chromewebstore.google.com/category/extensions"))
        assertNull(extensionOfStorePage("https://evil.example/?u=https://chromewebstore.google.com/detail/x/$id"))
        assertNull(extensionOfStorePage("https://chromewebstore.google.com/detail/x/${id}abc"))
        assertEquals(chrome, extensionOfText("看看这个 https://chromewebstore.google.com/detail/x/$id 很好用"))
        assertEquals(chrome, extensionOfText(" $id "))
        assertNull(extensionOfText("ublock"))
    }

    @Test
    fun comparesVersionsAndReadsTheStoresAnswer() {
        assertEquals(0, compareVersions("2026.1223.54", "2026.1223.54.0"))
        assertTrue(compareVersions("1.10", "1.9") > 0)
        assertTrue(compareVersions("1", "1.0.1") < 0)
        assertEquals("1.2.3", newestVersion("""<gupdate protocol="2.0"><app><updatecheck status="ok" version="1.2.3"/></app></gupdate>"""))
        assertEquals("1.2", newestVersion("""<updatecheck codebase="https://x/y.crx" size="1" version="1.2" status="ok"/>"""))
        assertNull(newestVersion("""<gupdate protocol="2.0"><app><updatecheck status="noupdate"/></app></gupdate>"""))
    }

    @Test
    fun tellsAnExtensionsDataFromASites() {
        assertTrue(isExtensionSite(id))
        assertTrue(isExtensionSite("chrome-extension://$id"))
        assertFalse(isExtensionSite("example.com"))
        assertFalse(isExtensionSite("https://example.com"))
    }
}
