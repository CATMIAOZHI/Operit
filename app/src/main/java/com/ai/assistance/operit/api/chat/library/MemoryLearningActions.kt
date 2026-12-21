package com.ai.assistance.operit.api.chat.library

import android.content.Context
import com.ai.assistance.operit.core.tools.skill.SkillManager
import com.ai.assistance.operit.data.preferences.*
import com.ai.assistance.operit.data.repository.ChatRecallRepository
import org.json.JSONArray
import org.json.JSONObject

/** Scoped capabilities, shared by the isolated reviewer and foreground package tools. */
class MemoryLearningActions(
    private val context: Context, val profileId: String, private val sourceChatId: String,
    private val notesEnabled: Boolean, private val skillsEnabled: Boolean,
    private val background: Boolean,
    private val stagedChanges: MutableList<MemoryReviewChange>? = null,
    private val onCreated: () -> Unit = {},
    private val learningGuard: com.ai.assistance.operit.features.orbit.OrbitLearningBoundary.Guard? = null,
    private val evidence: String = "",
    private val onHistoryRead: (String) -> Unit = {}
) {
    private val skills = LearnedSkillRepository(context, profileId)
    private val reviews = MemoryReviewRepository(context,profileId,stagedChanges,
        if (background) learningGuard?.generation ?: 0 else null, evidence)
    /**
     * Versions this space has already read, kept across instances because the foreground package tool
     * builds a new [MemoryLearningActions] for every call and a per-instance map would leave it with
     * nothing to compare: the caller would have to copy a 64-character hash back by hand. A stale
     * entry is harmless, because every write still compares it with the version on disk and refuses
     * the change when the target moved on.
     */
    private companion object {
        private const val READ_VERSION_LIMIT = 128
        private val readVersions = java.util.Collections.synchronizedMap(
            object : LinkedHashMap<String,String>(READ_VERSION_LIMIT,0.75f,true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String,String>?) =
                    size > READ_VERSION_LIMIT
            })
    }
    /**
     * One chat's reads, kept apart from another chat's and from the background review's: a version
     * someone else read says nothing about what this caller has seen.
     */
    private fun versionKey(target: String) =
        "$profileId\u0000$sourceChatId\u0000${if (background) "review" else "chat"}\u0000$target"
    private fun readVersion(target: String): String? = readVersions[versionKey(target)]
    private fun rememberVersion(target: String, version: String) {
        readVersions[versionKey(target)] = version
    }
    private fun forgetVersion(target: String) { readVersions.remove(versionKey(target)) }
    /** An Orbit's memory.md is sectioned; null for every other space. */
    private val notesFormat = MemoryNotesRepository.sectionFormat(context, profileId)
    /** People, circles and the lessons book: only a background review of an Orbit maintains them here. */
    private suspend fun orbitNotes(): com.ai.assistance.operit.features.orbit.OrbitFiles {
        check(notesEnabled) { "Note extraction is not scheduled for this run. Do not retry memory operations; continue skill work or finish." }
        check(background && notesFormat != null) {
            "People, circles and lessons are maintained by the Orbit's memory review; in a chat change a note with " +
                "edit_file, make a new one with write_file, and add a lesson at the end of LESSONS.md with edit_file"
        }
        val owner = com.ai.assistance.operit.features.orbit.OrbitMemoryScope.privateOwner(context, profileId)
            ?: error("This memory space has no Orbit files")
        return com.ai.assistance.operit.features.orbit.OrbitFiles.of(context, owner)
    }
    private fun stagedOrbitFile(path: String) =
        stagedChanges?.lastOrNull { it.kind == MemoryReviewRepository.ORBIT_FILE && it.title == path }
    /** Lessons staged on this page: each change holds only the line it appends, not the whole book. */
    private fun stagedLessons(): List<String> = stagedChanges.orEmpty().filter {
        it.kind == MemoryReviewRepository.ORBIT_FILE && it.title == com.ai.assistance.operit.features.orbit.OrbitFiles.LESSONS &&
            it.addition.isNotEmpty()
    }.map { it.addition }
    /** LESSONS.md as it will read once this page is saved. */
    private suspend fun lessonsBook(files: com.ai.assistance.operit.features.orbit.OrbitFiles): String {
        val p = com.ai.assistance.operit.features.orbit.OrbitFiles.LESSONS
        stagedOrbitFile(p)?.takeIf { it.addition.isEmpty() }?.let { return it.body }
        val base = files.readStored(p) ?: files.template(p).orEmpty()
        return stagedLessons().fold(base) { book, line -> (book.trimEnd() + "\n" + line + "\n").trimStart('\n') }
    }
    suspend fun execute(action: String, args: Map<String,String>): JSONObject {
        fun arg(name:String) = args[name].orEmpty()
        /** memory.md unless target says user; anything else is a mistake, not a silent memory edit. */
        fun userTarget(): Boolean = when (arg("target").trim().lowercase().removeSuffix(".md")) {
            "", "memory" -> false
            "user" -> true
            // Only an Orbit's background review has the lessons book among its actions.
            "lesson", "lessons" -> if (background && notesFormat != null) throw IllegalArgumentException(
                "LESSONS.md is not a memory target: read it with people_read (path=LESSONS.md) and change it with lesson_add or lesson_change")
                else throw IllegalArgumentException("target must be memory (memory.md) or user (user.md), got \"${arg("target").take(40)}\"")
            else -> throw IllegalArgumentException("target must be memory (memory.md) or user (user.md), got \"${arg("target").take(40)}\"")
        }
        val name = arg("name")
        val path = arg("path").ifBlank { "SKILL.md" }
        return when(action) {
            "history" -> {
                val boundary = if (background)
                    com.ai.assistance.operit.features.orbit.OrbitLearningBoundary.forSpace(context, profileId) else null
                // Thinking only on request (mostly for skill work), and only where the space allows it.
                val wantsThinking = arg("include_thinking").trim().lowercase() == "true"
                val thinkingAllowed = MemorySearchSettingsPreferences(context, profileId).shouldIncludeThinking()
                val run = suspend {
                    ChatRecallRepository(context, sourceChatId, if (background) (learningGuard?.cutoff ?: 0) + 1 else 0,
                        if (background && (learningGuard?.generation ?: 0) > 0) learningGuard!!.cutoffTimestamp + 1 else 0)
                        .execute(args - "include_thinking", filterAssistantThinking = true,
                            includeThinking = wantsThinking && thinkingAllowed)
                        .apply {
                            if (wantsThinking && !thinkingAllowed) put("thinking_unavailable",
                                "This memory space does not allow reading thinking; the result has visible text only.")
                        }
                }
                (if (boundary == null) run() else boundary.learn(learningGuard?.generation ?: 0, run))
                    .also { onHistoryRead(it.toString()) }
            }
            "memory_read" -> {
                check(notesEnabled) { "Note extraction is not scheduled for this run. Do not retry memory operations; continue skill work or finish." }
                val user = userTarget()
                val disk = if(user) UserProfileDocumentRepository.forMemorySpace(context, profileId).load()
                    else MemoryNotesRepository(context,profileId).load().markdown
                val staged = stagedDocument(stagedChanges, user)
                val content = staged?.body ?: disk
                // The version stays the on-disk one so a revision inside the batch keeps passing its check.
                val version = LearnedSkillRepository.version(disk)
                rememberVersion(if(user) "user" else "memory", version)
                JSONObject().put("content",content).put("version",version).put("staged",staged!=null).apply {
                    val limit = if (user) UserProfileDocumentRepository.MAX_CONTENT_CHARS else MemoryNotesRepository.MAX_CHARS
                    put("current_chars",content.length).put("max_chars",limit)
                        .put("remaining_chars",(limit-content.length).coerceAtLeast(0))
                    if (user) {
                        val sections = UserProfileSections.parse(content)
                        put("sections", JSONObject().put("profile", sections.profile)
                            .put("preferences", sections.preferences)
                            .put("interaction_rules", sections.interactionRules))
                    } else if (notesFormat != null) {
                        // content already shows every section under its heading; only the sizes are added.
                        put("section_chars", JSONObject().apply {
                            MemoryNoteSections.parse(content).bodies().forEach { (key, body) -> put(key, body.length) }
                        })
                    }
                }
            }
            "memory_change" -> {
                check(notesEnabled) { "Note extraction is not scheduled for this run. Do not retry memory operations; continue skill work or finish." }
                val user = userTarget()
                val disk = if(user) UserProfileDocumentRepository.forMemorySpace(context, profileId).load()
                    else MemoryNotesRepository(context,profileId).load().markdown
                val key = if(user) "user" else "memory"
                // The version this run already read is the authority; an explicit argument is only a
                // fallback, so the reviewer never has to copy a 64-character hash by hand.
                check((readVersion(key) ?: arg("version"))==LearnedSkillRepository.version(disk)) {
                    "Read the current document with memory_read before changing it"
                }
                val operation = arg("operation")
                val section = arg("section").trim().lowercase()
                val content = stripInvisibleCharacters(arg("content"))
                if (!user && notesFormat != null && operation == "add") {
                    require(section in MemoryNoteSections.WRITABLE) { MemoryNoteSections.SECTION_HINT }
                }
                val base = stagedDocument(stagedChanges, user)?.body ?: disk
                val after = if (user && section.isNotBlank()) {
                    val sections = UserProfileSections.parse(base)
                    sections.with(section, editText(sections.get(section), operation,
                        content, arg("old_text"))).markdown()
                } else if (user) editText(base,operation,content,arg("old_text"))
                else notesEdit(base,operation,content,arg("old_text"),section,notesFormat)
                // Emptying a whole document is never what a review meant to express, and it is the
                // one edit whose result cannot be told apart from a lost file afterwards. A sectioned
                // memory.md may lose its last entry by a named remove, when the last old note moves out.
                require(disk.isBlank() || after.isNotBlank() || (!user && notesFormat != null && operation == "remove")) {
                    "Refusing to empty ${if (user) "user.md" else "memory.md"}; remove the wrong entries " +
                        "instead of the whole document"
                }
                val change = if(user) {
                    require(after.length<=UserProfileDocumentRepository.MAX_CONTENT_CHARS) {
                        memoryCapacityError("user.md",base.length,after.length,UserProfileDocumentRepository.MAX_CONTENT_CHARS)
                    }
                    reviews.proposeUser(disk,after,sourceChatId,onCreated)
                } else {
                    val repo = MemoryNotesRepository(context,profileId)
                    val before = repo.load()
                    check(before.markdown==disk)
                    require(after.length<=MemoryNotesRepository.MAX_CHARS) {
                        memoryCapacityError("memory.md",base.length,after.length,MemoryNotesRepository.MAX_CHARS)
                    }
                    reviews.proposeNotes(before,after,if(operation=="add") content else "",sourceChatId,onCreated,
                        section = if (operation == "add") section else "")
                }
                val applied = try {
                    reviews.applyAutomaticDecision(context, change)
                } catch (e: MemoryNotesRepository.NotesException) {
                    // Another write filled memory.md since the check above: the same guidance as there.
                    if (e.reason != MemoryNotesRepository.Failure.FULL || e.before < 0) throw e
                    throw IllegalArgumentException(
                        memoryCapacityError("memory.md", e.before, e.after, MemoryNotesRepository.MAX_CHARS))
                }
                if (stagedChanges==null) forgetVersion(key)
                reviews.toModelJson(applied)
            }
            "people_list" -> {
                val files = orbitNotes()
                val stored = files.listPeople().filter { isPeopleNote(it.path) }.associateBy { it.path }
                val staged = stagedChanges.orEmpty().filter {
                    it.kind == MemoryReviewRepository.ORBIT_FILE && isPeopleNote(it.title)
                }.associateBy { it.title }
                fun entries(dir: String) = JSONArray().apply {
                    (stored.keys + staged.keys).filter { it.startsWith("$dir/") }.sorted().forEach { path ->
                        put(JSONObject().put("path", path)
                            .put("title", stored[path]?.title ?: path.substringAfterLast('/').removeSuffix(".md"))
                            .put("staged", path in staged))
                    }
                }
                JSONObject().put("people", entries("memory/people")).put("circles", entries("memory/groups"))
                    .put("hint", "Read a file with people_read before writing it; a new file is created by people_write.")
            }
            "people_read" -> {
                val files = orbitNotes()
                val p = orbitNotePath(arg("path"), lessons = true)
                if (p == com.ai.assistance.operit.features.orbit.OrbitFiles.LESSONS) {
                    // The book can grow far past a tool result, so it is read a page at a time.
                    val disk = files.readStored(p)
                    rememberVersion("orbit:$p", LearnedSkillRepository.version(disk.orEmpty()))
                    val book = lessonsBook(files)
                    val offset = arg("offset").ifBlank { "0" }.toInt().coerceIn(0, book.length)
                    val limit = arg("limit").ifBlank { "$LESSON_PAGE_CHARS" }.toInt().coerceIn(1, LESSON_PAGE_CHARS)
                    val end = (offset + limit).coerceAtMost(book.length)
                    return JSONObject().put("path", p).put("exists", disk != null || stagedOrbitFile(p) != null)
                        .put("content", book.substring(offset, end)).put("offset", offset)
                        .put("total_chars", book.length).put("staged_lessons", stagedLessons().size)
                        .put("staged", stagedOrbitFile(p) != null)
                        .put("next_offset", if (end < book.length) end else JSONObject.NULL)
                        .put("max_chars", com.ai.assistance.operit.features.orbit.OrbitFiles.MAX_LESSONS_PROMPT)
                }
                val disk = files.readStored(p)
                val staged = stagedOrbitFile(p)
                val content = staged?.body ?: disk.orEmpty()
                rememberVersion("orbit:$p", LearnedSkillRepository.version(disk.orEmpty()))
                JSONObject().put("path", p).put("exists", disk != null || staged != null).put("content", content)
                    .put("staged", staged != null).put("current_chars", content.length)
                    .put("max_chars", orbitNoteCap(p))
            }
            "people_write" -> {
                val files = orbitNotes()
                val p = orbitNotePath(arg("path"), lessons = false)
                val disk = files.readStored(p)
                check(readVersion("orbit:$p") == LearnedSkillRepository.version(disk.orEmpty())) {
                    "Read the file with people_read before writing it (a new file too); it may have changed since"
                }
                val content = stripInvisibleCharacters(arg("content")).trim()
                require(content.isNotEmpty()) { "content is the whole new file text; it must not be empty" }
                val devices = p == com.ai.assistance.operit.features.orbit.OrbitFiles.DEVICES
                require(content.length <= orbitNoteCap(p)) {
                    "$p would have ${content.length} characters; keep " +
                        (if (devices) "the device list" else "a person or circle note") + " under ${orbitNoteCap(p)}"
                }
                val base = stagedOrbitFile(p)?.body ?: disk.orEmpty()
                // Every chat carries the device list within its size, so a full one is saved without the last line break.
                val text = if (devices && content.length == orbitNoteCap(p)) content else content + "\n"
                if (text == base) return JSONObject().put("path", p).put("unchanged", true)
                    .put("message", "$p already holds this text; nothing staged")
                val change = reviews.proposeOrbitFile(p, disk.orEmpty(), text, sourceChatId = sourceChatId, onCreated = onCreated)
                reviews.toModelJson(reviews.applyAutomaticDecision(context, change)).put("path", p)
                    .put("created", disk == null).put("chars_before", base.length).put("chars_after", text.length)
                    .put("message", "Staged the whole new text of $p; it is saved when this page is committed")
            }
            "lesson_add" -> {
                val files = orbitNotes()
                val p = com.ai.assistance.operit.features.orbit.OrbitFiles.LESSONS
                val text = stripInvisibleCharacters(arg("content")).replace(Regex("\\s+"), " ").trim()
                    .removePrefix("- ").trim()
                require(text.isNotEmpty()) { "content is one lesson line, such as what to do instead next time" }
                require(text.length <= LESSON_MAX_CHARS) { "Keep one lesson under $LESSON_MAX_CHARS characters" }
                val line = "- $text"
                val book = lessonsBook(files)
                if (book.lines().any { it.trim() == line }) return JSONObject().put("path", p).put("unchanged", true)
                    .put("message", "LESSONS.md already has this lesson; nothing staged")
                // Every chat carries the book in full, so it stays within what the prompt takes.
                val before = book.trimEnd().length
                com.ai.assistance.operit.features.orbit.OrbitFiles.promptCapRefusal(p, before, before + line.length + 2)?.let {
                    throw IllegalArgumentException("$it Read it with people_read; merge or remove entries with lesson_change.")
                }
                // The record keeps only the appended line; applying it appends that line once.
                val change = if (stagedOrbitFile(p)?.addition?.isEmpty() == true)
                    reviews.proposeOrbitFile(p, files.readStored(p).orEmpty(), book.trimEnd() + "\n" + line + "\n",
                        sourceChatId = sourceChatId, onCreated = onCreated)
                else reviews.proposeOrbitFile(p, "", line, addition = line,
                        sourceChatId = sourceChatId, onCreated = onCreated)
                reviews.toModelJson(reviews.applyAutomaticDecision(context, change)).put("path", p)
                    .put("added_line", line)
                    .put("message", "Staged one line at the end of LESSONS.md; it is saved when this page is committed")
            }
            "lesson_change" -> {
                val files = orbitNotes()
                val p = com.ai.assistance.operit.features.orbit.OrbitFiles.LESSONS
                val disk = files.readStored(p).orEmpty()
                check(readVersion("orbit:$p") == LearnedSkillRepository.version(disk)) {
                    "Read LESSONS.md with people_read before changing it; it may have changed since"
                }
                val operation = arg("operation")
                require(operation in setOf("replace", "remove")) { "Use replace or remove; add a new lesson with lesson_add" }
                val book = lessonsBook(files)
                val after = editText(book, operation, stripInvisibleCharacters(arg("content")), arg("old_text"))
                // Saving goes through the store, which takes no file longer than this.
                require(after.length <= com.ai.assistance.operit.features.orbit.OrbitFiles.MAX_TEXT) {
                    "LESSONS.md would still be longer than ${com.ai.assistance.operit.features.orbit.OrbitFiles.MAX_TEXT} " +
                        "characters; remove more in one change"
                }
                com.ai.assistance.operit.features.orbit.OrbitFiles.promptCapRefusal(p, book, after)
                    ?.let { throw IllegalArgumentException(it) }
                val change = reviews.proposeOrbitFile(p, disk, after, sourceChatId = sourceChatId, onCreated = onCreated)
                reviews.toModelJson(reviews.applyAutomaticDecision(context, change)).put("path", p)
                    .put("message", "Staged the corrected LESSONS.md; it is saved when this page is committed")
            }
            "skill_list" -> {
                check(skillsEnabled) { "Skill extraction is not scheduled for this run. Do not retry skill operations; continue note work or finish." }
                val owned = skills.owned(profileId)
                val drafts = stagedChanges.orEmpty().filter { it.kind == "skill" }.associateBy { it.title }
                val catalog = SkillManager.forMemorySpace(context, profileId).getAvailableSkills()
                    .mapValues { it.value.description } + drafts.mapValues { it.value.description }
                val page = com.ai.assistance.operit.features.orbit.OrbitSkillCatalog.page(catalog,
                    arg("query"), arg("offset").ifBlank { "0" }.toInt(), arg("limit").ifBlank { "20" }.toInt())
                JSONObject().put("skills",JSONArray(page.entries.map {
                    JSONObject().put("name", it.name).put("description", it.description)
                        .put("learned_in_this_space", it.name in owned || it.name in drafts)
                        .put("staged", it.name in drafts)
                })).put("total", page.total).put("next_offset", page.nextOffset ?: JSONObject.NULL)
            }
            "skill_read" -> {
                check(skillsEnabled) { "Skill extraction is not scheduled for this run. Do not retry skill operations; continue note work or finish." }
                val created = stagedSkillCreate(stagedChanges, name)
                if (created != null) {
                    LearnedSkillRepository.validatePath(path)
                    val content = if(path=="SKILL.md") created.body else created.files[path]
                    rememberVersion("$name/$path", "draft")
                    return JSONObject().put("content", content.orEmpty()).put("version","draft")
                        .put("exists",content!=null).put("staged",true)
                        .put("files",JSONArray(listOf("SKILL.md")+created.files.keys))
                        .put("directory_version","")
                }
                val snapshot = skills.read(name,path)
                rememberVersion("$name/$path", snapshot.version)
                val staged = stagedSkillFile(stagedChanges,name,path)
                JSONObject().put("content",staged?.body ?: snapshot.text).put("version",snapshot.version)
                    .put("exists",snapshot.exists).put("files",JSONArray(skills.files(name)))
                    .put("staged",staged!=null)
                    .put("directory_version",skills.readDirectory(name).also { rememberVersion("$name/", it.version) }.version)
            }
            "skill_create" -> {
                check(skillsEnabled) { "Skill extraction is not scheduled for this run. Do not retry skill operations; continue note work or finish." }
                require(Regex("[a-z][a-z0-9-]{2,63}").matches(name)) {
                    "Skill name must be 3-64 lowercase ASCII letters, digits or hyphens, start with a letter; underscores are not allowed"
                }
                require(arg("description").trim().length in 1..LearnedSkillRepository.MAX_SKILL_DESCRIPTION_CHARS &&
                    !arg("description").contains('\n')) {
                    "Skill description must be one line, 1-${LearnedSkillRepository.MAX_SKILL_DESCRIPTION_CHARS} characters"
                }
                // Frontmatter is composed for you, so a supplied header is stripped before the
                // length check; otherwise this would accept a draft the installer rejects.
                val body = stripSkillFrontmatter(stripInvisibleCharacters(arg("content").trim()))
                validateDraftBody(body)
                val parsed = parseSkillDrafts(JSONArray().put(JSONObject().put("name",name)
                    .put("description",arg("description")).put("body",body)),sourceChatId)
                require(parsed.size==1) { "Invalid skill draft" }
                check(SkillManager.forMemorySpace(context, profileId).getAvailableSkills()[name]==null) { "Update the existing skill instead" }
                reviews.toModelJson(reviews.applyAutomaticDecision(context, reviews.proposeSkill(parsed.single(),onCreated,
                    stagedSkillCreate(stagedChanges,name)?.files.orEmpty())))
            }
            "skill_delete" -> {
                check(skillsEnabled) { "Skill extraction is not scheduled for this run. Do not retry skill operations; continue note work or finish." }
                if (stagedSkillCreate(stagedChanges,name)!=null) {
                    stagedChanges!!.removeAll { it.title==name && it.kind in setOf("skill","skill_file") }
                    return JSONObject().put("status","withdrawn").put("name",name)
                        .put("message","Draft withdrawn. No installed skill was deleted.")
                }
                if (background) check(name in skills.owned(profileId) &&
                    MemorySearchSettingsPreferences(context,profileId).mayReviseLearnedSkills()) {
                    "Background deletion is limited to enabled learned skills in this space"
                }
                val before=skills.readDirectory(name)
                check((readVersion("$name/") ?: arg("version"))==before.version) {
                    "Call skill_read with this name before proposing deletion, then retry"
                }
                reviews.toModelJson(reviews.applyAutomaticDecision(context,
                    reviews.proposeSkillDeletion(name,before,sourceChatId,onCreated)))
            }
            "skill_write","skill_patch","skill_remove_file" -> {
                check(skillsEnabled) { "Skill extraction is not scheduled for this run. Do not retry skill operations; continue note work or finish." }
                skillActionBlock(action,path)?.let { error(it) }
                val content = stripInvisibleCharacters(arg("content"))
                stagedSkillCreate(stagedChanges,name)?.let { created ->
                    LearnedSkillRepository.validatePath(path)
                    val newCompanion = action == "skill_write" && path != "SKILL.md" &&
                        !created.files.containsKey(path)
                    check(newCompanion || readVersion("$name/$path")=="draft") {
                        skillReadRequired(name,path)
                    }
                    val before = if(path=="SKILL.md") created.body else created.files[path].orEmpty()
                    val text = if(action=="skill_patch") editText(before,"replace",content,arg("old_text"))
                        else content
                    val updated = if(path=="SKILL.md") {
                        val body=stripSkillFrontmatter(text.trim())
                        validateDraftBody(body)
                        created.copy(body=body)
                    } else {
                        val files=created.files.toMutableMap()
                        if(action=="skill_remove_file") files.remove(path) else files[path]=text
                        validateDraftFiles(files)
                        created.copy(files=files)
                    }
                    return reviews.toModelJson(reviews.applyAutomaticDecision(context,reviews.propose(updated)))
                }
                check(stagedChanges?.none { it.kind=="skill_delete" && it.title==name } != false) {
                    "This batch already deletes the whole skill; do not edit its files."
                }
                val before = skills.read(name,path)
                check((readVersion("$name/$path") ?: arg("version"))==before.version) {
                    skillReadRequired(name,path)
                }
                val remove = action=="skill_remove_file"
                // A revision patches the version this batch staged, not the untouched file on disk.
                val text = if(action=="skill_patch") editText(stagedSkillFile(stagedChanges,name,path)?.body ?: before.text,"replace",content,arg("old_text"))
                    else content
                val automatic = background && !remove && name in skills.owned(profileId) &&
                    MemorySearchSettingsPreferences(context,profileId).mayReviseLearnedSkills()
                if (background) check(name in skills.owned(profileId) &&
                    MemorySearchSettingsPreferences(context,profileId).mayReviseLearnedSkills()) {
                    "Background revision is limited to enabled learned skills in this space"
                }
                val change = reviews.proposeSkillFile(name,path,before,text,remove,automatic,sourceChatId,onCreated)
                val applied = reviews.applyAutomaticDecision(context,change)
                if (stagedChanges==null) forgetVersion("$name/$path")
                reviews.toModelJson(applied)
            }
            "memory_learning_finish" -> error("memory_learning_finish is a separate tool, not an action. Call it directly without arguments; this call did not finish the review.")
            else -> error("Unknown learning action; use an action listed in memory_learning_action's description")
        }
    }
}

