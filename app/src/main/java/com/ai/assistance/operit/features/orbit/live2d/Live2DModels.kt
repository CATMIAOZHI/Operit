package com.ai.assistance.operit.features.orbit.live2d

import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipInputStream

data class Live2DModel(val id: String, val name: String, val modelJson: File)

/** Synchronous file operations. Call on an IO dispatcher. */
class Live2DModels(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val root = File(context.filesDir, "orbit/live2d")

    fun importZip(uri: Uri): Live2DModel = importModel { copy ->
        val input = requireNotNull(resolver.openInputStream(uri)) { OrbitModuleText.get(R.string.orbit_live2d_msg_open_zip) }
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                copy.entry(entry.name, if (entry.isDirectory) null else zip)
                if (entry.isDirectory) require(zip.read() == -1) { OrbitModuleText.get(R.string.orbit_live2d_msg_zip_dir) }
            }
        }
    }

    fun importDirectory(dir: File): Live2DModel = importModel { copy ->
        val source = dir.canonicalFile
        require(source.isDirectory && !root.canonicalFile.toPath().startsWith(source.toPath())) {
            OrbitModuleText.get(R.string.orbit_live2d_msg_pick_own_dir)
        }
        fun visit(directory: File) {
            Files.newDirectoryStream(directory.toPath()).use { entries ->
                for (path in entries) {
                    require(!Files.isSymbolicLink(path)) { OrbitModuleText.get(R.string.orbit_live2d_msg_no_links) }
                    val file = path.toFile()
                    val name = file.relativeTo(source).invariantSeparatorsPath
                    if (file.isDirectory) {
                        copy.entry(name, null)
                        visit(file)
                    } else {
                        require(file.isFile) { OrbitModuleText.get(R.string.orbit_live2d_msg_unsupported_file) }
                        file.inputStream().use { copy.entry(name, it) }
                    }
                }
            }
        }
        visit(source)
    }

    /** Copy the selected SAF tree immediately, without retaining a URI permission. */
    fun importDirectoryTree(uri: Uri): Live2DModel = importModel { copy ->
        require(DocumentsContract.isTreeUri(uri)) { OrbitModuleText.get(R.string.orbit_live2d_msg_pick_dir) }
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        fun visit(id: String, prefix: String) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, id)
            val folders = mutableListOf<Pair<String, String>>()
            val cursor = requireNotNull(resolver.query(children, columns, null, null, null)) {
                OrbitModuleText.get(R.string.orbit_live2d_msg_read_dir)
            }
            cursor.use {
                val idColumn = it.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                val nameColumn = it.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                val mimeColumn = it.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                while (it.moveToNext()) {
                    val child = requireNotNull(it.getString(idColumn))
                    val name = requireNotNull(it.getString(nameColumn))
                    require(name.isNotEmpty() && '/' !in name && name != "." && name != "..") { OrbitModuleText.get(R.string.orbit_live2d_msg_bad_name) }
                    val path = prefix + name
                    if (it.getString(mimeColumn) == Document.MIME_TYPE_DIR) {
                        copy.entry(path, null)
                        folders += child to "$path/"
                    } else {
                        val file = DocumentsContract.buildDocumentUriUsingTree(uri, child)
                        requireNotNull(resolver.openInputStream(file)) { OrbitModuleText.get(R.string.orbit_live2d_msg_read_file, name) }
                            .use { input -> copy.entry(path, input) }
                    }
                }
            }
            for ((child, path) in folders) visit(child, path)
        }
        visit(DocumentsContract.getTreeDocumentId(uri), "")
    }

    fun list(): List<Live2DModel> = root.list().orEmpty().mapNotNull(::get).sortedBy { it.name }

    fun get(id: String): Live2DModel? {
        val dir = directory(id) ?: return null
        return runCatching {
            val relative = File(dir, INDEX).readText()
            val file = dir.child(relative)
            if (file.isFile && relative.endsWith(SUFFIX, true)) model(id, file) else null
        }.getOrNull()
    }

    fun delete(id: String): Boolean = directory(id)?.deleteRecursively() ?: false

    private fun directory(id: String): File? {
        if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return null
        return File(root, id).takeIf { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
    }

    private fun model(id: String, file: File) = Live2DModel(id, file.name.dropLast(SUFFIX.length), file)

    private fun importModel(extract: (Copy) -> Unit): Live2DModel {
        val id = UUID.randomUUID().toString()
        val stage = File(root, ".$id")
        check(stage.mkdirs()) { OrbitModuleText.get(R.string.orbit_live2d_msg_make_dir) }
        try {
            val copy = Copy(stage)
            extract(copy)
            val relative = requireNotNull(copy.json) { OrbitModuleText.get(R.string.orbit_live2d_msg_no_model_json) }
            ModelFiles(File(stage, relative))
            File(stage, INDEX).writeText(relative)
            val target = File(root, id)
            check(stage.renameTo(target)) { OrbitModuleText.get(R.string.orbit_live2d_msg_save) }
            return model(id, File(target, relative))
        } finally {
            if (stage.exists()) stage.deleteRecursively()
        }
    }

    private class Copy(val stage: File) {
        var json: String? = null
        private val buffer = ByteArray(64 * 1024)
        private var total = 0L
        private var count = 0

        fun entry(name: String, input: InputStream?) {
            require(++count <= 4096) { OrbitModuleText.get(R.string.orbit_live2d_msg_too_many) }
            val path = name.removeSuffix("/").removePrefix("./")
            if (path == "." && input == null) return
            require(path.substringBefore('/') != INDEX) { OrbitModuleText.get(R.string.orbit_live2d_msg_name_clash) }
            val file = stage.child(path)
            if (input == null) {
                require(file.mkdirs() || file.isDirectory) { OrbitModuleText.get(R.string.orbit_live2d_msg_dir_clash) }
                return
            }
            file.parentFile?.mkdirs()
            require(file.createNewFile()) { OrbitModuleText.get(R.string.orbit_live2d_msg_duplicate) }
            if (path.endsWith(SUFFIX, true)) {
                require(json == null) { OrbitModuleText.get(R.string.orbit_live2d_msg_one_model) }
                json = path
            }
            file.outputStream().use { out ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    require(total <= 200L * 1024 * 1024) { OrbitModuleText.get(R.string.orbit_live2d_msg_too_large) }
                    out.write(buffer, 0, n)
                }
            }
        }
    }

    private companion object {
        const val INDEX = ".orbit-model"
        const val SUFFIX = ".model3.json"
    }
}

