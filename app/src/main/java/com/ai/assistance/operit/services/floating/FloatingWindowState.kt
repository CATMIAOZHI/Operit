package com.ai.assistance.operit.services.floating

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.ui.floating.FloatingMode

class FloatingWindowState(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("floating_chat_prefs", Context.MODE_PRIVATE)

    // Window position
    var x: Int = 200
    var y: Int = 200

    // Mode state: null until a mode is asked for, or when the saved one no longer exists.
    private val mode = mutableStateOf<FloatingMode?>(null)
    val currentMode: androidx.compose.runtime.State<FloatingMode?> get() = mode
    var modeGeneration by mutableLongStateOf(0L)
        private set

    fun setMode(value: FloatingMode) {
        if (mode.value != value) {
            modeGeneration++
            mode.value = value
        }
    }
    internal val screenOcrEntry = mutableStateOf<com.ai.assistance.operit.ui.floating.FloatingScreenOcrEntry?>(null)
    var previousMode: FloatingMode? = null
    val ballSize = mutableStateOf(60.dp)

    // Transition state
    var lastBallPositionX: Int = 0
    var lastBallPositionY: Int = 0
    var isTransitioning = false

    // Ball explosion animation state
    val ballExploding = mutableStateOf(false)

    // Whether system-level cross-window blur is actually active for fullscreen
    val fullscreenSystemBlurActive = mutableStateOf(false)

    init {
        restoreState()
    }

    fun saveState() {
        prefs.edit().apply {
            putInt("window_x", x)
            putInt("window_y", y)
            putString("current_mode", currentMode.value?.name)
            putString("previous_mode", previousMode?.name)
            apply()
        }
    }

    fun restoreState() {
        x = prefs.getInt("window_x", 200)
        y = prefs.getInt("window_y", 200)
        mode.value = FloatingMode.named(prefs.getString("current_mode", null))
        previousMode = FloatingMode.named(prefs.getString("previous_mode", null))
    }
}
