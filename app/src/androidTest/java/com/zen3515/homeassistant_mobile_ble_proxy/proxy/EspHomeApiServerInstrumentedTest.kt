package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.google.protobuf.CodedInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Socket

@RunWith(AndroidJUnit4::class)
class EspHomeApiServerInstrumentedTest {
    @Test
    fun disconnectResponseOnlyGoesToTheClientThatRequestedIt() = withServer { port, _ ->
        Socket("127.0.0.1", port).use { observer ->
            observer.soTimeout = 3000
            observer.exchange(1, 2)
            Socket("127.0.0.1", port).use { requester ->
                requester.soTimeout = 3000
                requester.exchange(1, 2)
                // Disconnect an unallocated address. The observer must see only its ping reply.
                val reply = requester.exchange(68, 69, byteArrayOf(8, 42, 16, 1))
                assertEquals(42L, reply.readField(8) { readUInt64() })
                assertEquals(false, reply.readField(16) { readBool() })
                observer.exchange(7, 8)
            }
        }
    }

    @Test
    fun gattErrorsStayWithTheRequestingClient() = withServer { port, _ ->
        Socket("127.0.0.1", port).use { observer ->
            observer.soTimeout = 3000
            observer.exchange(1, 2)
            Socket("127.0.0.1", port).use { requester ->
                requester.soTimeout = 3000
                requester.exchange(1, 2)
                // No connection exists for address 42. Each request has to fail on its own socket.
                for (type in listOf(70, 73, 75, 76, 77, 78)) {
                    val payload = when (type) {
                        70 -> byteArrayOf(8, 42)
                        75 -> byteArrayOf(8, 42, 16, 5, 24, 1) // Write with response.
                        else -> byteArrayOf(8, 42, 16, 5)
                    }
                    val error = requester.exchange(type, 82, payload)
                    assertEquals(42L, error.readField(8) { readUInt64() })
                    assertEquals(if (type == 70) 0 else 5, error.readField(16) { readUInt32() })
                    observer.exchange(7, 8)
                }
            }
        }
    }

    @Test
    fun failedWriteWithoutResponseDoesNotReplyToTheNextRequest() = withServer { port, _ ->
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3000
            socket.exchange(1, 2)
            // Both writes target a disconnected device. Only the second requests a reply.
            EspHomeFrameCodec.writeFrame(socket.getOutputStream(), 75, byteArrayOf(8, 42, 16, 5))
            val error = socket.exchange(75, 82, byteArrayOf(8, 42, 16, 6, 24, 1))
            assertEquals(6, error.readField(16) { readUInt32() })
            socket.exchange(7, 8)
        }
    }

    @Test
    fun bluetoothIdentityAgreesAcrossOldAndNewDiscovery() = withServer { port, mac ->
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3000
            EspHomeFrameCodec.writeFrame(socket.getOutputStream(), 149, byteArrayOf())
            assertNull(EspHomeFrameCodec.readFrame(socket.getInputStream()))
        }
        for (minor in listOf(14, 20)) {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3000
                val hello = socket.exchange(1, 2, byteArrayOf(16, 1, 24, minor.toByte()))
                assertEquals(20, hello.readField(16) { readUInt32() })
                val info = socket.exchange(9, 10)
                assertEquals(127, info.readField(120) { readUInt32() })
                assertEquals(mac, info.readField(146) { readString() })
                // A plaintext listener cannot accept a key from Home Assistant (field 19).
                assertEquals(false, info.readField(152) { readBool() })
                if (minor >= 15) {
                    val capabilities = socket.exchange(149, 150)
                    assertArrayEquals(byteArrayOf(10, 21, 8, 127, 18, 17) + mac.toByteArray(), capabilities)
                    assertArrayEquals(byteArrayOf(), socket.exchange(124, 125))
                }
                socket.exchange(5, 6)
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun deniedBluetoothRequestsDoNotStrandSlotsOrDisconnectTheApi() {
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun checkPermission(permission: String, pid: Int, uid: Int): Int {
                if (permission == Manifest.permission.BLUETOOTH_CONNECT) return PackageManager.PERMISSION_DENIED
                return super.checkPermission(permission, pid, uid)
            }
        }
        withServer(context) { port, _ ->
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3000
                socket.exchange(1, 2)
                // Pair, unpair, clear cache, connect with and without a cached table.
                for ((request, response) in listOf(2 to 85, 3 to 86, 6 to 88, 4 to 69, 5 to 69)) {
                    val reply = socket.exchange(68, response, byteArrayOf(8, 42, 16, request.toByte()))
                    assertEquals(42L, reply.readField(8) { readUInt64() })
                    assertEquals(false, reply.readField(16) { readBool() })
                    assertEquals(-13, reply.readField(if (response == 69) 32 else 24) { readInt32() })
                }
                val slots = socket.exchange(80, 81)
                assertEquals(5, slots.readField(8) { readUInt32() })
                socket.exchange(7, 8)
            }
        }
    }

    @Test
    fun interruptedFramesDoNotAffectAnEstablishedClientOrItsReplacement() = withServer { port, _ ->
        Socket("127.0.0.1", port).use { observer ->
            observer.soTimeout = 3000
            observer.exchange(1, 2)
            for (split in 1..4) {
                Socket("127.0.0.1", port).use { other ->
                    other.soTimeout = 3000
                    other.exchange(1, 2)
                    val frame = byteArrayOf(0, 2, 127, 8, 1)
                    other.getOutputStream().write(frame, 0, split)
                    other.shutdownOutput()
                    assertNull(EspHomeFrameCodec.readFrame(other.getInputStream()))
                }
                observer.exchange(7, 8)
            }
            Socket("127.0.0.1", port).use { replacement ->
                replacement.soTimeout = 3000
                replacement.exchange(1, 2)
                replacement.exchange(7, 8)
            }
        }
    }

    private fun withServer(
        context: Context = InstrumentationRegistry.getInstrumentation().targetContext,
        test: (Int, String) -> Unit,
    ) {
        val scanner = BluetoothScanEngine(context, emptyList(), {}, {}, onError = { error(it) })
        val mac = "AA:BB:CC:DD:EE:FF"
        val server = EspHomeApiServer(
            context, ProxySettings(apiPort = 0), mac, scanner, onError = { error(it) },
        )
        try {
            test(server.start(), mac)
        } finally {
            server.stop()
            scanner.shutdown()
        }
    }

    private fun Socket.exchange(request: Int, response: Int, payload: ByteArray = byteArrayOf()): ByteArray {
        EspHomeFrameCodec.writeFrame(getOutputStream(), request, payload)
        val frame = checkNotNull(EspHomeFrameCodec.readFrame(getInputStream()))
        assertEquals(response, frame.typeId)
        return frame.payload
    }

    private fun <T> ByteArray.readField(tag: Int, read: CodedInputStream.() -> T): T {
        val input = CodedInputStream.newInstance(this)
        while (!input.isAtEnd) {
            val next = input.readTag()
            if (next == tag) return input.read()
            input.skipField(next)
        }
        error("Missing protobuf tag $tag")
    }
}