private fun File.child(path: String): File {
    require(path.length in 1..1024 && path.none { it == '\\' || it == ':' || it == '\u0000' } &&
        path.count { it == '/' } < 32 && path.split('/').none { it == ".." || it == "." || it.isEmpty() }
    ) { OrbitModuleText.get(R.string.orbit_live2d_msg_bad_path) }
    val file = File(this, path).canonicalFile
    require(file.path.startsWith(canonicalPath + File.separator)) { OrbitModuleText.get(R.string.orbit_live2d_msg_outside) }
    return file
}

internal fun File.readModelJson(): JSONObject {
    require(length() in 1..8L * 1024 * 1024) { OrbitModuleText.get(R.string.orbit_live2d_msg_json_size, name) }
    return JSONObject(readText())
}

internal fun JSONArray.objects() = List(length()) { getJSONObject(it) }
private fun JSONArray.strings() = List(length()) { getString(it) }

/** The same resolver validates imports and supplies the exact bytes used at runtime. */
internal class ModelFiles(file: File) {
    private val dir = requireNotNull(file.parentFile)
    private val json = file.readModelJson()
    private val refs = json.getJSONObject("FileReferences")
    private fun resolve(path: String) = dir.child(path.removePrefix("./")).also {
        require(it.isFile && it.length() > 0) { OrbitModuleText.get(R.string.orbit_live2d_msg_missing_file, it.name) }
    }

    val moc = resolve(refs.getString("Moc")).also {
        require(it.name.endsWith(".moc3", true) && it.length() <= 64L * 1024 * 1024) { OrbitModuleText.get(R.string.orbit_live2d_msg_bad_moc) }
    }
    val textures = refs.getJSONArray("Textures").strings().also {
        require(it.size in 1..32) { OrbitModuleText.get(R.string.orbit_live2d_msg_texture_count) }
    }.map(::resolve)
    val physics = if (refs.has("Physics")) resolve(refs.getString("Physics")) else null
    val pose = if (refs.has("Pose")) resolve(refs.getString("Pose")) else null
    val expressions = (if (refs.has("Expressions")) refs.getJSONArray("Expressions") else JSONArray()).objects().associate {
        it.getString("Name") to resolve(it.getString("File"))
    }
    data class Motion(val file: File, val fadeIn: Float, val fadeOut: Float)

    val motions = (if (refs.has("Motions")) refs.getJSONObject("Motions") else JSONObject()).let { groups ->
        groups.keys().asSequence().associateWith { group ->
            groups.getJSONArray(group).objects().map {
                Motion(resolve(it.getString("File")), it.optDouble("FadeInTime", -1.0).toFloat(),
                    it.optDouble("FadeOutTime", -1.0).toFloat())
            }
        }
    }
    val hits = json.optJSONArray("HitAreas")?.objects().orEmpty().map {
        it.getString("Id") to it.getString("Name")
    }
    fun parameters(group: String): Array<String> = json.optJSONArray("Groups")?.objects()
        ?.firstOrNull { it.optString("Name") == group }?.getJSONArray("Ids")?.strings().orEmpty().toTypedArray()

    fun info(canvas: FloatArray): String = JSONObject()
        .put("width", canvas[0].toDouble()).put("height", canvas[1].toDouble())
        .put("motions", JSONObject(motions.mapValues { it.value.size }))
        .put("expressions", JSONArray(expressions.keys))
        .put("hitAreas", JSONArray(hits.map { it.second })).toString()
}
