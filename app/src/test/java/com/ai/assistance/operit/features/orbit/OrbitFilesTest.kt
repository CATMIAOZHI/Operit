package com.ai.assistance.operit.features.orbit

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OrbitFilesTest {
    @get:Rule val folder = TemporaryFolder()
    private fun store() = OrbitFiles(folder.newFolder("orbit"))

    @Test fun pathsOutsideOrbitsFilesAreRefused() {
        listOf("../x.md", "memory/../../x.md", "/etc/passwd", "memory\\..\\x.md", ".trash/1/payload", "memory/people/.hidden.md")
            .forEach { bad -> assertTrue(bad, runCatching { store().fileFor(bad) }.isFailure) }
        assertFalse(OrbitFiles.allowed("memory.md"))
        assertTrue(OrbitFiles.allowed("memory/people/Alex.md"))
        assertTrue(OrbitFiles.allowed("memory/2026-10-17.md"))
        assertTrue(OrbitFiles.allowed("files/a/b/c/report.pdf"))
        assertFalse(OrbitFiles.allowed("files/a/b/c/d/report.pdf"))
    }

    @Test fun hookScriptsInBothLanguagesCanBeWrittenAndEdited() = runBlocking {
        // orbit_task writes a WATCH hook as files/hooks/<name>.sh or .py, in a folder that may not exist yet.
        val files = store()
        files.write("files/hooks/watch-1234abcd.py", "silent(\"probe\", {})")
        files.write("files/hooks/watch-1234abcd.sh", "silent probe '{}'")
        assertEquals("silent(\"probe\", {})", files.read("files/hooks/watch-1234abcd.py"))
        assertEquals("silent probe '{}'", files.read("files/hooks/watch-1234abcd.sh"))
        // Editing a hook goes through the same check.
        files.writeIfUnchanged("files/hooks/watch-1234abcd.py", "silent(\"probe\", {})", "wake(\"probe\", {})")
        assertEquals("wake(\"probe\", {})", files.read("files/hooks/watch-1234abcd.py"))
        assertTrue(runCatching { files.write("files/hooks/run.exe", "x") }.isFailure)
    }

    @Test fun theLessonsBookStaysWithinWhatEveryChatCarries() = runBlocking {
        val files = store()
        val cap = OrbitFiles.MAX_LESSONS_PROMPT
        files.write("LESSONS.md", "- a\n".repeat(cap / 4))
        assertTrue(runCatching { files.append("LESSONS.md", "- one more lesson") }.isFailure)
        assertTrue(runCatching { files.write("LESSONS.md", "x".repeat(cap + 1)) }.isFailure)
        // A book written before the limit may only shrink toward it.
        val old = "- " + "o".repeat(cap + 500)
        java.io.File(folder.root, "orbit/LESSONS.md").writeText(old)
        files.writeIfUnchanged("LESSONS.md", old, old.dropLast(100))
        assertTrue(runCatching { files.writeIfUnchanged("LESSONS.md", old.dropLast(100), old.dropLast(100) + "more") }.isFailure)
    }

    @Test fun writeFileReplacesTheLessonsBookOnlyWhileItHoldsNoLessons() = runBlocking {
        val root = folder.newFolder("orbit")
        val files = OrbitFiles(root)
        val book = java.io.File(root, "LESSONS.md")
        // What the file tools do: write_file passes no read text, edit_file the text it read.
        suspend fun write(text: String, append: Boolean = false, asRead: OrbitFiles.AsRead? = null) =
            files.checkedToolWrite("LESSONS.md", text, append, asRead, refused = { false }) {
                if (append) book.appendText(text) else book.writeText(text)
                true
            }
        // Missing, empty, or still the app's template (either language): written whole.
        assertTrue(write("- first"))
        book.writeText("")
        assertTrue(write("- first"))
        book.writeText("# Lessons\n\nConventions and lessons you picked up while working, for your future self.\n\n## Conventions\n\n## Lessons\n")
        assertTrue(write("- first"))
        // Lessons written as headings are lessons too: not replaced, only added to or edited.
        val held = "# 经验\n## 改代码前先检查分支\n"
        book.writeText(held)
        assertFalse(write("- new"))
        assertEquals(held, book.readText())
        assertTrue(write("\n- new", append = true))
        assertTrue(write("# 经验\n## 改代码前先检查分支\n- new\n", asRead = OrbitFiles.AsRead(book.readText())))
    }

    @Test fun lessonsGoIntoThePromptOnceThereIsOneAndAnOldLongBookIsCutAtALine() {
        assertNull(OrbitFiles.lessonsForPrompt("# 经验本\n\n做事时攒下的约定和教训，写给以后的自己。\n\n## 约定\n\n## 教训\n", false))
        assertEquals("# Lessons\n\n- ask first", OrbitFiles.lessonsForPrompt("# Lessons\n\n- ask first\n", true))
        val long = (1..800).joinToString("\n") { "- lesson number $it" }
        val shown = OrbitFiles.lessonsForPrompt(long, true)!!
        assertTrue(shown.contains("- lesson number 1\n"))
        assertFalse(shown.contains("- lesson number 800"))
        assertTrue(shown.contains("LESSONS.md is over"))
        assertTrue(shown.substringBefore("\n\n(").lines().all { it.startsWith("- lesson number ") })
        // A first line longer than the limit is cut where it reaches it, never dropped.
        val oneLine = OrbitFiles.lessonsForPrompt("- " + "x".repeat(OrbitFiles.MAX_LESSONS_PROMPT * 2), true)!!
        assertEquals(OrbitFiles.MAX_LESSONS_PROMPT, oneLine.substringBefore("\n\n(").length)
        // A whole line ending just at the limit with CRLF is kept.
        val crlf = "- " + "y".repeat(OrbitFiles.MAX_LESSONS_PROMPT - 2) + "\r\n- next"
        assertTrue(OrbitFiles.lessonsForPrompt(crlf, true)!!.startsWith("- " + "y".repeat(OrbitFiles.MAX_LESSONS_PROMPT - 2) + "\n\n("))
        // The limit counts the file as stored: a lesson past 8000 characters of blank lines is not carried.
        val padded = OrbitFiles.lessonsForPrompt("\n".repeat(9000) + "- late lesson", true)!!
        assertFalse(padded.contains("late lesson"))
        assertTrue(padded.startsWith("(LESSONS.md is over"))
    }

    @Test fun aBookPaddedPastWhatIsReadStillSaysItIsCut() = runBlocking {
        val files = store()
        java.io.File(folder.root, "orbit/LESSONS.md").writeText("- ask first\n" + " ".repeat(OrbitFiles.MAX_LESSONS_PROMPT * 2) + "\n- then act")
        val shown = OrbitFiles.lessonsForPrompt(files.lessonsHead(), true)!!
        assertTrue(shown.startsWith("- ask first\n"))
        assertTrue(shown.contains("LESSONS.md is over"))
    }

    @Test fun aHugeOldLessonsBookIsStillCarriedFromItsStart() = runBlocking {
        val files = store()
        val huge = (1..120_000).joinToString("\n") { "- lesson number $it" }
        java.io.File(folder.root, "orbit/LESSONS.md").writeText(huge)
        val shown = OrbitFiles.lessonsForPrompt(files.lessonsHead(), true)!!
        assertTrue(shown.startsWith("- lesson number 1\n"))
        assertTrue(shown.contains("LESSONS.md is over"))
    }

    @Test fun anOldTimezonesFileGoesWhenEmptyAndMovesToFilesWhenWritten() = runBlocking {
        val root = folder.newFolder("orbit")
        val old = java.io.File(root, "timezones.yaml")
        old.writeText("# 用户所在的时区，以及常联系的人的时区\nhome: \nothers: []\n")
        OrbitFiles(root).ensureTemplates()
        assertFalse(old.exists())
        assertFalse(java.io.File(root, "files/timezones.yaml").exists())
        // Something written is kept in files/, never over a file already there.
        java.io.File(root, "files").mkdirs()
        java.io.File(root, "files/timezones.yaml").writeText("mine")
        old.writeText("home: Asia/Shanghai\n")
        OrbitFiles(root).ensureTemplates()
        assertFalse(old.exists())
        assertEquals("mine", java.io.File(root, "files/timezones.yaml").readText())
        assertEquals("home: Asia/Shanghai\n", java.io.File(root, "files/timezones-2.yaml").readText())
    }

    @Test fun devicesGoIntoThePromptOnceOneIsWrittenAndStayWithinTheirSize() = runBlocking {
        val root = folder.newFolder("orbit")
        val files = OrbitFiles(root)
        files.ensureTemplates()
        assertNull(OrbitFiles.devicesForPrompt(files.devicesHead(), false))
        // The old template, from before devices were carried, says nothing either.
        val book = java.io.File(root, "DEVICES.md")
        book.writeText("# 设备\n\n你能连上的设备（比如用户 Tailscale 组网里的电脑、NAS）：名字、地址、用途和连接方式。不要写密码。\n")
        assertNull(OrbitFiles.devicesForPrompt(files.devicesHead(), false))
        book.writeText("# 设备\n\n- 书房电脑：192.168.1.5，ssh cat@ 端口 22\n")
        assertEquals("# 设备\n\n- 书房电脑：192.168.1.5，ssh cat@ 端口 22", OrbitFiles.devicesForPrompt(files.devicesHead(), false))
        // A device written as a heading is a device too.
        assertEquals("# Devices\n\n## NAS 192.168.1.5", OrbitFiles.devicesForPrompt("# Devices\n\n## NAS 192.168.1.5\n", true))
        val cap = OrbitFiles.MAX_DEVICES_PROMPT
        assertTrue(runCatching { files.write("DEVICES.md", "x".repeat(cap + 1)) }.isFailure)
        // One written before the limit is cut at a line and says so.
        book.writeText((1..400).joinToString("\n") { "- device number $it" })
        val shown = OrbitFiles.devicesForPrompt(files.devicesHead(), true)!!
        assertTrue(shown.startsWith("- device number 1\n"))
        assertFalse(shown.contains("- device number 400"))
        assertTrue(shown.endsWith("Read the file for all of it.)"))
        // A line ending right at the limit is kept whole.
        val full = "a\n" + "d".repeat(cap - 2) + "\n- next"
        assertTrue(OrbitFiles.devicesForPrompt(full, true)!!.startsWith("a\n" + "d".repeat(cap - 2) + "\n\n("))
    }

    @Test fun onlyRegisteredHookScriptsInFilesAreOrbitsOwn() = runBlocking {
        val files = store()
        files.write("files/hooks/watch.py", "print(1)")
        files.write("files/hooks/draft.txt", "mine")
        files.write("files/novel.txt", "mine")
        val hooks = setOf("files/hooks/watch.py")
        assertFalse(files.isUserDocument("files/hooks/watch.py", hooks))
        assertTrue(files.isUserDocument("files/hooks/draft.txt", hooks))
        assertTrue(files.isUserDocument("files/novel.txt", hooks))
        assertFalse(files.isUserDocument("LESSONS.md", hooks))
    }

    @Test fun theEditorOpensOnlySmallUtf8TextAndNeverSavesOverAnotherEncoding() = runBlocking {
        val files = store()
        files.write("files/a.md", "笔记")
        assertEquals("笔记", files.readForEditor("files/a.md"))
        java.io.File(folder.root, "orbit/files/a.md").writeBytes("笔记".toByteArray(charset("GB18030")))
        assertTrue(runCatching { files.readForEditor("files/a.md") }.isFailure)
        assertTrue(runCatching { files.writeIfUnchanged("files/a.md", "笔记", "新的", strict = true) }.exceptionOrNull()
            is OrbitFiles.ChangedMeanwhile)
    }

    @Test fun personNotesKeepAnIndexThatCannotBeWritten() = runBlocking {
        val files = store()
        files.write("memory/people/Alex.md", "# Alex\n\nLikes tea")
        assertTrue(files.read("memory/people/INDEX.md").contains("[Alex](Alex.md) — Likes tea"))
        assertTrue(runCatching { files.write("memory/people/INDEX.md", "x") }.isFailure)
    }

    @Test fun deletingIsPermanentAndKeepsThePeopleIndexCurrent() = runBlocking {
        val root = folder.newFolder("gone")
        val files = OrbitFiles(root)
        files.write("LESSONS.md", "old")
        assertEquals("LESSONS.md", files.delete("LESSONS.md"))
        assertFalse(java.io.File(root, "LESSONS.md").exists())
        assertFalse(java.io.File(root, ".trash").exists())
        files.write("memory/people/Alex.md", "# Alex")
        files.write("memory/people/Sam.md", "# Sam")
        files.delete("memory/people/Alex.md")
        val index = files.read("memory/people/INDEX.md")
        assertFalse(index.contains("Alex"))
        assertTrue(index.contains("Sam"))
        assertTrue(runCatching { files.delete("memory/people/INDEX.md") }.isFailure)
        assertTrue(runCatching { files.delete("memory/people/Nobody.md") }.isFailure)
    }

    @Test fun aFolderThatIsNotEmptyNeedsRecursive() = runBlocking {
        val root = folder.newFolder("folders")
        val files = OrbitFiles(root)
        files.write("files/book/a.md", "a")
        files.write("files/book/text/b.md", "b")
        val refused = runCatching { files.deleteFolder("files/book", recursive = false) }
        assertTrue(refused.isFailure)
        assertTrue(refused.exceptionOrNull()!!.message!!.contains("recursive=true"))
        assertTrue(java.io.File(root, "files/book/a.md").exists())
        assertEquals(2, files.deleteFolder("files/book", recursive = true))
        assertFalse(java.io.File(root, "files/book").exists())
        java.io.File(root, "files/empty").mkdirs()
        assertEquals(0, files.deleteFolder("files/empty", recursive = false))
        assertTrue(runCatching { files.deleteFolder("memory/people", recursive = true) }.isFailure)
        assertTrue(runCatching { files.deleteFolder("files", recursive = true) }.isFailure)
    }

    @Test fun theOldTrashIsRemovedAtStart() = runBlocking {
        val root = folder.newFolder("oldtrash")
        java.io.File(root, ".trash/1-abcdef12").apply { mkdirs() }.resolve("payload").writeText("x")
        val files = OrbitFiles(root)
        files.list()
        assertTrue(java.io.File(root, ".trash").exists())
        files.dropOldTrash()
        assertFalse(java.io.File(root, ".trash").exists())
    }
    @Test fun savingUnderADottedFolderKeepsTheFolderAndExtension() = runBlocking {
        val files = store()
        files.saveBytes("files/notes.v1/x.md", "a".byteInputStream())
        val second = files.saveBytes("files/notes.v1/x.md", "b".byteInputStream())
        assertEquals("files/notes.v1/x-2.md", second.path)
    }

    @Test fun dailyLogAppendsLines() = runBlocking {
        val files = store()
        val time = java.util.Calendar.getInstance().apply { set(2026, 9, 17, 9, 5) }.timeInMillis
        files.appendDaily("first", time)
        files.appendDaily("second", time)
        val text = files.read("memory/2026-10-17.md")
        assertTrue(text.startsWith("# 2026-10-17\n"))
        assertTrue(text.contains("- 09:05 first\n- 09:05 second"))
    }

    @Test fun linksOutOfTheFolderAreNotFollowed() = runBlocking {
        val outside = folder.newFolder("outside")
        java.io.File(outside, "secret.md").writeText("secret")
        val root = folder.newFolder("linked")
        java.io.File(root, "files").mkdirs()
        val link = java.io.File(root, "files/out").toPath()
        val made = runCatching { java.nio.file.Files.createSymbolicLink(link, outside.toPath()) }.isSuccess
        org.junit.Assume.assumeTrue("symbolic links not allowed here", made)
        val files = OrbitFiles(root)
        assertTrue(runCatching { files.read("files/out/secret.md") }.isFailure)
        assertTrue(runCatching { files.write("files/out/new.md", "x") }.isFailure)
        assertTrue(runCatching { files.saveBytes("files/out/new.bin", "x".byteInputStream()) }.isFailure)
        assertFalse(java.io.File(outside, "new.md").exists())
        assertTrue(files.list().none { it.path.startsWith("files/out/") })
        // A link to a folder that does not exist yet must not be created through.
        java.nio.file.Files.createSymbolicLink(java.io.File(root, "files/gone").toPath(), java.io.File(outside, "missing").toPath())
        assertTrue(runCatching { files.write("files/gone/x.md", "x") }.isFailure)
        assertFalse(java.io.File(outside, "missing").exists())
    }

    @Test fun libraryPinsKeepTheNewestFirstAndOnlyMadeFiles() = runBlocking {
        val files = store()
        files.setPinned("files/a.png", true)
        files.setPinned("files/voice/b.mp3", true)
        assertEquals(listOf("files/voice/b.mp3", "files/a.png"), files.pins())
        files.setPinned("files/a.png", true)
        assertEquals(listOf("files/a.png", "files/voice/b.mp3"), files.pins())
        files.setPinned("files/a.png", false)
        assertEquals(listOf("files/voice/b.mp3"), files.pins())
        assertTrue(runCatching { files.setPinned("LESSONS.md", true) }.isFailure)
        assertTrue(runCatching { files.setPinned("files/../x", true) }.isFailure)
        // The pins file is the app's own and never shows up as one of Orbit's files.
        assertTrue(files.list().none { it.path.contains("library_pins") })
    }

    @Test fun libraryKindsComeFromTheExtension() {
        assertEquals(OrbitFiles.Kind.IMAGE, OrbitFiles.kindOf("files/x.JPG"))
        assertEquals(OrbitFiles.Kind.AUDIO, OrbitFiles.kindOf("files/voice/x.wav"))
        assertEquals(OrbitFiles.Kind.DOCUMENT, OrbitFiles.kindOf("files/report.pdf"))
        assertEquals(OrbitFiles.Kind.OTHER, OrbitFiles.kindOf("files/archive.zip"))
    }

    @Test fun goalNotesKeepTheirKind() = runBlocking {
        val board = OrbitBoardRepository(folder.newFolder("board"), OrbitBoardRepository.Board.GOAL_NOTES)
        val brief = board.create("Morning", "Body", "goal-1", "r1", state = "BRIEF")
        val log = board.create("Done step", "Done step", "goal-1", "r2")
        assertEquals("BRIEF", brief.state)
        assertEquals("LOG", log.state)
        assertTrue(runCatching { board.create("x", "y", "goal-1", "r3", state = "DONE") }.isFailure)
        assertEquals(setOf("r1", "r2").size, board.list().count { it.extra == "goal-1" })
    }

    @Test fun routineSourcesAreOnlyForAssistTasks() {
        OrbitTaskRepository.checkSource("ASSIST", OrbitRoutines.CHAT_SOURCE)
        OrbitTaskRepository.checkSource("ASSIST", OrbitRoutines.GOALS_SOURCE)
        OrbitTaskRepository.checkSource("ASSIST", OrbitRoutines.FEED_SOURCE)
        OrbitTaskRepository.checkSource("ASSIST", OrbitRoutines.IDEAS_SOURCE)
        assertTrue(runCatching { OrbitTaskRepository.checkSource("URL_CHANGE", OrbitRoutines.CHAT_SOURCE) }.isFailure)
        assertTrue(runCatching { OrbitTaskRepository.checkSource("WATCH", OrbitRoutines.GOALS_SOURCE) }.isFailure)
    }

    @Test fun answeredIdeasOutlastTheRest() = runBlocking {
        val board = OrbitBoardRepository(folder.newFolder("ideas"), OrbitBoardRepository.Board.IDEAS)
        val liked = board.create("Liked", "b", "p", "liked", emoji = "📦", category = "money")
        board.update(liked.id, vote = 1)
        val disliked = board.create("Disliked", "b", "p", "disliked")
        board.update(disliked.id, vote = -1)
        repeat(OrbitBoardRepository.IDEA_PLAIN_LIMIT + 10) { board.create("Plain $it", "b", "p", "plain-$it") }
        val all = board.listAll()
        // The answered ones stay; only the newest unanswered ones are kept.
        assertTrue(all.any { it.id == liked.id } && all.any { it.id == disliked.id })
        assertEquals(OrbitBoardRepository.IDEA_PLAIN_LIMIT, all.count { !it.valued })
        assertTrue(all.none { it.title == "Plain 0" })
        assertEquals("money", all.first { it.id == liked.id }.category)
        assertEquals("📦", all.first { it.id == liked.id }.emoji)
        // Only the six categories, and only a real emoji, can be set.
        assertTrue(runCatching { board.update(liked.id, category = "travel") }.isFailure)
        assertTrue(runCatching { board.update(liked.id, emoji = "ab") }.isFailure)
        assertEquals("🎁", board.update(liked.id, emoji = "🎁").emoji)
    }

    @Test fun aLikedIdeaDoesNotRetire() = runBlocking {
        val board = OrbitBoardRepository(folder.newFolder("expired"), OrbitBoardRepository.Board.IDEAS)
        val soon = System.currentTimeMillis() + 50
        val liked = board.create("Liked", "b", "p", "a", expiresAt = soon)
        val plain = board.create("Plain", "b", "p", "b", expiresAt = soon)
        board.update(liked.id, vote = 1)
        Thread.sleep(120)
        val shown = board.list().map { it.id }
        assertTrue(liked.id in shown)
        assertFalse(plain.id in shown)
    }
}
