package com.ai.assistance.operit.features.orbit.modules

import android.content.Context
import android.os.Build
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.UUID

/**
 * Orbit's installed native modules. Each version is unpacked, checked, into its own read-only
 * folder under the app's no-backup files; a small pointer names the one in use, switched only once
 * the new one is complete. Nothing is downloaded or loaded unless the user asks for the module.
 */
class NativeModuleStore private constructor(private val context: Context) {
    data class Installed(val manifest: NativeModuleManifest, val dir: File, val enabled: Boolean)

    sealed class LoadResult {
        data class Loaded(val dir: File, val manifest: NativeModuleManifest) : LoadResult()
        data class Failed(val reason: String) : LoadResult()
    }

    private val root = File(context.noBackupFilesDir, "orbit-modules")
    private val prefs = context.getSharedPreferences("orbit_native_modules", Context.MODE_PRIVATE)
    private val _changes = MutableStateFlow(0)
    /** Bumped whenever a module is installed, removed, enabled or disabled. */
    val changes: StateFlow<Int> = _changes

    private val trust = NativeModuleTrust.release
    /** Only the CPU this process runs as: a phone may also run another, but this process cannot load it. */
    private val abis: List<String> = listOf(processAbi(context))
    /** Checked manifests by module, for the version folder they were read from. */
    private val checkedCache = HashMap<String, Pair<String, NativeModuleManifest?>>()

    fun installed(id: String): Installed? {
        val dir = currentDir(id) ?: return null
        val manifest = synchronized(checkedCache) {
            checkedCache[id]?.takeIf { it.first == dir.name }?.second
                ?: runCatching { readChecked(id, dir).manifest }.getOrNull()
                    .also { checkedCache[id] = dir.name to it }
        } ?: return null
        return Installed(manifest, dir, prefs.getBoolean("enabled.$id", true))
    }

    fun isUsable(id: String): Boolean = installed(id)?.enabled == true

    fun setEnabled(id: String, enabled: Boolean) {
        prefs.edit().putBoolean("enabled.$id", enabled).apply()
        _changes.value++
    }

    /**
     * Installs [file] (call off the main thread); the message says what happened, for the user.
     * A download names the module and version it asked for: a signed file that is another one
     * (both modules share the key) is refused instead of installed and turned on.
     */
    @Synchronized
    fun install(file: File, expectedId: String? = null, expectedVersionCode: Long? = null): Result<NativeModuleManifest> = runCatching {
        val checked = NativeModuleVerifier.check(file, trust, abis, Build.VERSION.SDK_INT)
        val manifest = checked.manifest
        if (expectedId != null && manifest.id != expectedId) {
            throw NativeModuleVerifier.Rejected("This file is ${manifest.id}, not the asked-for $expectedId; Orbit does not know it here")
        }
        if (expectedVersionCode != null && manifest.versionCode != expectedVersionCode) {
            throw NativeModuleVerifier.Rejected("This file is version ${manifest.versionCode}, not the listed $expectedVersionCode; Orbit does not know it here")
        }
        installed(manifest.id)?.manifest?.let { current ->
            if (manifest.versionCode < current.versionCode) {
                throw NativeModuleVerifier.Rejected("Version ${manifest.version} is older than the installed ${current.version}")
            }
        }
        val moduleRoot = File(root, manifest.id).apply { mkdirs() }
        val dir = File(moduleRoot, "${manifest.versionCode}-${UUID.randomUUID().toString().take(8)}")
        check(dir.mkdirs()) { "Could not make the module folder" }
        try {
            NativeModuleVerifier.extract(file, checked, dir)
            File(dir, NativeModuleVerifier.MANIFEST).writeBytes(checked.manifestBytes)
            File(dir, NativeModuleVerifier.SIGNATURE).writeBytes(checked.signature)
            dir.walkBottomUp().forEach { it.setReadOnly() }
            val pointer = File(moduleRoot, "current.tmp")
            pointer.writeText(dir.name)
            check(pointer.renameTo(File(moduleRoot, "current"))) { "Could not switch to the new version" }
        } catch (e: Throwable) {
            dir.makeWritable()
            dir.deleteRecursively()
            throw e
        }
        prefs.edit().putBoolean("enabled.${manifest.id}", true).apply()
        prune(moduleRoot, keep = dir.name)
        _changes.value++
        AppLogger.i(TAG, "Installed ${manifest.id} ${manifest.version}")
        manifest
    }

