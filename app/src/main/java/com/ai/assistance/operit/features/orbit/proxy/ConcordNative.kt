package com.ai.assistance.operit.features.orbit.proxy

import java.util.concurrent.ConcurrentHashMap

/**
 * The calls into the Orbit Proxy module's bridge library (liborbit_concord_jni.so), which moves
 * Concord's JSON-RPC frames. Only the proxy process loads it.
 */
object ConcordNative {
    @JvmStatic external fun nativeStart(concordPath: String): Int
    @JvmStatic external fun nativeOpen(token: Long): Long
    @JvmStatic external fun nativeSend(session: Long, frame: ByteArray): Boolean
    @JvmStatic external fun nativeClose(session: Long)

    class Receiver(val onFrame: (ByteArray) -> Unit, val onClosed: () -> Unit)

    private val receivers = ConcurrentHashMap<Long, Receiver>()
    private var nextToken = 1L

    @Synchronized
    fun register(receiver: Receiver): Long {
        val token = nextToken++
        receivers[token] = receiver
        return token
    }

    fun unregister(token: Long) {
        receivers.remove(token)
    }

    /** Called by the bridge on a Concord thread; false ends the session. */
    @JvmStatic
    fun onFrame(token: Long, frame: ByteArray): Boolean {
        val receiver = receivers[token] ?: return false
        runCatching { receiver.onFrame(frame) }
        return true
    }

    @JvmStatic
    fun onClosed(token: Long) {
        receivers.remove(token)?.let { runCatching { it.onClosed() } }
    }
}
