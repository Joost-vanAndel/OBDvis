package com.obdvis.android.ui

import com.obdvis.android.domain.DemoSession
import com.obdvis.android.domain.LivePriority
import com.obdvis.android.domain.LiveSensorSets
import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.polling.PidPriorityGroups
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SensorSelectionTest {
    @Test fun demoSkipsUnsimulatedSensorsWithoutReportingAdapterFailures() = runBlocking {
        val selected = listOf("oil_temp", "rpm").map { PidRegistry.byId.getValue(it) }
        val session = DemoSession(enabledPids = { selected })
        val readings = withTimeout(3_000) { session.readings().take(2).toList() }
        assertEquals(listOf("rpm", "rpm"), readings.map { it.pidId })
        val snapshot = session.diagnostics.snapshot(selected, 0f)
        assertEquals(listOf(false, true), snapshot.sensors.map { it.supported })
        assertEquals(0L, snapshot.failures)
    }

    @Test fun demoUsesTheNewSelectionOnTheNextRequest() = runBlocking {
        val vm = MainViewModel()
        vm.selectSensorSet("engine")
        val session = DemoSession(enabledPids = vm::selectedPids, liveWeightFn = vm::liveWeightFn)
        val samples = withTimeout(3_000) {
            session.readings().onEach {
                vm.selectSensorSet("temperatures")
                vm.setActiveTab(ActiveTab.HEALTH)
            }.take(2).toList()
        }
        assertEquals("rpm", samples.first().pidId)
        assertTrue(samples.last().pidId in vm.liveSensorSets.value.enabledIds)
    }

    @Test fun tabsFocusAndBackgroundKeepTheSelectedSensorsAndPriorities() {
        val vm = MainViewModel()
        vm.selectSensorSet("engine")
        vm.updateLivePrioritiesEnabled(true)
        vm.setLivePriority("speed", LivePriority.HIGH)
        vm.togglePid(PidRegistry.byId.getValue("rpm"))
        val expected = setOf("speed", "load", "throttle", "coolant")
        for (tab in ActiveTab.entries) {
            vm.setActiveTab(tab)
            for (foreground in listOf(true, false)) {
                vm.setForegrounded(foreground)
                if (tab == ActiveTab.HEALTH) vm.setFuelTrimFocused(true)
                assertEquals(expected, vm.selectedPids().map { it.id }.toSet())
                assertEquals(5f, vm.liveWeightFn()!!.invoke("speed"))
            }
        }
        vm.updateLivePrioritiesEnabled(false)
        assertNull(vm.liveWeightFn())
        vm.disableAllPids()
        vm.setActiveTab(ActiveTab.HEALTH)
        assertTrue(vm.selectedPids().isEmpty())
    }

    @Test fun diagnosticsRequiresExplicitSelectionAndCanBeRestoredAfterEdits() {
        val vm = MainViewModel()
        vm.selectSensorSet("temperatures")
        vm.saveSensorSetAs("My sensors")
        val saved = vm.liveSensorSets.value.selected
        vm.setActiveTab(ActiveTab.HEALTH)
        assertEquals(saved, vm.liveSensorSets.value.selected)
        assertFalse(vm.liveSensorSets.value.usingHealthPreset)
        vm.selectSensorSet(LiveSensorSets.HEALTH_ID)
        assertTrue(vm.liveSensorSets.value.usingHealthPreset)
        assertEquals(PidRegistry.health, vm.selectedPids())
        vm.updateLivePrioritiesEnabled(true)
        for (pid in PidRegistry.health.filter { it.hex != null }) {
            assertEquals(PidPriorityGroups.diagnosticWeightOf(pid.id), vm.liveWeightFn()!!.invoke(pid.id))
        }
        vm.setLivePriority("rpm", LivePriority.LOW)
        assertFalse(vm.liveSensorSets.value.usingHealthPreset)
        vm.selectSensorSet(LiveSensorSets.HEALTH_ID)
        vm.setActiveTab(ActiveTab.LIVE)
        assertTrue(vm.liveSensorSets.value.usingHealthPreset)
        vm.togglePid(PidRegistry.byId.getValue("monitor_readiness"))
        assertFalse(vm.liveSensorSets.value.usingHealthPreset)
        vm.selectSensorSet(saved.id)
        assertEquals(saved, vm.liveSensorSets.value.selected)
    }
}
