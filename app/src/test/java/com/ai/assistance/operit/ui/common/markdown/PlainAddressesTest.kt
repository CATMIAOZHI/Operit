package com.ai.assistance.operit.ui.common.markdown

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Which words of a message can be tapped as a web address or a path of this phone. */
class PlainAddressesTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var paths: LocalFilePaths

    @Before fun files() {
        val orbit = temp.newFolder("orbit")
        val terminal = temp.newFolder("ubuntu")
        File(orbit, "files/周 报（1）.md").apply { parentFile!!.mkdirs(); writeText("x") }
        File(orbit, "files/report.md").writeText("x")
        File(terminal, "root/out.py").apply { parentFile!!.mkdirs(); writeText("x") }
        File(terminal, "root/a b.py").writeText("x")
        paths = LocalFilePaths("com.test.app", terminal, orbit)
    }

    /** The addresses in [text], where `code` stands for inline code. */
    private fun found(text: String): List<String> {
        val codes = ArrayList<IntRange>()
        val plain = StringBuilder()
        text.split('`').forEachIndexed { index, part ->
            if (index % 2 == 1) codes += plain.length until plain.length + part.length
            plain.append(part)
        }
        return PlainAddresses.find(plain.toString(), codes, FileLooks(paths)).map { it.address }
    }

    @Test fun pathsOfThePhoneAreFoundByTheirLook() {
        assertEquals(listOf("/sdcard/Download/报告.pdf"), found("保存到/sdcard/Download/报告.pdf，请查看。"))
        assertEquals(listOf("/sdcard/Download/报告.pdf"), found("在 /sdcard/Download/报告.pdf了"))
        assertEquals(listOf("/storage/emulated/0/a(1).txt"), found("(/storage/emulated/0/a(1).txt)."))
        assertEquals(listOf("/data/user/0/com.test.app/files/a.kt"), found("路径:/data/user/0/com.test.app/files/a.kt:12:3"))
        assertEquals(listOf("/sdcard/v1.2版本/a"), found("/sdcard/v1.2版本/a"))
        assertEquals(listOf("file:///sdcard/a.txt"), found("file:///sdcard/a.txt"))
        // Another app's folder cannot be read.
        assertEquals(emptyList<String>(), found("/data/data/com.other/files/a"))
    }

    @Test fun otherPathsCountOnlyWhenTheFileIsThere() {
        assertEquals(listOf("files/report.md", "/root/out.py"), found("写好了 files/report.md，脚本是 /root/out.py。"))
        assertEquals(emptyList<String>(), found("files/none.md /root/none.py /home/me/x server:/root/out.py /api/files/report.md"))
        assertEquals(emptyList<String>(), PlainAddresses.find("files/report.md", emptyList(), FileLooks(paths.copy(orbitFolder = null))).map { it.address })
    }

    @Test fun inlineCodeStandsApartFromTheWordsAround() {
        assertEquals(listOf("/sdcard/Download/"), found("放在`/sdcard/Download/`里"))
        // A name with blanks and brackets, whole when the file is there.
        assertEquals(listOf("files/周 报（1）.md"), found("见 `files/周 报（1）.md` 吧"))
        assertEquals(listOf("/sdcard/a.txt"), found("`/sdcard/a.txt | wc`"))
    }

    @Test fun webAddressesAreFoundWhole() {
        assertEquals(listOf("https://a.test/Foo_(bar)?q=1"), found("见 https://a.test/Foo_(bar)?q=1。"))
        assertEquals(listOf("https://a.test"), found("网址:https://a.test是官网"))
        assertEquals(listOf("https://a.test/sdcard/x"), found("https://a.test/sdcard/x"))
    }

    @Test fun aBlockThatIsOnlyAnAddressCanOpenIt() {
        assertEquals("/sdcard/a.txt", PlainAddresses.only("/sdcard/a.txt\n", paths))
        assertEquals("files/周 报（1）.md", PlainAddresses.only("files/周 报（1）.md", paths))
        assertEquals(null, PlainAddresses.only("cat /sdcard/a.txt", paths))
        assertEquals(null, PlainAddresses.only("/sdcard/a.txt\n/sdcard/b.txt", paths))
        assertEquals("file:///root/a b.py", PlainAddresses.only("file:///root/a b.py", paths))
    }

    @Test fun aLinkCanLeadToAPath() {
        assertTrue(paths.isPath("/sdcard/a.txt") && paths.isPath("files/a.md") && paths.isPath("file:///sdcard/a"))
        assertFalse(paths.isPath("https://a.test/files/") || paths.isPath("//a.test/x") || paths.isPath("mailto:a@a.test"))
        // A site's own page, or a place in the document.
        assertFalse(paths.isPath("/docs") || paths.isPath("/foo/bar") || paths.isPath("#files/"))
        assertEquals(File(paths.orbitFolder, "files/report.md"), paths.find("files/report.md"))
        assertEquals(File(paths.terminalRoot, "/root/out.py"), paths.find("/root/out.py"))
    }

    @Test fun aShortPathStaysInTheOrbitsFolder() {
        File(paths.orbitFolder!!.parentFile, "other.md").writeText("x")
        assertEquals(null, paths.find("files/../../other.md"))
        assertEquals(null, paths.find("/root/../../other.md"))
        assertEquals(File(paths.orbitFolder, "files/report.md"), paths.find("files/../files/report.md"))
    }
}