/**
 * Note edits use the repository's own rules, so the extraction tool and the direct writer cannot
 * disagree about duplicates, ambiguity or empty text. Only the failure wording is local.
 */
private fun notesEdit(base: String, operation: String, content: String, oldText: String,
    section: String = "", format: MemoryNotesRepository.SectionFormat? = null): String =
    try {
        MemoryNotesRepository.applyEdit(base, operation, content, oldText, section, format)
    } catch (e: MemoryNotesRepository.NotesException) {
        // Kept as IllegalArgumentException: that is the type the notes path raised before this was
        // single-sourced, and the surrounding tool layers only ever catch the message.
        throw IllegalArgumentException(when (e.reason) {
            MemoryNotesRepository.Failure.EMPTY ->
                if (operation == "add") "content is required" else "old_text and content are required"
            MemoryNotesRepository.Failure.NOT_UNIQUE -> exactEditError(
                stripInvisibleCharacters(base),stripInvisibleCharacters(oldText), sectioned = format != null)
            MemoryNotesRepository.Failure.CONFLICT -> "memory.md changed while this batch ran; read it again"
            MemoryNotesRepository.Failure.FULL -> MemoryNotesRepository.OVERFLOW_MESSAGE
            MemoryNotesRepository.Failure.INVALID -> "Use add/replace/remove"
            MemoryNotesRepository.Failure.SECTION -> MemoryNoteSections.SECTION_HINT
        })
    }

