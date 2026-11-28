package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.core.tools.FileOperationData
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import java.io.File

/**
 * delete_file on a path inside an Orbit's folder. Orbit deletes its notes and files with the app's
 * own delete_file; this keeps that to the files Orbit manages (people and group notes, the daily
 * log, the lessons book, settings files, files/...), keeps the people/group INDEX.md current, and
 * refuses Orbit's internal data. Deleting is permanent: there is no recycle bin.
 */
object OrbitFolderGuard {

    /**
     * Where [path] falls under the Orbit folders: the Orbit's id and the short path inside it.
     * [dotted] when the path has a "." or ".." part, whose meaning a link inside can change, or a
     * backslash, which Android keeps in a file name but Orbit's paths read as a folder break.
     */
    private data class Place(val orbitId: String?, val shortPath: String, val dotted: Boolean)

    private fun place(base: File, path: String): Place? {
        val raw = path.trim().removePrefix("file://")
        if (raw.isEmpty()) return null
        val file = File(raw)
        if (!file.isAbsolute) return null
        val dotted = (File.separatorChar != '\\' && '\\' in raw) ||
            raw.split('/', File.separatorChar).any { it == "." || it == ".." }
        val candidates = listOf(base.absoluteFile.normalize() to file.absoluteFile.normalize()) +
            listOfNotNull(runCatching { base.canonicalFile to file.canonicalFile }.getOrNull())
        for ((root, target) in candidates) {
            val rel = target.relativeToOrNull(root)?.invariantSeparatorsPath ?: continue
            if (rel == ".." || rel.startsWith("../")) continue
            if (rel.isEmpty()) return Place(null, "", dotted)
            return Place(rel.substringBefore('/'), rel.substringAfter('/', ""), dotted)
        }
        return null
    }

    /**
     * Handles delete_file when its path is inside an Orbit folder; null when it is not (the app's
     * own delete runs then).
     */
    suspend fun deleteFile(context: Context, tool: AITool): ToolResult? =
        deleteFile(File(context.applicationContext.filesDir, "orbit"), tool) { OrbitFiles.of(context, it) }

