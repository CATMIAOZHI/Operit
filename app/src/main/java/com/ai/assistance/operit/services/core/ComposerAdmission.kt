package com.ai.assistance.operit.services.core

import com.ai.assistance.operit.util.AppLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.StateFlow

/** Preparation may suspend. The first handoff fixes whether this submission can proceed. */
internal class ComposerAdmission(private val allowed: () -> Boolean) {
    companion object {
        fun forSelection(generation: StateFlow<Long>, allowed: () -> Boolean): ComposerAdmission {
            val selectedAt = generation.value
            return ComposerAdmission { generation.value == selectedAt && allowed() }
        }
    }

    private var decision: Boolean? = null

    fun canPrepare(): Boolean = decision ?: allowed().also { if (!it) decision = false }

    fun admit(): Boolean = canPrepare().also { decision = it }
}

/** A reservation can finish inline, on a later handoff, or on coroutine cancellation. */
internal fun submitWithComposerResult(
    onResult: ((Boolean) -> Unit)?, start: ((Boolean) -> Unit) -> Boolean,
): Boolean {
    val finished = AtomicBoolean(false)
    fun report(accepted: Boolean) {
        if (finished.compareAndSet(false, true)) onResult?.invoke(accepted)
    }
    val started = try {
        start(::report)
    } catch (e: Exception) {
        AppLogger.e("MessageCoordination", "Could not submit composer input", e)
        false
    }
    if (!started) report(false)
    return started
}