/** A person or circle note an Orbit's review may write; INDEX.md is kept by the app. */
internal const val PEOPLE_NOTE_MAX_CHARS = 8_000
internal const val LESSON_MAX_CHARS = 400
/** One page of LESSONS.md in a people_read result. */
internal const val LESSON_PAGE_CHARS = 12_000
private val PEOPLE_NOTE = Regex("memory/(people|groups)/[^/]{1,80}\\.md")
internal fun isPeopleNote(path: String) = PEOPLE_NOTE.matches(path) && !path.endsWith("/INDEX.md")
/** The longest text people_write takes for [p]: the device list keeps to what every chat carries. */
internal fun orbitNoteCap(p: String) =
    if (p == com.ai.assistance.operit.features.orbit.OrbitFiles.DEVICES)
        com.ai.assistance.operit.features.orbit.OrbitFiles.MAX_DEVICES_PROMPT else PEOPLE_NOTE_MAX_CHARS
private fun orbitNotePath(path: String, lessons: Boolean): String {
    val p = com.ai.assistance.operit.features.orbit.OrbitFiles.normalize(path.ifBlank { error(
        "path is required: memory/people/<name>.md, memory/groups/<circle>.md or DEVICES.md" +
            if (lessons) ", or LESSONS.md" else "") })
    if (lessons && p == com.ai.assistance.operit.features.orbit.OrbitFiles.LESSONS) return p
    // The user's devices: read and written whole, like a person note.
    if (p == com.ai.assistance.operit.features.orbit.OrbitFiles.DEVICES) return p
    require(isPeopleNote(p)) {
        "Use memory/people/<name>.md for a person, memory/groups/<circle>.md for a circle or DEVICES.md for the user's devices" +
            if (lessons) ", or LESSONS.md" else "; add to LESSONS.md with lesson_add"
    }
    return p
}

