package com.ai.assistance.operit.data.updates

import android.content.Context
import com.ai.assistance.operit.BuildConfig
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The small "new version" card under the running Orbit's main chat. It comes up once a reply to the
 * user has ended and leaves when either of its buttons is tapped. It is only drawn: never a message,
 * so it is in no history and the model never reads it.
 */
object AppUpdateOffer {
    private const val TAG = "AppUpdateOffer"
    private const val PREFS = "app_update_offer"
    /** The newer version last found, and the installed version it was newer than. */
    private const val FOUND = "found"
    private const val FOUND_ON = "found_on"
    /** When a button was last tapped; no card comes up for [QUIET_MS] after it. */
    private const val ANSWERED_AT = "answered_at"
    private const val QUIET_MS = 3 * 24 * 60 * 60_000L

    data class Card(val chatId: String, val version: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _card = MutableStateFlow<Card?>(null)
    val card: StateFlow<Card?> = _card.asStateFlow()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Every finished check reports here; one that failed says nothing about versions. */
    internal fun onChecked(context: Context, status: UpdateStatus) {
        val version = when (status) {
            is UpdateStatus.Available -> status.newVersion
            is UpdateStatus.PatchAvailable -> status.newVersion
            is UpdateStatus.UpToDate -> null
            else -> return
        }
        synchronized(this) {
            val edit = prefs(context).edit()
            if (version == null) edit.remove(FOUND).remove(FOUND_ON)
            else edit.putString(FOUND, version).putString(FOUND_ON, BuildConfig.VERSION_NAME)
            edit.apply()
            _card.value = version?.let { _card.value?.copy(version = it) }
        }
    }

    /** What was found no longer counts: the update channel changed. */
    internal fun forget(context: Context) = synchronized(this) {
        prefs(context).edit().remove(FOUND).remove(FOUND_ON).apply()
        _card.value = null
    }

    /** A reply to a message the user sent in [chatId] ended: the card comes up if there is a version to offer. */
    fun onUserTurnCompleted(context: Context, chatId: String) {
        val app = context.applicationContext
        scope.launch {
            try {
                if (offered(app) == null) return@launch
                val orbit = OrbitPreferences.getInstance(app).current().active?.takeUnless { it.deleting }
                if (orbit?.chatId != chatId) return@launch
                val autoCheck = UserPreferencesManager.getInstance(app).autoCheckUpdates
                if (!autoCheck.first()) return@launch
                // Read again with the lock: a button may have been tapped meanwhile.
                synchronized(this@AppUpdateOffer) { offered(app)?.let { _card.value = Card(chatId, it) } }
                // Turned off just before the card came up: [hide] ran too early to see it.
                if (!autoCheck.first()) hide()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "Could not offer the update: ${e.message}")
            }
        }
    }

    /** The version to offer now, or null: none found for this build, or a button was tapped lately. */
    private fun offered(context: Context): String? {
        val p = prefs(context)
        // Found by another build: this one was installed since.
        val version = p.getString(FOUND, null)?.takeIf { p.getString(FOUND_ON, null) == BuildConfig.VERSION_NAME }
        val quiet = System.currentTimeMillis() - p.getLong(ANSWERED_AT, 0L) in 0 until QUIET_MS
        return version.takeUnless { quiet }
    }

    /** Either button was tapped: the card leaves, and none comes up for a few days. */
    fun answered(context: Context) = synchronized(this) {
        prefs(context).edit().putLong(ANSWERED_AT, System.currentTimeMillis()).apply()
        _card.value = null
    }

    /** The automatic check was turned off. */
    internal fun hide() = synchronized(this) { _card.value = null }
}
