package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GattLinkOwnersTest {
    private val owners = GattLinkOwners()
    private val vpn = GattClient()
    private val wifi = GattClient()

    @Test
    fun onlyClientsWithACurrentClaimCanUseTheLink() {
        owners.claim(1, vpn)
        assertTrue(owners.owns(1, vpn))
        assertFalse(owners.owns(1, wifi))
        owners.claim(1, wifi)
        owners.requestDisconnect(1, vpn)
        assertFalse(owners.owns(1, vpn))
        assertTrue(owners.owns(1, wifi))
        owners.retainAllocated(emptyList())
        assertFalse(owners.owns(1, wifi))
    }

    @Test
    fun discoveryResponsesGoToCurrentWaitersOnce() {
        val requests = GattRequests()
        requests.requestServices(vpn)
        requests.requestServices(wifi)
        requests.requestServices(wifi)
        requests.detach(vpn)
        assertEquals(setOf(wifi), requests.takeServiceRequesters())
        assertFalse(requests.hasServiceRequesters)
        assertTrue(requests.takeServiceRequesters().isEmpty())
    }

    @Test
    fun sharedNotificationRegistrationSurvivesOneClientLeaving() {
        val requests = GattRequests()
        requests.setSubscribed(5, vpn, true)
        requests.setSubscribed(5, wifi, true)
        requests.setSubscribed(8, vpn, true)
        val both = requests.notificationRecipients(5)
        assertTrue(requests.hasOtherSubscriber(5, vpn))
        requests.setSubscribed(5, vpn, false)
        assertFalse(requests.hasOtherSubscriber(5, wifi))
        assertEquals(setOf(wifi), requests.notificationRecipients(5))
        requests.detach(vpn)
        assertTrue(requests.notificationRecipients(8).isEmpty())
        requests.detach(wifi)
        assertTrue(requests.notificationRecipients(5).isEmpty())
        assertEquals(setOf(vpn, wifi), both)
    }

    @Test
    fun explicitDisconnectAndRetriesOnlyDetachTheRequestingClient() {
        owners.claim(1, vpn)
        owners.claim(1, wifi)
        owners.claim(2, vpn)
        repeat(2) { assertFalse(owners.requestDisconnect(1, vpn)) }
        assertEquals(setOf(wifi), owners.recipients(1))
        assertEquals(listOf(2L), owners.release(vpn, disconnected = true))
        assertTrue(owners.requestDisconnect(1, wifi))
        assertEquals(setOf(wifi), owners.recipients(1))
    }

    @Test
    fun staleDisconnectCannotCloseNewOwnersConnection() {
        owners.claim(1, vpn)
        assertTrue(owners.requestDisconnect(1, vpn))
        val responseRecipients = owners.recipients(1)
        owners.retainAllocated(emptyList())
        owners.claim(1, wifi)
        assertFalse(owners.requestDisconnect(1, vpn))
        assertEquals(setOf(vpn), responseRecipients)
        assertEquals(setOf(wifi), owners.recipients(1))
    }

    @Test
    fun recipientsAreCapturedBeforeHandoverAndCleanup() {
        owners.claim(1, vpn)
        owners.claim(1, wifi)
        val recipients = owners.recipients(1)
        owners.release(vpn, disconnected = true)
        owners.retainAllocated(emptyList())
        assertEquals(setOf(vpn, wifi), recipients)
        assertTrue(owners.recipients(1).isEmpty())
        assertFalse(owners.requestDisconnect(1, wifi))
    }

    @Test
    fun reconnectKeepsSharedLinkAndReleasesOnlyAbandonedLinks() {
        owners.claim(1, vpn)
        owners.claim(1, vpn)
        owners.claim(2, vpn)
        owners.claim(2, wifi)
        assertEquals(listOf(1L), owners.release(vpn, disconnected = true))
        assertTrue(owners.release(vpn, disconnected = true).isEmpty())
        assertEquals(listOf(2L), owners.release(wifi, disconnected = true))
    }

    @Test
    fun unsubscribeAllowsReuseButSocketLossRejectsLateRequests() {
        owners.claim(1, vpn)
        assertEquals(listOf(1L), owners.release(vpn, disconnected = false))
        owners.claim(1, vpn)
        assertEquals(listOf(1L), owners.release(vpn, disconnected = true))
        owners.claim(1, vpn)
        owners.claim(1, wifi)
        assertEquals(listOf(1L), owners.release(wifi, disconnected = true))
    }

    @Test
    fun laterConnectionToSameDeviceDoesNotInheritOldOwner() {
        owners.claim(1, vpn)
        owners.claim(2, vpn)
        owners.retainAllocated(listOf(2))
        owners.claim(1, wifi)
        assertEquals(listOf(1L), owners.release(wifi, disconnected = true))
        assertEquals(listOf(2L), owners.release(vpn, disconnected = true))
    }
}
