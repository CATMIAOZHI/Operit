package com.ai.assistance.operit.features.orbit.credentials

import android.content.ComponentName
import android.content.Context
import androidx.annotation.RequiresApi
import com.ai.assistance.operit.core.tools.system.AndroidPermissionLevel
import com.ai.assistance.operit.core.tools.system.shell.ShellExecutor
import com.ai.assistance.operit.core.tools.system.shell.ShellExecutorFactory
import com.ai.assistance.operit.features.orbit.OrbitPermissionCards
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Makes Orbit the phone's preferred password, passkey and autofill service through ADB debugging
 * (Shizuku) or Root, for systems such as Xiaomi's HyperOS whose settings keep their own service
 * first whatever the user picks. It writes the same three secure settings of Orbit's Android user
 * that the system's own "preferred service" page does, after keeping what was there so the user
 * can go back. A change that fails halfway is put back as it was.
 */
@RequiresApi(34)
internal object OrbitCredentialPreferred {
    private const val CREDENTIAL = "credential_service"
    private const val PRIMARY = "credential_service_primary"
    private const val AUTOFILL = "autofill_service"
    private val keys = listOf(CREDENTIAL, PRIMARY, AUTOFILL)
    /** A status read that does not answer in this time counts as unknown. */
    private const val COMMAND_TIMEOUT_MS = 15_000L

    /** Component lists as the system writes them; anything else is not passed to the shell. */
    private val safeValue = Regex("[A-Za-z0-9._/:$]+")

    enum class Action { APPLY, RESTORE }
    enum class Status { NO_ACCESS, PREFERRED, NOT_PREFERRED }
    enum class Result { DONE, NO_ACCESS, FAILED }

    /** Runs past the page that asked, so leaving it does not cut a change in half. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _running = MutableStateFlow<Action?>(null)
    /** The change running now, if any; only one runs at a time. */
    val running: StateFlow<Action?> = _running

    private fun prefs(context: Context) = context.getSharedPreferences("orbit_credential_preferred", Context.MODE_PRIVATE)

    private fun credentialService(context: Context) =
        ComponentName(context, OrbitCredentialProviderService::class.java).flattenToString()

    private fun autofillService(context: Context) =
        ComponentName(context, OrbitAutofillService::class.java).flattenToString()

    /** Orbit's own Android user (a second space or work profile has its own settings). */
    private fun user() = android.os.Process.myUid() / 100_000

    /** Whether the settings from before the first switch are kept, so they can be put back. */
    fun hasSaved(context: Context) = prefs(context).getBoolean("saved", false)

    /** The ADB or Root shell, when the app is set to one that works now; call it off the main thread. */
    private fun shell(context: Context): ShellExecutor? {
        val access = OrbitPermissionCards.deviceAccess(context, fresh = true)
        val level = access.level ?: return null
        if (!access.working || level !in setOf(AndroidPermissionLevel.DEBUGGER, AndroidPermissionLevel.ROOT)) return null
        return ShellExecutorFactory.getExecutor(context.applicationContext, level)
    }

    /**
     * A change waits for each command to really end (the sheet can close meanwhile), so no write
     * lands after a rollback; only a status read gives up, and a read left running changes nothing.
     */
    private suspend fun exec(shell: ShellExecutor, command: String): ShellExecutor.CommandResult =
        shell.executeCommand(command)

    /** A setting's value, or null when it is not set (or empty). Throws when the shell could not read it. */
    private suspend fun read(shell: ShellExecutor, key: String): String? {
        val result = exec(shell, "settings --user ${user()} get secure $key")
        check(result.success) { "read $key" }
        return result.stdout.trim().takeUnless { it.isEmpty() || it == "null" }
    }

    private suspend fun write(shell: ShellExecutor, key: String, value: String?) {
        val command = if (value == null) "settings --user ${user()} delete secure $key" else {
            check(safeValue.matches(value)) { "unexpected value for $key" }
            "settings --user ${user()} put secure $key '$value'"
        }
        check(exec(shell, command).success) { "write $key" }
    }

    private suspend fun readAll(shell: ShellExecutor) = keys.associateWith { read(shell, it) }

    /** Writes [values] and checks the phone kept every one. */
    private suspend fun writeAll(shell: ShellExecutor, values: Map<String, String?>) {
        keys.forEach { write(shell, it, values[it]) }
        check(readAll(shell) == values) { "not kept" }
    }