    /** [deleteFile] for the Orbit folders under [base], each Orbit's files from [filesOf]. */
    internal suspend fun deleteFile(base: File, tool: AITool, filesOf: (String) -> OrbitFiles): ToolResult? {
        // Same routing as the app's delete_file: only "linux" and "repo:..." go elsewhere; anything
        // else deletes on Android, so it is checked here.
        val environment = tool.parameters.find { it.name == "environment" }?.value
        if (environment?.lowercase() == "linux" || environment?.startsWith("repo:", ignoreCase = true) == true) return null
        val path = tool.parameters.find { it.name == "path" }?.value.orEmpty()
        val place = place(base, path) ?: return null
        val recursive = tool.parameters.find { it.name == "recursive" }?.value?.trim()?.toBoolean() ?: false

        fun result(ok: Boolean, details: String) = ToolResult(
            toolName = tool.name,
            success = ok,
            result = FileOperationData(operation = "delete", env = "android", path = path, successful = ok, details = details),
            error = if (ok) "" else details,
        )

        val orbitId = place.orbitId ?: return result(false, "This is the folder of all Orbits; it cannot be deleted.")
        if (place.dotted) return result(false, "Nothing was deleted: write the full path with / only, without \".\" or \"..\" parts.")
        // A linked Orbit folder (or a linked folder of all Orbits) is not trusted as a place to delete in.
        val orbitDir = File(base, orbitId)
        val trusted = runCatching {
            !java.nio.file.Files.isSymbolicLink(base.toPath()) && !java.nio.file.Files.isSymbolicLink(orbitDir.toPath()) &&
                orbitDir.toPath().toRealPath().parent == base.toPath().toRealPath()
        }.getOrDefault(false)
        if (!trusted) return result(false, "Nothing was deleted: $path is not in a real Orbit folder.")
        val short = place.shortPath
        if (short.isEmpty()) return result(false, "This is the whole Orbit folder; it cannot be deleted.")
        val refused = refusal(short)
        if (refused != null) return result(false, refused)

        val target = File(path.trim().removePrefix("file://"))
        val files = filesOf(orbitId)
        return try {
            if (target.isDirectory) {
                val count = files.deleteFolder(short, recursive)
                result(true, "Deleted the folder $short and the $count file(s) in it for good (there is no recycle bin).")
            } else {
                val deleted = files.delete(short)
                result(true, "Deleted $deleted for good (there is no recycle bin).")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            result(false, e.message ?: e.toString())
        }
    }

    /**
     * After write_file, edit_file, create_file or apply_file ran on [tool]'s path: when that is a person
     * or circle note of an Orbit, its INDEX.md is rebuilt. Rebuilding is harmless when the write failed.
     */
    suspend fun afterWrite(context: Context, tool: AITool) {
        val (orbitId, shortPath) = writtenOrbitFile(context, tool) ?: return
        if (!OrbitFiles.isPeopleNote(shortPath)) return
        runCatching { OrbitFiles.of(context, orbitId).changedOutside(shortPath) }
    }

    /**
     * The Orbit and short path a file tool's path lands on, where it really leads (".." and links
     * resolved), when that is a file of an Orbit that exists; null for anywhere else.
     */
    private suspend fun writtenOrbitFile(context: Context, tool: AITool): Pair<String, String>? {
        val environment = tool.parameters.find { it.name == "environment" }?.value
        if (environment?.lowercase() == "linux" || environment?.startsWith("repo:", ignoreCase = true) == true) return null
        return orbitFileAt(context, tool.parameters.find { it.name == "path" }?.value ?: return null)
    }

    /** [writtenOrbitFile] for an Android [path]. */
    private suspend fun orbitFileAt(context: Context, path: String): Pair<String, String>? {
        val raw = path.trim().removePrefix("file://")
        if (raw.isEmpty() || !File(raw).isAbsolute) return null
        val rel = runCatching {
            File(raw).canonicalFile.relativeToOrNull(File(context.applicationContext.filesDir, "orbit").canonicalFile)
        }.getOrNull()?.invariantSeparatorsPath ?: return null
        if (rel.isEmpty() || rel == ".." || rel.startsWith("../")) return null
        val orbitId = rel.substringBefore('/')
        val shortPath = rel.substringAfter('/', "")
        val orbits = com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).current().orbits
        if (shortPath.isEmpty() || orbits.none { it.id == orbitId }) return null
        return orbitId to shortPath
    }

    /**
     * The Orbit and short path of a notebook every chat carries in full (LESSONS.md...) at [path], an
     * Android path a file tool writes; null for anywhere else.
     */
    suspend fun promptFileAt(context: Context, path: String): Pair<String, String>? {
        val (orbitId, shortPath) = orbitFileAt(context, path) ?: return null
        val p = runCatching { OrbitFiles.normalize(shortPath) }.getOrNull() ?: return null
        return if (OrbitFiles.promptCap(p) == null) null else orbitId to p
    }

    /**
     * Before a file tool writes (write_file, edit_file, create_file, apply_file, make_directory, or the
     * destination of move_file and copy_file, and what move_file takes away): a change in an Orbit's
     * tasks/, or to a folder holding one (an Orbit's folder, the folder of all Orbits), is refused,
     * since those files are copies the app rebuilds from the tasks. [paths] names the parameters holding
     * the paths to check, [environments] the ones naming where they are, first found first. Null lets the
     * tool go on. Reads the file system.
     */
    fun refuseWrite(context: Context, tool: AITool, paths: List<String> = listOf("path"),
        environments: List<String> = listOf("environment")): ToolResult? =
        refuseWrite(File(context.applicationContext.filesDir, "orbit"), tool, paths, environments)

