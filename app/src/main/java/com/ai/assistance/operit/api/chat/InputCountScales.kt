package com.ai.assistance.operit.api.chat

import android.content.Context
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [RequestInputUsage.scale] of each chat's last answered request, by model. The app's own count is off
 * by up to a third, and a turn starts and ends with one but runs on the server's: without this the
 * context size jumps back and forth on every turn. Kept over restarts, which Android causes often.
 */
internal object InputCountScales {
    /** Chats of scheduled tasks come and go; a scale that was dropped is learned again from the next answer. */
    private const val MAX_KEPT = 200

    suspend fun of(context: Context, chatId: String?, model: String): Double? = withContext(Dispatchers.IO) {
        kept(context).getFloat(key(chatId, model), 0f).takeIf { it > 0f }?.toDouble()
    }

    suspend fun learn(context: Context, chatId: String?, model: String, scale: Double) = withContext(Dispatchers.IO) {
        val kept = kept(context)
        val key = key(chatId, model)
        val before = kept.getFloat(key, 0f)
        if (abs(before - scale) < 0.005) return@withContext
        kept.edit().apply {
            if (before == 0f && kept.all.size >= MAX_KEPT) clear()
            putFloat(key, scale.toFloat())
        }.apply()
    }

    private fun key(chatId: String?, model: String) = "${chatId.orEmpty()} $model"

    private fun kept(context: Context) = context.applicationContext.getSharedPreferences("input_count_scales", Context.MODE_PRIVATE)
}
