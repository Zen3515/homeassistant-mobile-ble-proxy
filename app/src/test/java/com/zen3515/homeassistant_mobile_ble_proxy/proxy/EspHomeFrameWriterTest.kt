package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EspHomeFrameWriterTest {
    private val clock = AtomicLong(0)

    private fun writer(write: () -> Unit) = EspHomeFrameWriter(
        object : EspHomeTransport {
            override fun readFrame(): EspHomeFrameCodec.Frame? = null
            override fun writeFrame(typeId: Int, payload: ByteArray) = write()
        },
        clock::get,
    )

    @Test
    fun idleTimeAndCompletedWritesDoNotCountAsStalls() {
        var sent = 0
        val writer = writer { sent++ }
        repeat(3) {
            clock.addAndGet(60_000L)
            assertFalse(writer.expireStalledWrite())
            writer.send(93, byteArrayOf())
        }
        assertEquals(3, sent)
    }

    @Test
    fun blockedWriteExpiresOnceAndQueuedFramesCannotUseTheExpiredConnection() {
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val writer = writer {
            started.countDown()
            closed.await(5, TimeUnit.SECONDS)
            Unit
        }
        val outcome = FutureTask { runCatching { writer.send(93, byteArrayOf()) }.exceptionOrNull() }
        val sending = thread { outcome.run() }
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            clock.set(14_999L)
            assertFalse(writer.expireStalledWrite())
            clock.incrementAndGet()
            assertTrue(writer.expireStalledWrite())
            assertFalse(writer.expireStalledWrite())
        } finally {
            closed.countDown()
            sending.join(2_000)
        }
        assertFalse(sending.isAlive)
        assertTrue(outcome.get() is IOException)
        assertThrows(IOException::class.java) { writer.send(93, byteArrayOf()) }
    }

    @Test
    fun clientThatAlreadyFailedIsNotReportedAsStalled() {
        var attempts = 0
        val writer = writer {
            attempts++
            throw IOException("Disconnected")
        }
        assertThrows(IOException::class.java) { writer.send(93, byteArrayOf()) }
        assertThrows(IOException::class.java) { writer.send(93, byteArrayOf()) }
        assertEquals(1, attempts)
        clock.addAndGet(30_000L)
        assertFalse(writer.expireStalledWrite())
    }
}