/** What this batch staged for a skill file, so reads and revisions see it instead of the disk copy. */
internal fun stagedSkillFile(changes: List<MemoryReviewChange>?, name: String, path: String) =
    changes?.lastOrNull { it.kind == "skill_file" && it.title == name && it.path == path }
/** A skill created earlier in this batch; it is not on disk yet, so it has no version or file list. */
internal fun stagedSkillCreate(changes: List<MemoryReviewChange>?, name: String) =
    changes?.lastOrNull { it.kind == "skill" && it.title == name }
internal fun stagedDocument(changes: List<MemoryReviewChange>?, user: Boolean) =
    changes?.lastOrNull { it.kind == if (user) "user" else "notes" }
/**
 * SKILL.md is never removable on its own, whether staged or installed.
 */
internal fun skillActionBlock(action: String, path: String): String? = when {
    action=="skill_remove_file" && path=="SKILL.md" ->
        "Pass path to remove one companion file under references/, scripts/, templates/ or assets/, " +
            "or delete the whole skill with skill_delete."
    else -> null
}

private fun validateDraftBody(body: String) {
    require(body.length in LearnedSkillRepository.MIN_SKILL_BODY_CHARS..LearnedSkillRepository.MAX_SKILL_BODY_CHARS) {
        "Skill body has ${body.length} characters; expected ${LearnedSkillRepository.MIN_SKILL_BODY_CHARS}-" +
            "${LearnedSkillRepository.MAX_SKILL_BODY_CHARS}. " +
            (if (body.length > LearnedSkillRepository.MAX_SKILL_BODY_CHARS)
                "Over by ${body.length - LearnedSkillRepository.MAX_SKILL_BODY_CHARS}; aim for at most 5000 characters on retry. "
             else "Add enough detail to reach the minimum. ") +
            "Keep a concise main procedure; move longer material " +
            "to companion files with skill_write after skill_create. YAML frontmatter is added automatically."
    }
}