    /** Removes [id]; a copy loaded in a running process stays usable there until it ends. */
    @Synchronized
    fun uninstall(id: String) {
        val moduleRoot = File(root, id)
        File(moduleRoot, "current").delete()
        synchronized(checkedCache) { checkedCache.remove(id) }
        moduleRoot.listFiles()?.forEach { it.makeWritable(); it.deleteRecursively() }
        moduleRoot.delete()
        prefs.edit().remove("enabled.$id").apply()
        _changes.value++
    }

    /**
     * Loads [id]'s libraries into this process, in their order, after checking every file again.
     * A process loads a module once; a newer version installed since is used after a restart.
     */
    fun load(id: String): LoadResult = synchronized(loaded) {
        loaded[id]?.let { return it }
        val result = runCatching {
            val dir = currentDir(id) ?: return LoadResult.Failed("Module $id is not installed")
            if (!prefs.getBoolean("enabled.$id", true)) return LoadResult.Failed("Module $id is turned off")
            val manifest = readChecked(id, dir).manifest
            NativeModuleVerifier.recheck(dir, manifest)
            // Loaded by the very paths just checked: [dir] is already its real path (no links).
            manifest.libraries.forEach { System.load(File(dir, it).absolutePath) }
            LoadResult.Loaded(dir, manifest)
        }.getOrElse { e ->
            AppLogger.e(TAG, "Could not load $id", e)
            LoadResult.Failed(e.message ?: e.javaClass.simpleName)
        }
        if (result is LoadResult.Loaded) loaded[id] = result
        result
    }

    /** The version this process runs when it is older than the installed one, so a restart is due. */
    fun needsRestart(id: String): Boolean {
        val running = synchronized(loaded) { loaded[id] as? LoadResult.Loaded } ?: return false
        return running.dir != currentDir(id)
    }

    /**
     * The version folder in use, by its real path. A folder that is a link, or sits under one
     * inside the store, is not one this store unpacked and is not used. (Whoever can write the
     * app's files as the app can run code as the app anyway; this keeps out what slipped in.)
     */
    private fun currentDir(id: String): File? {
        val moduleRoot = File(root, id)
        val name = runCatching { File(moduleRoot, "current").readText().trim() }.getOrNull() ?: return null
        if (name.isEmpty() || name.contains('/') || name.contains("..")) return null
        val dir = File(moduleRoot, name).takeIf { it.isDirectory } ?: return null
        val real = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        val expected = runCatching { File(File(root.canonicalFile, id), name) }.getOrNull() ?: return null
        return real.takeIf { it == expected }
    }

    private fun readChecked(id: String, dir: File): NativeModuleVerifier.Checked {
        val checked = NativeModuleVerifier.checkManifest(
            File(dir, NativeModuleVerifier.MANIFEST).readBytes(),
            File(dir, NativeModuleVerifier.SIGNATURE).readBytes(),
            trust, abis, Build.VERSION.SDK_INT,
        )
        if (checked.manifest.id != id) throw NativeModuleVerifier.Rejected("The folder of $id holds ${checked.manifest.id}")
        return checked
    }

    /** Keeps the version in use and the one before it; older ones go. */
    private fun prune(moduleRoot: File, keep: String) {
        val versions = moduleRoot.listFiles { f -> f.isDirectory }?.sortedByDescending { it.lastModified() } ?: return
        versions.filter { it.name != keep }.drop(1).forEach { it.makeWritable(); it.deleteRecursively() }
    }

    private fun File.makeWritable() {
        walkBottomUp().forEach { it.setWritable(true) }
    }

    companion object {
        private const val TAG = "NativeModules"
        private val loaded = HashMap<String, LoadResult>()

        /** The ABI this process runs as, from where Android put the app's own libraries. */
        fun processAbi(context: Context): String {
            val dir = context.applicationInfo.nativeLibraryDir.orEmpty().substringAfterLast('/')
            val fromDir = when (dir) {
                "arm64" -> "arm64-v8a"
                "arm" -> "armeabi-v7a"
                "x86_64" -> "x86_64"
                "x86" -> "x86"
                else -> null
            }
            if (fromDir != null) return fromDir
            val wanted = if (android.os.Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
            return wanted.firstOrNull() ?: Build.SUPPORTED_ABIS.first()
        }

        @Volatile private var instance: NativeModuleStore? = null

        fun get(context: Context): NativeModuleStore =
            instance ?: synchronized(this) { instance ?: NativeModuleStore(context.applicationContext).also { instance = it } }
    }
}