    internal fun refuseWrite(base: File, tool: AITool, paths: List<String> = listOf("path"),
        environments: List<String> = listOf("environment")): ToolResult? {
        val environment = environments.firstNotNullOfOrNull { name -> tool.parameters.find { it.name == name }?.value }
        if (environment?.lowercase() == "linux" || environment?.startsWith("repo:", ignoreCase = true) == true) return null
        val path = paths.mapNotNull { name -> tool.parameters.find { it.name == name }?.value }
            .firstOrNull { inTaskCopies(base, it) } ?: return null
        val details = "Nothing was written: tasks/ holds read-only copies of your tasks that the app rebuilds, " +
            "so editing them changes no task. Change the task with orbit_task update; for a small change use " +
            "instruction_old and instruction_new (or script_old and script_new)."
        return ToolResult(
            toolName = tool.name,
            success = false,
            result = FileOperationData(operation = "write", env = "android", path = path, successful = false, details = details),
            error = details,
        )
    }

    /**
     * Whether [path] is in an Orbit's tasks/ or is a folder holding one (an Orbit's folder, the folder
     * of all Orbits or any folder above it), as written or where it really leads (links resolved).
     */
    private fun inTaskCopies(base: File, path: String): Boolean {
        val raw = path.trim().removePrefix("file://")
        if (raw.isEmpty() || !File(raw).isAbsolute) return false
        val file = File(raw)
        val candidates = listOf(base.absoluteFile.normalize() to file.absoluteFile.normalize()) +
            listOfNotNull(runCatching { base.canonicalFile to file.canonicalFile }.getOrNull())
        return candidates.any { (root, target) ->
            // A folder above the folder of all Orbits holds every tasks/ too.
            val above = root.relativeToOrNull(target)?.invariantSeparatorsPath
            if (above != null && above != ".." && !above.startsWith("../")) return@any true
            val rel = target.relativeToOrNull(root)?.invariantSeparatorsPath ?: return@any false
            if (rel == ".." || rel.startsWith("../")) return@any false
            if ('/' !in rel) return@any true
            val short = rel.substringAfter('/', "")
            short == OrbitFiles.TASKS || short.startsWith("${OrbitFiles.TASKS}/")
        }
    }

    /** Why delete_file may not remove [short]; null when it may. */
    private fun refusal(short: String): String? {
        val p = runCatching { OrbitFiles.normalize(short) }.getOrNull()
            ?: return "$short is Orbit's internal data; delete_file cannot remove it."
        return when {
            p.equals("user.md", true) || p.equals("memory/memory.md", true) ->
                if (p.equals("user.md", true)) "user.md cannot be deleted. Change it with memory_review manage action=memory_change, target=user."
                else "memory.md cannot be deleted. Change it with memory_review notes."
            p.equals("SOUL.md", true) || p.equals("IDENTITY.md", true) ->
                "$p cannot be deleted. Change it with orbit_soul action=update, file=${if (p.equals("SOUL.md", true)) "soul" else "identity"} (read it first)."
            p.startsWith("docs/") || p == "docs" ->
                "docs/ is Orbit's read-only handbook; it cannot be deleted."
            p == OrbitFiles.TASKS || p.startsWith("${OrbitFiles.TASKS}/") ->
                "tasks/ holds read-only copies of your tasks that the app keeps; to remove a task, use orbit_task cancel."
            OrbitFiles.isIndex(p) ->
                "INDEX.md is kept by the app. Delete the person or group note instead; the index updates itself."
            p == "files" -> "files/ itself cannot be deleted; delete the files or folders inside it."
            p == OrbitFiles.WORKSPACE -> "workspace/ itself cannot be deleted; delete the files or folders inside it."
            p.startsWith("files/") || OrbitFiles.isWorkspace(p) || OrbitFiles.allowed(p) -> null
            else -> "$p is Orbit's internal data; delete_file cannot remove it. Only Orbit's notes " +
                "(memory/people, memory/groups, the daily log, LESSONS.md and the other settings files), " +
                "files/ and workspace/ can be deleted."
        }
    }
}
