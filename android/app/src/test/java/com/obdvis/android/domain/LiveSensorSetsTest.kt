package com.obdvis.android.domain

import org.junit.Assert.*
import org.junit.Test

class LiveSensorSetsTest {
    @Test fun historyProjectsSavedSetsOntoRecordedSensorsWithoutChangingLive() {
        val live = LiveSensorSets().edit(setOf("rpm", "speed")).saveAs("City").edit(setOf("load"))
        val ids = setOf("speed", "monitor_readiness")
        val choices = live.forRecording(ids)
        assertEquals(ids, choices.first().pidIds)
        assertEquals(setOf("speed"), choices.single { it.name == "City" }.pidIds)
        assertEquals(setOf("speed"), choices.single { it.id == "engine" }.pidIds)
        assertTrue(choices.single { it.id == "temperatures" }.pidIds.isEmpty())
        assertEquals(setOf("load"), live.enabledIds)
        assertEquals(setOf("rpm", "speed"), live.selected.pidIds)
    }

    @Test fun presetsResolveToRegisteredSensorsAndPreserveDefaultSelection() {
        val initial = LiveSensorSets()
        assertEquals(PidRegistry.live.toSet(), initial.enabledPids)
        for (preset in initial.choices) {
            val chosen = initial.select(preset.id)
            assertEquals(preset.pidIds, chosen.enabledPids.map { it.id }.toSet())
            assertFalse(chosen.isSavedSet)
        }
    }

    @Test fun editingPresetAndSavingCopyKeepsOriginalAndSelectsCopy() {
        val preset = LiveSensorSets().select("engine")
        val edited = preset.edit(setOf("rpm", "monitor_readiness"))
        val saved = edited.saveAs("  My engine  ")
        assertEquals("My engine", saved.selected.name)
        assertEquals(edited.enabledPids, saved.enabledPids)
        assertNull(saved.editedIds)
        assertTrue(saved.isSavedSet)
        assertEquals(preset.enabledPids, saved.select("engine").enabledPids)
        assertEquals(edited, edited.saveChanges())
        assertEquals(edited, edited.rename("Custom engine"))
    }

    @Test fun renameKeepsIdentityAndMembershipUntilChangesAreSaved() {
        val saved = LiveSensorSets().select("engine").saveAs("Morning")
        val renamed = saved.edit(setOf("speed")).rename("Evening")
        assertEquals(saved.selected.id, renamed.selected.id)
        assertEquals(saved.selected.pidIds, renamed.selected.pidIds)
        assertEquals(setOf("speed"), renamed.editedIds)
        val updated = renamed.saveChanges()
        assertNull(updated.editedIds)
        assertEquals("Evening", updated.selected.name)
        assertEquals(setOf("speed"), updated.select("engine").select(saved.selected.id).selected.pidIds)
    }

    @Test fun invalidNamesAndEmptySelectionsCannotOverwriteSets() {
        val saved = LiveSensorSets().saveAs("Daily")
        assertEquals(saved, saved.saveAs(" daily "))
        assertEquals(saved, saved.rename(" ENGINE "))
        assertEquals(saved, saved.saveAs("   "))
        val empty = saved.edit(emptySet())
        assertTrue(empty.enabledPids.isEmpty())
        assertEquals(empty, empty.saveAs("Empty"))
        assertEquals(empty, empty.saveChanges())
        assertEquals(saved, empty.edit(saved.selected.pidIds))
    }

    @Test fun newAndRenamedSetsAcceptFiftyCharactersIncludingSupplementaryUnicode() {
        val initial = LiveSensorSets()
        val atLimit = "🚗".repeat(50)
        val tooLong = atLimit + "x"
        assertEquals(initial, initial.saveAs(tooLong))
        val saved = initial.saveAs(" $atLimit ")
        assertEquals(atLimit, saved.selected.name)
        assertEquals(saved, saved.rename(tooLong))
        val renamed = "a".repeat(50)
        assertEquals(renamed, saved.rename(renamed).selected.name)
    }

    @Test fun existingLongNamesCanStillBeSelectedEditedAndRenamed() {
        val old = LiveSensorSet("old", "Long ".repeat(20), setOf("rpm"))
        val selected = LiveSensorSets(saved = listOf(old)).select(old.id)
        assertEquals(old, selected.selected)
        val edited = selected.edit(setOf("coolant")).saveChanges()
        assertEquals(old.name, edited.selected.name)
        assertEquals(old.copy(name = "Short", pidIds = setOf("coolant")), edited.rename("Short").selected)
    }

    @Test fun deletingActiveSetPreservesOtherSetsAndRestoresDefaultSelection() {
        val first = LiveSensorSets().select("engine").saveAs("Morning")
        val both = first.saveAs("Evening")
        val result = both.edit(setOf("speed")).deleteSelected()
        assertEquals(first.saved, result.saved)
        assertEquals(LiveSensorSets.DEFAULT_ID, result.selected.id)
        assertNull(result.editedIds)
        assertEquals(PidRegistry.live.toSet(), result.enabledPids)
        assertEquals(LiveSensorSets(), result.select(first.selected.id).deleteSelected())
    }

    @Test fun deletingAPresetPreservesItsDraftAndSavedSets() {
        val preset = LiveSensorSets().saveAs("Daily").select("engine").edit(setOf("rpm"))
        assertEquals(preset, preset.deleteSelected())
    }
}
