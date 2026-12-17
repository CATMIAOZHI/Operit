package com.ai.assistance.operit.features.orbit.proxy

import android.content.Context
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.security.SecureRandom

/** The user's proxy choices and the proxy's own secrets (its ports and a password per part of Orbit). */
class OrbitProxySettings private constructor(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val appContext = context.applicationContext
    private val json by lazy { OrbitProxyEngine.json }
    private val mapSerializer by lazy { MapSerializer(String.serializer(), String.serializer()) }

    val enabled: Boolean
        get() = prefs.getBoolean("enabled", false)

    /** Saves the switch to disk; false when it could not be written (nothing changed then). */
    fun saveEnabled(value: Boolean): Boolean = commitOrRestore("enabled") { it.putBoolean("enabled", value) }

    /**
     * Writes [key] and waits for the disk. A failed write already changed the value in memory
     * (and the next write of anything would carry it to disk), so the value before, exactly as
     * it was, or its absence, is put back.
     */
    private fun commitOrRestore(vararg keys: String, write: (android.content.SharedPreferences.Editor) -> Unit): Boolean {
        val all = prefs.all
        val before = keys.associateWith { all[it] }
        val editor = prefs.edit()
        write(editor)
        if (editor.commit()) return true
        prefs.edit().apply {
            before.forEach { (key, value) ->
                when (value) {
                    null -> remove(key)
                    is Boolean -> putBoolean(key, value)
                    is String -> putString(key, value)
                    is Int -> putInt(key, value)
                    is Long -> putLong(key, value)
                    is Float -> putFloat(key, value)
                    else -> remove(key)
                }
            }
        }.commit()
        return false
    }

    var subscriptionUrl: String
        get() = prefs.getString("subscription_url", "").orEmpty()
        set(value) { prefs.edit().putString("subscription_url", value).apply() }

    var sourceUpdatedAt: Long
        get() = prefs.getLong("source_updated_at", 0L)
        set(value) { prefs.edit().putLong("source_updated_at", value).apply() }

    /** The subscription's `subscription-userinfo` header (traffic used and left, expiry); empty when unknown. */
    var subscriptionInfo: String
        get() = prefs.getString("subscription_info", "").orEmpty()
        set(value) { prefs.edit().putString("subscription_info", value).apply() }

    /**
     * The profile's name, as FlClash's label: the one the user gave, else the file name the
     * subscription sent with it (Content-Disposition), else the imported file's; empty when none
     * (the page then shows the address's host).
     */
    var profileLabel: String
        get() = prefs.getString("profile_label", "").orEmpty()
        set(value) { prefs.edit().putString("profile_label", value.trim()).commit() }

    var plan: OrbitProxyPlan
        get() = prefs.getString("plan", null)?.let { runCatching { json.decodeFromString(OrbitProxyPlan.serializer(), it) }.getOrNull() }
            ?: OrbitProxyPlan()
        set(value) { prefs.edit().putString("plan", json.encodeToString(OrbitProxyPlan.serializer(), value)).apply() }

    /** False when saved rules exist but cannot be read; the proxy then stays closed rather than run without them. */
    val planReadable: Boolean
        get() = prefs.getString("plan", null)?.let { saved ->
            runCatching { json.decodeFromString(OrbitProxyPlan.serializer(), saved) }.isSuccess
        } ?: true

    /**
     * False when picked nodes were saved but cannot be read. The proxy then stays closed: each
     * group would fall back to its first entry, which may be DIRECT.
     */
    val selectionReadable: Boolean
        get() = prefs.getString("selection", null)?.let { saved ->
            runCatching { json.decodeFromString(mapSerializer, saved) }.isSuccess
        } ?: true

    /** The node picked in each selectable group, kept across restarts. */
    val selection: Map<String, String>
        get() = prefs.getString("selection", null)?.let { runCatching { json.decodeFromString(mapSerializer, it) }.getOrNull() }
            ?: emptyMap()

    /** Saves the picked nodes to disk; false when they could not be written. */
    fun saveSelection(value: Map<String, String>): Boolean =
        commitOrRestore("selection", SELECTION_BEFORE, SELECTION_PENDING) {
            it.putString("selection", json.encodeToString(mapSerializer, value))
                .remove(SELECTION_BEFORE).remove(SELECTION_PENDING)
        }

    /**
     * A pick being tried: until [confirmSelection], the choice before it (exactly as saved, or
     * none) is kept beside it, on disk, in the same write. A start that finds one pending goes
     * back to that choice first ([rollbackSelection]); a pick is never trusted just because the
     * app stopped before it was confirmed.
     */
    fun beginSelection(value: Map<String, String>): Boolean {
        val before = prefs.getString("selection", null)
        return commitOrRestore("selection", SELECTION_BEFORE, SELECTION_PENDING) {
            it.putString("selection", json.encodeToString(mapSerializer, value)).putBoolean(SELECTION_PENDING, true)
            if (before == null) it.remove(SELECTION_BEFORE) else it.putString(SELECTION_BEFORE, before)
        }
    }

    /** The pick in [beginSelection] runs: it is the choice now. */
    fun confirmSelection(): Boolean =
        commitOrRestore(SELECTION_BEFORE, SELECTION_PENDING) { it.remove(SELECTION_BEFORE).remove(SELECTION_PENDING) }

    /** Puts back the choice from before a pick that was not confirmed. */
    fun rollbackSelection(): Boolean {
        val before = prefs.getString(SELECTION_BEFORE, null)
        return commitOrRestore("selection", SELECTION_BEFORE, SELECTION_PENDING) {
            if (before == null) it.remove("selection") else it.putString("selection", before)
            it.remove(SELECTION_BEFORE).remove(SELECTION_PENDING)
        }
    }

    /** A pick was begun and neither confirmed nor taken back. */
    val selectionPending: Boolean get() = prefs.getBoolean(SELECTION_PENDING, false)

    /** The SSH files Orbit put into Ubuntu, by path, with the SHA-256 of each version written. */
    val sshFiles: Map<String, List<String>>
        get() = prefs.getString(SSH_FILES, null).orEmpty().split('\n').filter { '=' in it }.associate { line ->
            line.substringBefore('=') to line.substringAfter('=').split(',').filter { it.isNotEmpty() }
        }

    fun saveSshFiles(value: Map<String, List<String>>): Boolean = commitOrRestore(SSH_FILES) {
        if (value.isEmpty()) it.remove(SSH_FILES)
        else it.putString(SSH_FILES, value.entries.joinToString("\n") { (path, hashes) -> "$path=${hashes.joinToString(",")}" })
    }

    /** The proxy's login port; the browsers' door is the next one. Kept, so a restart uses the same. */
    val port: Int
        @Synchronized get() {
            val saved = prefs.getInt("port", 0)
            if (saved in 1024..65534) return saved
            return newPort()
        }

    @Synchronized
    fun newPort(): Int {
        val port = 20_000 + SecureRandom().nextInt(20_000) * 2
        prefs.edit().putInt("port", port).commit()
        return port
    }

    /** One random password for each login, made once. */
    val users: Map<String, String>
        @Synchronized get() {
            val saved = prefs.getString("users", null)?.let { runCatching { json.decodeFromString(mapSerializer, it) }.getOrNull() }.orEmpty()
            val names = OrbitNet.Feature.entries.map { it.user } + OrbitProxyProfile.PROBE_USER
            if (names.all { saved[it]?.length == 32 }) return saved.filterKeys { it in names }
            val random = SecureRandom()
            val alphabet = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            val made = names.associateWith { saved[it]?.takeIf { p -> p.length == 32 } ?: String(CharArray(32) { alphabet[random.nextInt(alphabet.length)] }) }
            prefs.edit().putString("users", json.encodeToString(mapSerializer, made)).commit()
            return made
        }

    /** The subscription or profile as last downloaded or imported, in the proxy's home. */
    val source: File get() = File(OrbitProxyEngine.home(appContext), SOURCE)

    /** A subscription is there, or a new one waiting for the next start. */
    val hasSource: Boolean
        get() = (source.isFile && source.length() > 0) || File(source.parentFile, OrbitProxyEngine.NEXT).isFile

    /**
     * Keeps [bytes] as the subscription to use from the next start (the old one stays if it fails),
     * shown with its [url] (empty for a file), [info] and [label]. The address, usage, name and
     * time of the one running are kept aside (once, however many wait after it) for [sourceKept].
     */
    fun saveSource(bytes: ByteArray, url: String, info: String, label: String) {
        if (!prefs.contains(PREV_URL)) {
            prefs.edit().putString(PREV_URL, subscriptionUrl).putString(PREV_INFO, subscriptionInfo)
                .putString(PREV_LABEL, profileLabel).putLong(PREV_AT, sourceUpdatedAt).commit()
        }
        OrbitProxyEngine.saveNext(appContext, bytes)
        prefs.edit().putString("subscription_url", url).putString("subscription_info", info)
            .putString("profile_label", label.trim()).putLong("source_updated_at", System.currentTimeMillis()).commit()
    }

    /** The waiting subscription runs now: what was kept aside for it goes. */
    fun sourceTaken() {
        if (prefs.contains(PREV_URL)) prefs.edit().remove(PREV_URL).remove(PREV_INFO).remove(PREV_LABEL).remove(PREV_AT).commit()
    }

    /** The waiting subscription failed and the one before runs on: its address, usage and name come back. */
    fun sourceKept() {
        if (!prefs.contains(PREV_URL)) return
        prefs.edit()
            .putString("subscription_url", prefs.getString(PREV_URL, "").orEmpty())
            .putString("subscription_info", prefs.getString(PREV_INFO, "").orEmpty())
            .putString("profile_label", prefs.getString(PREV_LABEL, "").orEmpty())
            .putLong("source_updated_at", prefs.getLong(PREV_AT, 0L))
            .remove(PREV_URL).remove(PREV_INFO).remove(PREV_LABEL).remove(PREV_AT)
            .commit()
    }

    companion object {
        const val SOURCE = "source.yaml"
        private const val PREFS = "orbit_proxy"
        private const val SSH_FILES = "ssh_files"
        private const val PREV_URL = "subscription_prev_url"
        private const val PREV_INFO = "subscription_prev_info"
        private const val PREV_LABEL = "subscription_prev_label"
        private const val PREV_AT = "subscription_prev_at"

        /** Whether Orbit's SSH files may still be in Ubuntu, read without setting anything up. */
        fun hasSshFiles(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(SSH_FILES)
        private const val SELECTION_BEFORE = "selection_before"
        private const val SELECTION_PENDING = "selection_pending"

        /**
         * Whether the proxy is on, read without setting anything up; [context] may be an
         * Application still being attached (it has no application context yet).
         */
        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false)

        @Volatile private var instance: OrbitProxySettings? = null

        fun get(context: Context): OrbitProxySettings =
            instance ?: synchronized(this) { instance ?: OrbitProxySettings(context.applicationContext).also { instance = it } }
    }
}