    private fun target(context: Context, before: Map<String, String?>): Map<String, String?> {
        val mine = credentialService(context)
        val others = before[CREDENTIAL].orEmpty().split(':').filter { it.isNotBlank() && it != mine }
        return mapOf(
            CREDENTIAL to (listOf(mine) + others).joinToString(":"),
            PRIMARY to mine,
            AUTOFILL to autofillService(context),
        )
    }

    /** Whether Orbit is the preferred service now; not, when the phone did not say in time. */
    suspend fun status(context: Context): Status = withContext(Dispatchers.IO) {
        val shell = shell(context) ?: return@withContext Status.NO_ACCESS
        // One read at a time: a read still stuck is waited on again, never started twice. A read
        // begun before a change counts for nothing after it: the next one waits for it, then reads anew.
        val read = synchronized(this@OrbitCredentialPreferred) {
            val old = statusRead
            if (old != null && old.first == changes && !old.second.isCompleted) old.second else {
                val stale = old?.second?.takeIf { !it.isCompleted }
                scope.async {
                    stale?.join()
                    try {
                        readAll(shell)
                    } catch (e: Exception) {
                        null
                    }
                }.also { statusRead = changes to it }
            }
        }
        val now = withTimeoutOrNull(COMMAND_TIMEOUT_MS) { read.await() } ?: return@withContext Status.NOT_PREFERRED
        if (now == target(context, now)) Status.PREFERRED else Status.NOT_PREFERRED
    }

    /** The status read running, with the [changes] count it began under. */
    private var statusRead: Pair<Int, kotlinx.coroutines.Deferred<Map<String, String?>?>>? = null
    /** Counts finished changes, so a read from before one is not taken for after it. */
    private var changes = 0

    /**
     * Starts [action] unless a change is running already; [onDone] hears how it ended, on the main
     * thread. Applying puts Orbit first and keeps the other services on behind it; restoring puts
     * back what the phone had before the first switch.
     */
    fun start(context: Context, action: Action, onDone: (Result) -> Unit): Boolean {
        if (!_running.compareAndSet(null, action)) return false
        val app = context.applicationContext
        scope.launch {
            val result = try {
                if (action == Action.APPLY) apply(app) else restore(app)
            } finally {
                synchronized(this@OrbitCredentialPreferred) { changes++ }
                _running.value = null
            }
            withContext(Dispatchers.Main) { onDone(result) }
        }
        return true
    }

    /** What is there now, or null when it could not be read whole or could not be put back. */
    private suspend fun snapshot(shell: ShellExecutor): Map<String, String?>? = try {
        readAll(shell).takeIf { now -> now.values.all { it == null || safeValue.matches(it) } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Writes [target]; on any failure, a cancel too, puts [before] back. Whether [target] was kept. */
    private suspend fun switchTo(shell: ShellExecutor, before: Map<String, String?>, target: Map<String, String?>): Boolean {
        try {
            writeAll(shell, target)
            return true
        } catch (e: Throwable) {
            // Halfway is worse than before.
            withContext(NonCancellable) {
                try {
                    writeAll(shell, before)
                } catch (_: Exception) {
                }
            }
            if (e is CancellationException) throw e
            return false
        }
    }

    private suspend fun apply(context: Context): Result {
        val shell = shell(context) ?: return Result.NO_ACCESS
        val before = snapshot(shell) ?: return Result.FAILED
        // Only the first switch keeps what was there; a second one would keep Orbit's own. A switch
        // that fails keeps the copy too, so going back stays possible whatever happened.
        if (!hasSaved(context)) {
            val kept = prefs(context).edit().apply {
                clear()
                before.forEach { (key, value) -> if (value != null) putString(key, value) }
                putBoolean("saved", true)
            }.commit()
            if (!kept) {
                // The copy may still count as kept in memory; a retry must write it again.
                prefs(context).edit().clear().commit()
                return Result.FAILED
            }
        }
        return if (switchTo(shell, before, target(context, before))) Result.DONE else Result.FAILED
    }

    private suspend fun restore(context: Context): Result {
        val shell = shell(context) ?: return Result.NO_ACCESS
        if (!hasSaved(context)) return Result.DONE
        val saved = prefs(context)
        val values = keys.associateWith { saved.getString(it, null) }
        val before = snapshot(shell) ?: return Result.FAILED
        if (!switchTo(shell, before, values)) return Result.FAILED
        // The kept copy goes only once the phone holds it again.
        return if (saved.edit().clear().commit()) Result.DONE else Result.FAILED
    }
}
