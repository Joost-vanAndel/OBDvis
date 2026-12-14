package com.obdvis.android.domain

import com.obdvis.android.domain.model.PidDefinition
import java.util.UUID

data class LiveSensorSet(val id: String, val name: String, val pidIds: Set<String>)

data class LiveSensorSets(
    val saved: List<LiveSensorSet> = emptyList(),
    val selectedId: String = DEFAULT_ID,
    val editedIds: Set<String>? = null,
) {
    val choices = presets + saved
    val selected = choices.firstOrNull { it.id == selectedId } ?: presets.first()
    val isSavedSet = selected in saved
    val enabledIds = editedIds ?: selected.pidIds
    val enabledPids: Set<PidDefinition> = enabledIds.mapNotNullTo(linkedSetOf(), PidRegistry.byId::get)

    /** Project saved choices onto one drive without editing the Live selection. */
    fun forRecording(recorded: Set<String>): List<LiveSensorSet> =
        listOf(LiveSensorSet("recorded", "All recorded", recorded)) +
            choices.map { it.copy(pidIds = it.pidIds.intersect(recorded)) }

    fun select(id: String): LiveSensorSets {
        if (choices.none { it.id == id }) return this
        return copy(selectedId = id, editedIds = null)
    }

    fun edit(ids: Set<String>) = copy(editedIds = ids.takeUnless { it == selected.pidIds })

    fun nameAvailable(name: String, exceptId: String? = null): Boolean {
        val trimmed = name.trim()
        return nameLength(trimmed) in 1..MAX_NAME_LENGTH &&
            choices.none { it.id != exceptId && it.name.equals(trimmed, ignoreCase = true) }
    }

    fun saveAs(name: String): LiveSensorSets {
        if (!nameAvailable(name) || enabledPids.isEmpty()) return this
        val set = LiveSensorSet(UUID.randomUUID().toString(), name.trim(), enabledIds)
        return LiveSensorSets(saved + set, set.id)
    }

    fun rename(name: String): LiveSensorSets {
        if (!isSavedSet || !nameAvailable(name, selected.id)) return this
        return replaceSelected(selected.copy(name = name.trim()))
    }

    fun deleteSelected(): LiveSensorSets {
        if (!isSavedSet) return this
        return LiveSensorSets(saved = saved.filterNot { it.id == selected.id })
    }

    fun saveChanges(): LiveSensorSets {
        if (!isSavedSet || editedIds.isNullOrEmpty()) return this
        return replaceSelected(selected.copy(pidIds = editedIds)).copy(editedIds = null)
    }

    private fun replaceSelected(updated: LiveSensorSet) =
        copy(saved = saved.map { if (it.id == selected.id) updated else it })

    companion object {
        const val MAX_NAME_LENGTH = 50
        fun nameLength(name: String): Int = name.trim().run { codePointCount(0, length) }

        const val DEFAULT_ID = "default"
        val presets = listOf(
            LiveSensorSet(DEFAULT_ID, "Default sensors", PidRegistry.live.mapTo(linkedSetOf()) { it.id }),
            LiveSensorSet("engine", "Engine", setOf("rpm", "speed", "load", "throttle", "coolant")),
            LiveSensorSet("fuel-trim", "Fuel trim", setOf("rpm", "stft", "ltft", "stft2", "ltft2")),
            LiveSensorSet("temperatures", "Temperatures", setOf("coolant", "oil_temp", "intake_temp", "ambient_temp")),
        )
    }
}
