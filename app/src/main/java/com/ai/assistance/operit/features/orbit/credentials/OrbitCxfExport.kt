package com.ai.assistance.operit.features.orbit.credentials

import android.content.Context
import android.graphics.Bitmap
import androidx.core.content.edit
import androidx.core.graphics.drawable.toBitmap
import androidx.credentials.providerevents.ProviderEventsManager
import androidx.credentials.providerevents.transfer.ClearExportRequest
import androidx.credentials.providerevents.transfer.ExportEntry
import androidx.credentials.providerevents.transfer.RegisterExportRequest
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.util.AppLogger
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext

/**
 * Lists the active Orbit as a source in other password managers' "import from another app": when the
 * user moves to one, Orbit's passwords and passkeys can go along. Only which kinds Orbit holds is
 * registered with the phone; the items leave only through [OrbitCxfExportActivity], after the user
 * agrees and passes their fingerprint or screen lock.
 */
internal object OrbitCxfExport {
    private const val TAG = "OrbitCxfExport"
    private const val PREFS = "orbit_cxf_export"
    private const val KEY_ID = "entry_id"
    private const val KEY_ORBIT = "entry_orbit"
    private const val KEY_REGISTERED = "registered"
    private const val WAIT_MS = 30_000L

    /** What this run registered, so a vault change that keeps the same kinds registers nothing. */
    @Volatile private var registered: List<Any>? = null

    /** Keeps the registration in step with the active Orbit and its vault while the app runs. */
    @OptIn(FlowPreview::class)
    suspend fun follow(context: Context) {
        val app = context.applicationContext
        val orbits = OrbitPreferences.getInstance(app).settingsFlow
            .map { settings -> settings.active?.takeUnless { it.deleting }?.let { it.id to it.name } }
            .distinctUntilChanged()
        combine(OrbitVault.version, orbits) { _, orbit -> orbit }
            .debounce(2_000)
            .collectLatest { orbit ->
                try {
                    // Reading the vault and the matcher file are disk work.
                    withTimeout(WAIT_MS) { withContext(Dispatchers.IO) { sync(app, orbit) } }
                } catch (e: CancellationException) {
                    // A newer change replaced this one; a timeout is only logged.
                    if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                    AppLogger.w(TAG, "Credential transfer registration timed out")
                } catch (e: Exception) {
                    // A phone without a recent Google Play services cannot transfer; nothing else to do.
                    AppLogger.w(TAG, "Credential transfer registration failed: ${e.javaClass.simpleName}")
                }
            }
    }

    /** The Orbit whose vault a transfer for [entryId] reads; null when it is not Orbit's current entry. */
    fun orbitFor(context: Context, entryId: String): String? {
        // Both read from one snapshot, so an id is never paired with the Orbit that replaced its own.
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        val id = saved[KEY_ID] as? String ?: return null
        return (saved[KEY_ORBIT] as? String)?.takeIf { java.security.MessageDigest.isEqual(id.toByteArray(), entryId.toByteArray()) }
    }

    /** The kinds of item a transfer can take from [entries]. */
    fun typesOf(entries: List<OrbitVault.Entry>): Set<String> = entries.flatMapTo(HashSet()) {
        val kind = when (it.kind) {
            OrbitVault.LOGIN -> OrbitCxf.BASIC_AUTH
            OrbitVault.PASSKEY -> OrbitCxf.PASSKEY
            OrbitVault.TOTP -> OrbitCxf.TOTP
            else -> return@flatMapTo emptyList()
        }
        if (it.note.isEmpty()) listOf(kind) else listOf(kind, OrbitCxf.NOTE)
    }

    private suspend fun sync(context: Context, orbit: Pair<String, String>?) {
        val types = orbit?.let { typesOf(OrbitVault.entries(context, it.first)) }.orEmpty()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val manager = ProviderEventsManager.create(context)
        if (orbit == null || types.isEmpty()) {
            if (!prefs.getBoolean(KEY_REGISTERED, false)) return
            registered = null
            manager.clearExport(ClearExportRequest())
            prefs.edit { putBoolean(KEY_REGISTERED, false) }
            return
        }
        val key = listOf(orbit.first, orbit.second, types.sorted())
        if (key == registered) return
        // Forgotten until the phone takes the new list: a failed or cancelled try is made again next time.
        registered = null
        // Each Orbit gets its own id: a transfer begun for one never reads another's vault.
        val id = prefs.getString(KEY_ID, null)?.takeIf { prefs.getString(KEY_ORBIT, null) == orbit.first }
            ?: UUID.randomUUID().toString().also { prefs.edit(commit = true) { putString(KEY_ID, it).putString(KEY_ORBIT, orbit.first) } }
        val icon = context.packageManager.getApplicationIcon(context.applicationInfo).toBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val entry = ExportEntry(id, context.getString(R.string.orbit_launcher_name), orbit.second.ifBlank { "Orbit" }, icon, types)
        manager.registerExport(RegisterExportRequest.create(context, listOf(entry)))
        prefs.edit { putBoolean(KEY_REGISTERED, true) }
        registered = key
    }
}
