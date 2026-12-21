package com.ai.assistance.operit.core.tools.phone

import android.content.Context
import com.ai.assistance.operit.core.tools.system.AndroidPermissionLevel
import com.ai.assistance.operit.core.tools.system.shell.RootShellExecutor
import com.ai.assistance.operit.core.tools.system.shell.ShellExecutorFactory
import com.ai.assistance.operit.core.tools.system.shell.ShellProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.launch

/**
 * The user's double tap on the phone's touchscreen, read from the kernel's input device through the
 * shell (Shizuku/ADB debugging or Root). Orbit's taps, however they are sent, are put in above the
 * kernel and never show up here, so they are never taken for the user's. Taps are timed by the
 * kernel's own event times, so a slow reader neither merges nor splits them.
 */
internal class PhoneTouchWatch private constructor(private val process: ShellProcess) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var closed = false

    /** Stops reading; the shell process is ended off the calling thread (it may be a remote call). Any thread. */
    fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        Thread({ runCatching { process.destroy() } }, "phone-touch-close").start()
    }

    private fun watch(screens: Map<String, Boolean>, onDoubleTap: () -> Unit, onLost: () -> Unit) {
        val tracker = TapTracker(screens)
        scope.launch {
            try {
                // Unlimited: a finger moving fast writes many lines, and none of the few that matter may be dropped.
                process.stdout.buffer(Channel.UNLIMITED).collect { line ->
                    if (!closed && tracker.line(line)) onDoubleTap()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Reading failed (Shizuku or Root went away); handled as the end of reading below.
            } finally {
                // The reading stopped on its own: the user could no longer stop control.
                if (!closed) onLost()
            }
        }
    }

    /**
     * Finds taps in `getevent -lt` lines: a finger touching a screen while no finger was on it. A
     * screen with a touch key is followed by that key; one without by its contact slots.
     */
    internal class TapTracker(private val screens: Map<String, Boolean>) {
        /** Only a screen without a touch key needs its contact lines; position, pressure and size lines never matter. */
        private val contactLines = screens.values.any { !it }
        private val down = HashSet<String>()
        private val slot = HashMap<String, Int>()
        private val contacts = HashMap<String, HashSet<Int>>()
        /** Each screen's own last tap: one tap on each of two screens is not a double tap. */
        private val lastTap = HashMap<String, Long>()

        /** True when this line completes a double tap. */
        fun line(line: String): Boolean {
            if ("BTN_TOUCH" !in line &&
                (!contactLines || ("ABS_MT_TRACKING_ID" !in line && "ABS_MT_SLOT" !in line))) return false
            // "[   51234.123456] /dev/input/event7: EV_KEY       BTN_TOUCH            DOWN" (device left out
            // when getevent reads a single device)
            val close = line.indexOf(']')
            if (!line.startsWith("[") || close < 0) return false
            val micros = line.substring(1, close).trim().split('.').takeIf { it.size == 2 }
                ?.let { (s, u) -> s.toLongOrNull()?.let { sec -> u.toLongOrNull()?.let { sec * 1_000_000 + it } } } ?: return false
            val parts = line.substring(close + 1).trim().split(WHITESPACE)
            val device = if (parts.firstOrNull()?.endsWith(":") == true) parts[0].removeSuffix(":") else screens.keys.singleOrNull()
            val rest = if (parts.firstOrNull()?.endsWith(":") == true) parts.drop(1) else parts
            if (device == null || rest.size < 3) return false
            val hasKey = screens[device] ?: return false
            val code = rest[1]
            val value = rest[2]
            val started = if (hasKey) {
                when (code) {
                    "BTN_TOUCH" -> if (value == "DOWN") down.add(device) else { down.remove(device); false }
                    else -> false
                }
            } else {
                val active = contacts.getOrPut(device) { HashSet() }
                when (code) {
                    "ABS_MT_SLOT" -> { slot[device] = value.toIntOrNull(16) ?: 0; false }
                    "ABS_MT_TRACKING_ID" -> {
                        val at = slot[device] ?: 0
                        if (value == NO_CONTACT) { active.remove(at); false }
                        else { val none = active.isEmpty(); active.add(at); none }
                    }
                    else -> false
                }
            }
            if (!started) return false
            val last = lastTap[device]
            return if (last != null && micros - last in MIN_GAP_US..DOUBLE_TAP_US) {
                lastTap.remove(device)
                true
            } else {
                lastTap[device] = micros
                false
            }
        }
    }

    companion object {
        const val NEEDS_SHELL = "Controlling the user's own screen needs Shizuku/ADB debugging or Root, so that the user's " +
            "double tap is always told apart from Orbit's taps; accessibility alone is not enough. Nothing was controlled."
        const val CANNOT_READ = "The phone's touchscreen could not be read through Shizuku/Root (check that it is running), " +
            "so the user's double tap could not stop control. Nothing was controlled."
        private const val NO_CONTACT = "ffffffff"
        private const val MIN_GAP_US = 40_000L
        private const val DOUBLE_TAP_US = 350_000L
        private val WHITESPACE = Regex("\\s+")
        private val ADDED = Regex("^add device \\d+: (\\S+)")
        private val SINGLE_X = Regex("\\bABS_X\\b")

        /** True where the user's double tap can be read (Shizuku/ADB debugging or Root is the chosen access). */
        fun supported(level: AndroidPermissionLevel?) = level == AndroidPermissionLevel.DEBUGGER || level == AndroidPermissionLevel.ROOT

        /** Starts reading; [onDoubleTap] on each double tap, [onLost] if reading stops before [close]. Throws [CANNOT_READ]. */
        suspend fun start(context: Context, level: AndroidPermissionLevel?, onDoubleTap: () -> Unit, onLost: () -> Unit): PhoneTouchWatch {
            check(supported(level)) { NEEDS_SHELL }
            val process = try {
                val executor = ShellExecutorFactory.getExecutor(context, requireNotNull(level))
                // Only devices the shell could open are listed, so these can be read.
                val screens = touchscreens(executor.executeCommand("getevent -pl").stdout)
                check(screens.isNotEmpty())
                // One screen is read alone, so the lines of other devices never come at all.
                val command = "exec getevent -ltq" + (screens.keys.singleOrNull()?.let { " $it" } ?: "")
                // Root runs it in a su process of its own; in the shared root shell it would block every other command.
                val started = if (executor is RootShellExecutor) executor.startDedicatedProcess(command) else executor.startProcess(command)
                screens to started
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException(CANNOT_READ, e)
            }
            return PhoneTouchWatch(process.second).also { it.watch(process.first, onDoubleTap, onLost) }
        }

        /**
         * The devices in `getevent -pl` output that report fingers and say when one touches: a
         * multi-touch screen with a touch key or with slotted contact ids (without slots a lift has
         * no line of its own), or a single-touch one with a touch key. Each maps to whether it has
         * the touch key.
         */
        internal fun touchscreens(listing: String): Map<String, Boolean> {
            val screens = HashMap<String, Boolean>()
            var device: String? = null
            var key = false
            var ids = false
            var slots = false
            var multi = false
            var single = false
            fun end() {
                val at = device ?: return
                if ((multi && (key || (ids && slots))) || (single && key)) screens[at] = key
            }
            for (line in listing.lineSequence()) {
                val added = ADDED.find(line.trim())
                if (added != null) {
                    end()
                    device = added.groupValues[1]
                    key = false; ids = false; slots = false; multi = false; single = false
                    continue
                }
                if ("ABS_MT_POSITION_X" in line) multi = true
                if ("ABS_MT_TRACKING_ID" in line) ids = true
                if ("ABS_MT_SLOT" in line) slots = true
                if (SINGLE_X.containsMatchIn(line)) single = true
                if ("BTN_TOUCH" in line) key = true
            }
            end()
            return screens
        }
    }
}
