package com.obdvis.android

import android.content.Context
import com.obdvis.android.domain.LivePriority
import com.obdvis.android.domain.LiveSensorSet
import com.obdvis.android.domain.LiveSensorSets
import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.health.FindingSeverity
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

class AppSettings(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("obdvis_settings", Context.MODE_PRIVATE)

    var liveSeconds: Int
        get() = prefs.getInt("live_seconds", DEFAULT_LIVE_SECONDS)
        set(value) { prefs.edit().putInt("live_seconds", value).apply() }

    var lastAdapterAddress: String?
        get() = prefs.getString("last_adapter_address", null)
        set(value) { prefs.edit().putString("last_adapter_address", value).apply() }

    var livePrioritiesEnabled: Boolean
        get() = prefs.getBoolean("live_priorities", false)
        set(value) { prefs.edit().putBoolean("live_priorities", value).apply() }

    var liveSensorSets: LiveSensorSets
        get() {
            val stored = prefs.getString("live_sensor_sets", null) ?: return LiveSensorSets()
            return try {
                val data = JSONObject(stored)
                val sets = data.getJSONArray("saved")
                val saved = List(sets.length()) { index ->
                    val set = sets.getJSONObject(index)
                    LiveSensorSet(
                        set.getString("id"), set.getString("name"), set.getJSONArray("pids").pidIds(),
                        set.optJSONObject("priorities")?.priorities().orEmpty(),
                    )
                }
                val selection = LiveSensorSets(saved).select(data.getString("selected"))
                val edited = data.optJSONArray("edited")
                val draft = if (edited == null) selection else selection.edit(edited.pidIds())
                draft.copy(editedPriorities = data.optJSONObject("editedPriorities")?.priorities()).forStartup()
            } catch (_: JSONException) {
                LiveSensorSets()
            }
        }
        set(value) {
            val saved = JSONArray()
            for (set in value.saved) {
                saved.put(JSONObject().put("id", set.id).put("name", set.name).put("pids", JSONArray(set.pidIds))
                    .put("priorities", JSONObject(set.priorities.mapValues { it.value.name })))
            }
            val data = JSONObject().put("saved", saved).put("selected", value.selected.id)
            value.editedIds?.let { data.put("edited", JSONArray(it)) }
            value.editedPriorities?.let { priorities ->
                data.put("editedPriorities", JSONObject(priorities.mapValues { it.value.name }))
            }
            prefs.edit().putString("live_sensor_sets", data.toString()).apply()
        }

    private fun JSONObject.priorities(): Map<String, LivePriority> = buildMap {
        for (id in keys()) {
            if (PidRegistry.byId[id]?.hex == null) continue
            val priority = LivePriority.entries.find { it.name == optString(id) } ?: continue
            if (priority != LivePriority.NORMAL) put(id, priority)
        }
    }

    private fun JSONArray.pidIds(): Set<String> = buildSet {
        for (index in 0 until length()) {
            val id = getString(index)
            if (id in PidRegistry.byId) add(id)
        }
    }

    var backgroundCheckIntervalMs: Long
        get() = prefs.getLong("bg_check_interval_ms", DEFAULT_BG_INTERVAL_MS).coerceAtLeast(DEFAULT_BG_INTERVAL_MS)
        set(v) { prefs.edit().putLong("bg_check_interval_ms", v).apply() }

    var requestedDriveNotification: Boolean
        get() = prefs.getBoolean("requested_drive_notification", false)
        set(v) { prefs.edit().putBoolean("requested_drive_notification", v).apply() }

    var autoDtcRead: Boolean
        get() = prefs.getBoolean("auto_dtc_read", false)
        set(v) { prefs.edit().putBoolean("auto_dtc_read", v).apply() }

    var notificationsEnabled: Boolean
        get() = prefs.getBoolean("notifications_enabled", false)
        set(v) { prefs.edit().putBoolean("notifications_enabled", v).apply() }

    var notificationMinSeverity: FindingSeverity
        get() = FindingSeverity.valueOf(
            prefs.getString("notification_min_severity", FindingSeverity.MEDIUM.name)!!
        )
        set(v) { prefs.edit().putString("notification_min_severity", v.name).apply() }

    companion object {
        const val DEFAULT_LIVE_SECONDS = 90
        const val DEFAULT_BG_INTERVAL_MS = 1_000L
    }
}
