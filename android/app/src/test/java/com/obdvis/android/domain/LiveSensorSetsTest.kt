package com.obdvis.android.domain

import com.obdvis.android.domain.polling.PriorityPollScheduler
import org.junit.Assert.*
import org.junit.Test

class LiveSensorSetsTest {
    @Test fun startupKeepsDefaultAndNonEmptyDrafts() {
        val fresh = LiveSensorSets().forStartup()
        assertTrue(fresh.enabledPids.isNotEmpty())
        assertEquals(PidRegistry.live.toSet(), fresh.enabledPids)
        val draft = fresh.select("engine").edit(setOf("rpm")).withPriority("rpm", LivePriority.HIGH)
        assertSame(draft, draft.forStartup())
    }

    @Test fun startupRecoversEmptyDraftWithoutLosingPrioritiesOrSavedSets() {
        val saved = LiveSensorSets().select("engine").saveAs("Morning")
            .withPriority("speed", LivePriority.HIGH)
        val empty = saved.edit(emptySet())
        assertTrue(empty.enabledPids.isEmpty())
        assertEquals(saved, empty.forStartup())
        assertTrue(LiveSensorSets().select(LiveSensorSets.HEALTH_ID)
            .edit(emptySet()).forStartup().usingHealthPreset)
    }

    @Test fun startupFallsBackToDefaultWhenSavedSetHasNoKnownPids() {
        val saved = listOf(LiveSensorSet("old", "Old sensors", emptySet()))
        val restored = LiveSensorSets(saved, "old").forStartup()
        assertEquals(LiveSensorSets.DEFAULT_ID, restored.selected.id)
        assertEquals(saved, restored.saved)
        assertEquals(PidRegistry.live.toSet(), restored.enabledPids)
    }

    @Test fun priorityOnlyEditsSaveResetAndStayLocalToTheSet() {
        val engine = LiveSensorSets().select("engine")
        val saved = engine.withPriority("coolant", LivePriority.HIGH).saveAs("City")
        assertFalse(saved.modified)
        assertEquals(LivePriority.NORMAL, saved.select("engine").priorityOf("coolant"))
        val draft = saved.withPriority("coolant", LivePriority.NORMAL)
        assertTrue(draft.modified)
        assertEquals(emptyMap<String, LivePriority>(), draft.editedPriorities)
        assertEquals(saved, draft.withPriority("coolant", LivePriority.HIGH))
        assertEquals(saved, draft.select(saved.selected.id))
        val updated = draft.saveChanges().select("engine").select(saved.selected.id)
        assertFalse(updated.modified)
        assertEquals(LivePriority.NORMAL, updated.priorityOf("coolant"))
    }

    @Test fun onlySelectedEcuPidsCanHaveSavedPriorities() {
        val selection = LiveSensorSets().edit(setOf("rpm", "speed", "obd_voltage"))
        assertEquals(selection, selection.withPriority("obd_voltage", LivePriority.HIGH))
        assertEquals(selection, selection.withPriority("load", LivePriority.HIGH))
        val draft = selection.withPriority("rpm", LivePriority.LOW)
        val saved = draft.edit(setOf("speed")).saveAs("Speed")
        assertTrue(saved.priorities.isEmpty())
    }

    @Test fun higherPriorityGetsMoreReadsWithTwoOrMorePidsInEitherOrder() {
        for (ids in listOf(listOf("speed", "rpm"), listOf("speed", "rpm", "load"))) {
            val selection = LiveSensorSets().edit(ids.toSet()).withPriority("speed", LivePriority.HIGH)
                .withPriority("load", LivePriority.LOW)
            val pids = selection.enabledPids.toList()
            for (order in listOf(pids, pids.reversed())) {
                var now = 0L
                val scheduler = PriorityPollScheduler { now }
                val counts = List(300) {
                    val pid = scheduler.nextLivePid(order, selection::weightOf)!!
                    now += 80L
                    scheduler.recordResponse(pid.id, true)
                    pid.id
                }.groupingBy { it }.eachCount()
                assertEquals(ids.toSet(), counts.keys)
                assertTrue(counts.getValue("speed") > counts.getValue("rpm"))
                if ("load" in ids) assertTrue(counts.getValue("rpm") > counts.getValue("load"))
            }
        }
    }

    @Test fun fiveLevelsShareFifteenRequestsInProportionToTheirLevels() {
        val ids = listOf("rpm", "speed", "coolant", "load", "throttle")
        assertEquals((1..5).toList(), LivePriority.entries.map { it.level })
        var selection = LiveSensorSets().edit(ids.toSet())
        ids.zip(LivePriority.entries).forEach { (id, priority) ->
            selection = selection.withPriority(id, priority)
        }
        val saved = selection.saveAs("Five levels")
        val scheduler = PriorityPollScheduler { 0L }
        repeat(10) {
            val counts = List(15) {
                scheduler.nextLivePid(saved.enabledPids.toList(), saved::weightOf)!!.id
            }.groupingBy { it }.eachCount()
            assertEquals((1..5).toList(), ids.map { counts[it] })
        }
    }

    @Test fun liveRatioFollowsPriorityChangesAndSkipsUnavailablePids() {
        var now = 0L
        val scheduler = PriorityPollScheduler { now }
        var selection = LiveSensorSets().edit(setOf("rpm", "speed")).withPriority("rpm", LivePriority.HIGH)
        fun next() = scheduler.nextLivePid(selection.enabledPids.toList(), selection::weightOf)!!.id
        assertEquals(5, List(8) { next() }.count { it == "rpm" })
        selection = selection.withPriority("speed", LivePriority.LOW)
        assertEquals(5, List(6) { next() }.count { it == "rpm" })
        scheduler.recordResponse("rpm", false)
        repeat(10) { assertEquals("speed", next()) }
        now += 2_000L
        assertEquals("rpm", next())
        scheduler.recordResponse("rpm", true)
        selection = selection.withPriority("rpm", LivePriority.LOW)
        assertEquals(5, List(10) { next() }.count { it == "rpm" })
    }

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