internal fun editText(current: String, operation: String, content: String, old: String): String = when(operation) {
    "add" -> {
        require(content.isNotBlank())
        if (("\n\n$current\n\n").contains("\n\n${content.trim()}\n\n")) current
        else listOf(current.trimEnd(),content.trim()).filter { it.isNotEmpty() }.joinToString("\n\n")
    }
    "replace","remove" -> {
        require(old.isNotBlank()) { "old_text is required; read the current content before editing" }
        val at = current.indexOf(old)
        require(at>=0 && current.indexOf(old,at+1)<0) { exactEditError(current,old) }
        current.replaceRange(at,at+old.length,if(operation=="remove") "" else content)
    }
    else -> error("Use add/replace/remove")
}

internal fun memoryCapacityError(document: String, before: Int, after: Int, limit: Int): String {
    // Each document is cleaned up in one go when full, so the next change does not fail again at once:
    // memory.md by 4,000 characters, user.md by a quarter of its limit.
    val room = if (document == "memory.md") MemoryNotesRepository.ROOM_TO_FREE else limit / 4
    return "$document capacity exceeded: current_chars=$before, proposed_chars=$after, max_chars=$limit, " +
        "over_by=${after-limit}. " + when {
            MemoryNotesRepository.editTooLong(before, after, limit, room) ->
                "This change adds ${after-before} characters, more than $document has room for: shorten or " +
                    "remove part of this change itself by at least ${after-limit} characters before retrying."
            else -> MemoryNotesRepository.charsToFree(before, after, limit, room).let { free ->
                "Do not trim just enough for this one change. Read the latest staged content with memory_read, " +
                    "then shorten or remove existing text by at least $free characters in one cleanup (down to " +
                    "${before - free} characters or fewer), merging similar entries and dropping outdated or less " +
                    "important ones, before retrying."
            }
        } + " A replacement can also exceed the limit."
}

