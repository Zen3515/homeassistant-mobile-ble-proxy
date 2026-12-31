package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    private val job = SupervisorJob()
    private val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) {
        folder.root.resolve("test.preferences_pb")
    }
    private val repository = SettingsRepository(store, { "AA:BB:CC:DD:EE:00" }, { "" })
    private val filters = listOf(AdvertisementFilterRule("learn", nameRegex = "Sensor"))
    private val enabled = ProxySettings(
        bluetoothMacOverride = "AA:BB:CC:DD:EE:00",
        autoAddMatchedDevicesToLockScreenTargets = true,
        advertisementFilters = filters,
    )
    private val target = ManagedTargetDevice("one", "AA:BB:CC:DD:EE:01", "Sensor")

    @After
    fun stopStore() = runBlocking { job.cancelAndJoin() }

    @Test
    fun savingAnOpenDraftRetainsDiscoveriesAndTheSeparateBootToggle() = runBlocking {
        repository.save(enabled)
        val baseline = repository.settings.first()
        assertTrue(repository.addLearnedTarget(target, filters))
        repository.setAutoStartOnBoot(true)
        val edited = baseline.copy(scannerMode = ScannerMode.ACTIVE)
        repository.save(edited, baseline)
        assertEquals(
            edited.copy(managedTargetDevices = listOf(target), autoStartOnBoot = true),
            repository.settings.first(),
        )
    }

    @Test
    fun manualChangesWinWhileUnrelatedDiscoveriesSurvive() = runBlocking {
        val removed = target.copy(id = "removed", macAddress = "AA:BB:CC:DD:EE:02")
        val baseline = enabled.copy(managedTargetDevices = listOf(removed))
        repository.save(baseline)
        val another = target.copy(id = "another", macAddress = "AA:BB:CC:DD:EE:03")
        assertTrue(repository.addLearnedTarget(target, filters))
        assertTrue(repository.addLearnedTarget(another, filters))
        val manual = target.copy(id = "manual", name = "Manual", enableLockScreenScan = false)
        repository.save(baseline.copy(managedTargetDevices = listOf(manual)), baseline)
        assertEquals(listOf(manual, another), repository.settings.first().managedTargetDevices)
    }

    @Test
    fun fullImportReplacesLearnedTargetsAndBootPreference() = runBlocking {
        repository.save(enabled)
        assertTrue(repository.addLearnedTarget(target, filters))
        repository.setAutoStartOnBoot(true)
        repository.save(enabled)
        assertEquals(enabled, repository.settings.first())
    }

    @Test
    fun concurrentLearningPreservesBothTargetsAndOtherEdits() = runBlocking {
        repository.save(enabled)
        val edited = enabled.copy(
            scannerMode = ScannerMode.ACTIVE,
            nsdInterfaceMode = NsdInterfaceMode.PREFERRED,
            nsdTransportOrder = listOf(NsdAdvertiseTransport.VPN),
        )
        repository.save(edited)
        val second = target.copy(id = "two", macAddress = "AA:BB:CC:DD:EE:02")
        val additions = listOf(target, second).map { async { repository.addLearnedTarget(it, filters) } }
        repository.setAutoStartOnBoot(true)
        assertTrue(additions.awaitAll().all { it })
        val saved = repository.settings.first()
        assertEquals(setOf(target, second), saved.managedTargetDevices.toSet())
        assertEquals(edited.copy(autoStartOnBoot = true), saved.copy(managedTargetDevices = emptyList()))
    }

    @Test
    fun staleMatchesCannotRestoreOldRulesOrReenableLearning() = runBlocking {
        val changed = enabled.copy(advertisementFilters = listOf(filters.single().copy(nameRegex = "Other")))
        repository.save(changed)
        assertFalse(repository.addLearnedTarget(target, filters))
        assertEquals(changed, repository.settings.first())
        val disabled = enabled.copy(autoAddMatchedDevicesToLockScreenTargets = false)
        repository.save(disabled)
        assertFalse(repository.addLearnedTarget(target, filters))
        assertEquals(disabled, repository.settings.first())
    }

    @Test
    fun learningAnExistingAddressKeepsItsDisabledFlagAndName() = runBlocking {
        val manual = target.copy(name = "Manual", enableLockScreenScan = false)
        repository.save(enabled.copy(managedTargetDevices = listOf(manual)))
        assertFalse(repository.addLearnedTarget(target.copy(macAddress = "aa-bb-cc-dd-ee-01"), filters))
        assertEquals(listOf(manual), repository.settings.first().managedTargetDevices)
    }
}
