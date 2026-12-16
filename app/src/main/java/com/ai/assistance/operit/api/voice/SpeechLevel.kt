package com.ai.assistance.operit.api.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.sqrt

/**
 * How loud Orbit's voice is right now, for an avatar's mouth. Read-aloud speech gives its real
 * loudness as it is played; a voice message only says that it is playing ([speaking]), and the
 * avatar moves its mouth on its own then.
 */
object SpeechLevel {
    private val _level = MutableStateFlow(0f)
    /** 0..1, smoothed; 0 when nothing is read aloud. */
    val level: StateFlow<Float> = _level
    private val _speaking = MutableStateFlow(false)
    /** Read-aloud speech or a voice message is playing. */
    val speaking: StateFlow<Boolean> = _speaking
    /** True while the loudness comes from real samples ([level] moves by itself). */
    @Volatile var measured: Boolean = false
        private set

    @Volatile private var pcm = false
    @Volatile private var media = false
    private var smooth = 0f

    /** A slice of 16-bit little-endian mono PCM just handed to the speaker. */
    fun pcmPlayed(bytes: ByteArray, offset: Int, length: Int) {
        if (length < 2) return
        var sum = 0.0
        var count = 0
        var i = offset
        val end = offset + length - 1
        // Every fourth sample is plenty for a mouth.
        while (i < end) {
            val s = ((bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xFF)).toShort().toDouble() / 32768.0
            sum += s * s
            count++
            i += 8
        }
        if (count == 0) return
        val rms = sqrt(sum / count).toFloat()
        // Speech sits around 0.05..0.3 RMS; open the mouth over that range.
        val target = ((rms - 0.02f) / 0.25f).coerceIn(0f, 1f)
        smooth = if (target > smooth) smooth + (target - smooth) * 0.6f else smooth + (target - smooth) * 0.3f
        _level.value = smooth
        if (!pcm) {
            pcm = true
            measured = true
            update()
        }
    }

    /** Read-aloud speech paused or ended. */
    fun pcmStopped() {
        pcm = false
        measured = false
        smooth = 0f
        _level.value = 0f
        update()
    }

    /** A voice message started or stopped playing. */
    fun mediaPlaying(playing: Boolean) {
        if (media == playing) return
        media = playing
        update()
    }

    private fun update() {
        _speaking.value = pcm || media
    }
}
