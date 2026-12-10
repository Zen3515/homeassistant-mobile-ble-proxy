package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class GattHandleLayoutTest {
    private val first = service(instanceId = 1, characteristicUuid = "fff1")
    private val second = service(instanceId = 8, characteristicUuid = "fff2")
    private val exported = GattHandleLayout(listOf(first, second))
    private val reordered = GattHandleLayout(listOf(second, first))

    @Test
    fun verifiesTheSameAttributesOnReconnect() {
        assertTrue(exported.copy().matches(exported))
    }

    @Test
    fun doesNotMatchReorderedAttributes() {
        assertFalse(reordered.matches(exported))
    }

    @Test
    fun rejectsAChangedAndroidInstanceWithTheSameUuidAndPosition() {
        val characteristic = first.characteristics.single().copy(instanceId = 3)
        val changed = GattHandleLayout(listOf(first.copy(characteristics = listOf(characteristic)), second))
        assertFalse(changed.matches(exported))
    }

    @Test
    fun rejectsReuseWhenDescriptorsWithTheSameUuidCannotBeDistinguished() {
        val characteristic = first.characteristics.single()
        val duplicate = characteristic.descriptors.single()
        val ambiguousCharacteristic = characteristic.copy(descriptors = characteristic.descriptors + duplicate)
        val ambiguous = GattHandleLayout(listOf(first.copy(characteristics = listOf(ambiguousCharacteristic))))

        assertFalse(ambiguous.matches(ambiguous))
    }

    @Test
    fun refreshNeverReassignsNumbersFromTheOldServiceTable() {
        val allocator = GattHandleAllocator()
        val oldTable = requireNotNull(allocator.allocate(exported, previous = null))
        val refreshed = requireNotNull(allocator.allocate(reordered, previous = oldTable))

        assertTrue(refreshed.firstHandle >= oldTable.firstHandle + exported.handleCount)
        assertSame(refreshed, allocator.allocate(reordered.copy(), previous = refreshed))

        val originalOrderAgain = requireNotNull(allocator.allocate(exported, previous = refreshed))
        assertTrue(originalOrderAgain.firstHandle >= refreshed.firstHandle + reordered.handleCount)
    }

    @Test
    fun losingTheLastOfferedTableDoesNotRecycleItsHandles() {
        val allocator = GattHandleAllocator()
        val oldTable = requireNotNull(allocator.allocate(exported, previous = null))
        val nextTable = requireNotNull(allocator.allocate(exported, previous = null))

        assertTrue(nextTable.firstHandle >= oldTable.firstHandle + exported.handleCount)
    }

    @Test
    fun exhaustionRejectsNewRangesAndStillAllowsTheMatchingTable() {
        val allocator = GattHandleAllocator(firstHandle = Int.MAX_VALUE - exported.handleCount.toInt() + 1)
        val lastTable = requireNotNull(allocator.allocate(exported, previous = null))

        assertNull(allocator.allocate(reordered, previous = lastTable))
        assertSame(lastTable, allocator.allocate(exported.copy(), previous = lastTable))
    }

    private fun service(instanceId: Int, characteristicUuid: String): GattHandleLayout.Service =
        GattHandleLayout.Service(
            uuid = uuid("fff0"),
            type = 0,
            instanceId = instanceId,
            characteristics = listOf(
                GattHandleLayout.Characteristic(
                    uuid = uuid(characteristicUuid),
                    instanceId = instanceId + 1,
                    properties = 0x08,
                    descriptors = listOf(uuid("2902")),
                ),
            ),
        )

    private fun uuid(short: String): UUID = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
}
