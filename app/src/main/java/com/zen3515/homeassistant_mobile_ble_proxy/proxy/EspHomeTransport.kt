package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

internal interface EspHomeTransport {
    fun readFrame(): EspHomeFrameCodec.Frame?
    fun writeFrame(typeId: Int, payload: ByteArray)
}

/** ESPHome's default 60 s keepalive with a 1.5 interval reply window. Only inbound traffic proves liveness. */
internal class EspHomeKeepalive(private val elapsedMs: () -> Long) {
    enum class Action { NONE, PING, CLOSE }

    private var deadline = elapsedMs() + INTERVAL_MS
    private var awaitingReply = false

    @Synchronized
    fun receivedFrame() {
        awaitingReply = false
        deadline = elapsedMs() + INTERVAL_MS
    }

    @Synchronized
    fun poll(): Action {
        val now = elapsedMs()
        if (now < deadline) return Action.NONE
        if (awaitingReply) return Action.CLOSE
        awaitingReply = true
        // Give the peer the full reply window even if Android delayed our watchdog.
        deadline = now + REPLY_TIMEOUT_MS
        return Action.PING
    }

    private companion object {
        const val INTERVAL_MS = 60_000L
        const val REPLY_TIMEOUT_MS = 90_000L
    }
}

/** A blocking read during setup cannot be interrupted by coroutine cancellation alone. */
internal class EspHomePendingClients(private val elapsedMs: () -> Long) {
    private val pending = mutableMapOf<Socket, Long>()
    private var stopped = false

    @Synchronized
    fun begin(socket: Socket): Boolean {
        if (stopped) return false
        pending[socket] = elapsedMs()
        return true
    }

    /** Only a client that still owns its setup slot may become an active session. */
    @Synchronized
    fun finish(socket: Socket): Boolean = pending.remove(socket) != null

    fun expireStalled() {
        val expired = synchronized(this) {
            val now = elapsedMs()
            val sockets = pending.filterValues { now - it >= SETUP_TIMEOUT_MS }.keys
            pending.keys.removeAll(sockets)
            sockets
        }
        expired.forEach { runCatching { it.close() } }
    }

    fun shutdown() {
        val sockets = synchronized(this) {
            stopped = true
            pending.keys.toList().also { pending.clear() }
        }
        sockets.forEach { runCatching { it.close() } }
    }

    private companion object {
        const val SETUP_TIMEOUT_MS = 15_000L
    }
}

/** Serializes frames and lets a separate watchdog detect a blocked socket write. */
internal class EspHomeFrameWriter(
    private val transport: EspHomeTransport,
    private val elapsedMs: () -> Long,
) {
    private val startedAt = AtomicLong(IDLE)

    @Synchronized
    fun send(typeId: Int, payload: ByteArray) {
        val start = elapsedMs()
        if (!startedAt.compareAndSet(IDLE, start)) throw IOException("ESPHome writer is closed")
        try {
            transport.writeFrame(typeId, payload)
        } catch (error: Exception) {
            // A partially written frame leaves the stream unusable for queued writers.
            startedAt.set(CLOSED)
            throw error
        }
        // The watchdog may have expired the write just before the transport returned.
        if (!startedAt.compareAndSet(start, IDLE)) throw IOException("ESPHome write timed out")
    }

    // Never wait on the writer's monitor here. Closing the socket is what unblocks it.
    fun expireStalledWrite(): Boolean {
        val start = startedAt.get()
        return start >= 0 && elapsedMs() - start >= TIMEOUT_MS && startedAt.compareAndSet(start, CLOSED)
    }

    private companion object {
        const val IDLE = -1L
        const val CLOSED = -2L
        const val TIMEOUT_MS = 15_000L
    }
}

internal class EspHomePlaintextTransport(
    private val input: InputStream,
    private val output: OutputStream,
) : EspHomeTransport {
    override fun readFrame(): EspHomeFrameCodec.Frame? = EspHomeFrameCodec.readFrame(input)

    override fun writeFrame(typeId: Int, payload: ByteArray) {
        EspHomeFrameCodec.writeFrame(output, typeId, payload)
    }
}