internal fun exactEditError(current: String, old: String, sectioned: Boolean = false): String {
    if (sectioned && old.isNotEmpty()) {
        // A sectioned memory.md is matched inside each section's entries, never across its headings.
        val bodies = MemoryNoteSections.parse(current).bodies().map { it.second }
        val found = bodies.sumOf { body -> generateSequence(body.indexOf(old).takeIf { it >= 0 }) { at ->
            body.indexOf(old, at + 1).takeIf { it >= 0 } }.count() }
        if (found == 0 && current.contains(old)) return "old_text must lie inside one section's entries: leave out " +
            "section headings and markers and copy only the entry line(s) to change, then retry."
        return "old_text must match exactly once inside one section; found ${if (found == 0) "0" else "more than 1"} " +
            "matches. Read the latest staged content with memory_read and copy an exact, unique entry line " +
            "(include more of the line if ambiguous), or name its section."
    }
    val match = if (old.isEmpty() || !current.contains(old)) "0" else "more than 1"
    return "old_text must match exactly once; found $match matches. Read the latest staged content with " +
        "memory_read or skill_read and copy an exact, unique span (include more surrounding text if ambiguous)."
}

private fun skillReadRequired(name: String, path: String) =
    "Read the current file first: action=skill_read, arguments=" +
        JSONObject().put("name",name).put("path",path).toString() + "; then retry the edit."
