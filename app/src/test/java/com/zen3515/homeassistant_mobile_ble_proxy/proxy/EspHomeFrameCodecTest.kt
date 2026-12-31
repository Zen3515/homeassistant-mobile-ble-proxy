package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class EspHomeFrameCodecTest {
    @Test
    fun `overflowing frame length or type cannot wrap to a small valid value`() {
        // 2^32 and 2^32 + 1 used to decode as zero and one.
        val frames = listOf(
            byteArrayOf(0, -128, -128, -128, -128, 16, 1),
            byteArrayOf(0, 0, -127, -128, -128, -128, 16),
            byteArrayOf(0, 0, -128, -128, -128, -128, 8),
        )
        for (bytes in frames) {
            assertThrows(IOException::class.java) { EspHomeFrameCodec.readFrame(bytes.inputStream()) }
        }
    }

    @Test
    fun `rejects incomplete and oversized frames`() {
        for (bytes in listOf(
            byteArrayOf(0, -128),
            byteArrayOf(0, 2, 1, 42),
            byteArrayOf(0, -127, -128, -128, 2, 1), // 4 MiB + 1
        )) {
            assertThrows(IOException::class.java) { EspHomeFrameCodec.readFrame(bytes.inputStream()) }
        }
    }

    @Test
    fun `writeFrame and readFrame round trip`() {
        val output = ByteArrayOutputStream()
        val payload = byteArrayOf(1, 2, 3, 4, 5)

        EspHomeFrameCodec.writeFrame(output, 127, payload)

        val frame = EspHomeFrameCodec.readFrame(ByteArrayInputStream(output.toByteArray()))
        requireNotNull(frame)

        assertEquals(127, frame.typeId)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun `writeFrame and readFrame support varint type id`() {
        val output = ByteArrayOutputStream()
        val payload = byteArrayOf(9, 9, 9)

        EspHomeFrameCodec.writeFrame(output, 300, payload)

        val frame = EspHomeFrameCodec.readFrame(ByteArrayInputStream(output.toByteArray()))
        requireNotNull(frame)

        assertEquals(300, frame.typeId)
        assertArrayEquals(payload, frame.payload)
    }

    @Test(expected = IOException::class)
    fun `readFrame rejects invalid preamble`() {
        EspHomeFrameCodec.readFrame(ByteArrayInputStream(byteArrayOf(0x01, 0x00, 0x00)))
    }

    @Test
    fun `readFrame returns null on EOF`() {
        assertNull(EspHomeFrameCodec.readFrame(ByteArrayInputStream(byteArrayOf())))
    }
}

