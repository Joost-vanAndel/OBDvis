package com.obdvis.android.domain

import com.obdvis.android.domain.model.PidDefinition
import com.obdvis.android.domain.polling.PidPriorityGroups
import java.util.UUID

// Keep the stored names of the original three levels.
enum class LivePriority(val level: Int) {
    LOW(1), BELOW_NORMAL(2), NORMAL(3), ABOVE_NORMAL(4), HIGH(5);

    val weight: Float get() = level.toFloat()
}

data class LiveSensorSet(
    val id: String,
    val name: String,
    val pidIds: Set<String>,
    val priorities: Map<String, LivePriority> = emptyMap(),
)

data class LiveSensorSets(
    val saved: List<LiveSensorSet> = emptyList(),
    val selectedId: String = DEFAULT_ID,
    val editedIds: Set<String>? = null,
    val editedPriorities: Map<String, LivePriority>? = null,
) {
    val choices = presets + saved
    val selected = choices.firstOrNull { it.id == selectedId } ?: presets.first()
    val isSavedSet = selected in saved
    val enabledIds = editedIds ?: selected.pidIds
    val priorities = editedPriorities ?: selected.priorities
    val modified = editedIds != null || editedPriorities != null

    val usingHealthPreset = selected.id == HEALTH_ID && !modified

    fun priorityOf(id: String) = priorities[id] ?: LivePriority.NORMAL
    fun weightOf(id: String) = priorityOf(id).weight

    fun withPriority(id: String, priority: LivePriority): LiveSensorSets {
        if (id !in enabledIds || PidRegistry.byId[id]?.hex == null) return this
        val updated = if (priority == LivePriority.NORMAL) priorities - id else priorities + (id to priority)
        return copy(editedPriorities = updated.takeUnless { it == selected.priorities })
    }

    private fun prioritiesToSave() = priorities.filterKeys { it in enabledIds }

    val enabledPids: Set<PidDefinition> = enabledIds.mapNotNullTo(linkedSetOf(), PidRegistry.byId::get)

    /** Project saved choices onto one drive without editing the Live selection. */
    fun forRecording(recorded: Set<String>): List<LiveSensorSet> =
        listOf(LiveSensorSet("recorded", "All recorded", recorded)) +
            choices.map { it.copy(pidIds = it.pidIds.intersect(recorded)) }

    /** None is useful while editing, but an empty draft would stop polling across the app. */
    internal fun forStartup(): LiveSensorSets {
        if (enabledPids.isNotEmpty()) return this
        val restored = copy(editedIds = null)
        return if (restored.enabledPids.isNotEmpty()) restored else select(DEFAULT_ID)
    }

    fun select(id: String): LiveSensorSets {
        if (choices.none { it.id == id }) return this
        return copy(selectedId = id, editedIds = null, editedPriorities = null)
    }

    fun edit(ids: Set<String>) = copy(editedIds = ids.takeUnless { it == selected.pidIds })

    fun nameAvailable(name: String, exceptId: String? = null): Boolean {
        val trimmed = name.trim()
        return nameLength(trimmed) in 1..MAX_NAME_LENGTH &&
            choices.none { it.id != exceptId && it.name.equals(trimmed, ignoreCase = true) }
    }

    fun saveAs(name: String): LiveSensorSets {
        if (!nameAvailable(name) || enabledPids.isEmpty()) return this
        val set = LiveSensorSet(UUID.randomUUID().toString(), name.trim(), enabledIds, prioritiesToSave())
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
        if (!isSavedSet || !modified || enabledIds.isEmpty()) return this
        return replaceSelected(selected.copy(pidIds = enabledIds, priorities = prioritiesToSave()))
            .copy(editedIds = null, editedPriorities = null)
    }

    private fun replaceSelected(updated: LiveSensorSet) =
        copy(saved = saved.map { if (it.id == selected.id) updated else it })

    companion object {
        const val MAX_NAME_LENGTH = 50
        fun nameLength(name: String): Int = name.trim().run { codePointCount(0, length) }

        const val DEFAULT_ID = "default"
        const val HEALTH_ID = "auto-diagnostics"
        private val healthPreset = LiveSensorSet(
            HEALTH_ID, "Auto diagnostics", PidRegistry.health.mapTo(linkedSetOf()) { it.id },
            PidRegistry.health.filter { it.hex != null }.associate { pid ->
                pid.id to LivePriority.entries.single { it.weight == PidPriorityGroups.diagnosticWeightOf(pid.id) }
            },
        )
        val presets = listOf(
            LiveSensorSet(DEFAULT_ID, "Default sensors", PidRegistry.live.mapTo(linkedSetOf()) { it.id }),
            healthPreset,
            LiveSensorSet("engine", "Engine", setOf("rpm", "speed", "load", "throttle", "coolant")),
            LiveSensorSet("fuel-trim", "Fuel trim", setOf("rpm", "stft", "ltft", "stft2", "ltft2")),
            LiveSensorSet("temperatures", "Temperatures", setOf("coolant", "oil_temp", "intake_temp", "ambient_temp")),
        )
    }
}
