package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdvertisementDeliveryTest {
    private val reading = RawAdvertisement(1, -50, 0, byteArrayOf(5, -1, 1, 0, 1, 32))

    @Test
    fun differentReadingsWithIdenticalHashesAreDistinct() {
        val changed = reading.copy(data = byteArrayOf(5, -1, 1, 0, 2, 1))
        assertEquals(reading.data.contentHashCode(), changed.data.contentHashCode())
        assertNotEquals(reading.fingerprint(), changed.fingerprint())
        assertEquals(reading.fingerprint(), reading.copy(rssi = -85).fingerprint())
        assertNotEquals(reading.fingerprint(), reading.copy(address = 2).fingerprint())
    }

    @Test
    fun fingerprintsAreStableEvenIfTheInputBufferIsReused() {
        val key = reading.fingerprint()
        reading.data[5] = 33
        assertNotEquals(key, reading.fingerprint())
        assertEquals(32, key.data[5].toInt())
    }

    @Test
    fun throttleBacklogIsSplitIntoOrderedFramesIncludingTheLastPartialFrame() {
        val backlog = List(513) { index ->
            reading.copy(address = 0x112233440000L + index, data = ByteArray(62) { index.toByte() })
        }
        val frames = mutableListOf<ByteArray>()
        val sent = EspHomeApiServer.sendAdvertisementFrames(backlog) { frames.add(it) }
        assertEquals(backlog.size, sent)
        assertEquals(33, frames.size)
        backlog.chunked(16).forEachIndexed { index, group ->
            assertTrue(frames[index].size < 2048)
            assertArrayEquals(EspHomeProtoCodec.encodeRawAdvertisementsResponse(group), frames[index])
        }
    }

    @Test
    fun onlyCompleteSuccessfulFramesCountTowardForwardedTotal() {
        var calls = 0
        assertEquals(0, EspHomeApiServer.sendAdvertisementFrames(emptyList()) { error("Unexpected frame") })
        val sent = EspHomeApiServer.sendAdvertisementFrames(List(49) { reading }) { ++calls < 2 }
        assertEquals(16, sent)
        assertEquals(2, calls)
    }
}
