package com.obdvis.android.data.history

import android.content.Context
import com.obdvis.android.domain.health.DtcReadResult
import com.obdvis.android.domain.health.CodeClear
import org.json.JSONArray
import org.json.JSONObject

/** Codes observed immediately before an acknowledged clear, grouped by Bluetooth adapter. */
internal class ClearedCodeHistory(context: Context) {
    private val prefs = context.getSharedPreferences("dtc_clear_history", Context.MODE_PRIVATE)

    fun load(adapter: String): List<CodeClear> {
        val records = JSONArray(prefs.getString(adapter, "[]"))
        return List(records.length()) { index ->
            val record = records.getJSONObject(index)
            CodeClear(record.getLong("time"), DtcReadResult(
                stored = record.getJSONArray("stored").strings(),
                pending = record.getJSONArray("pending").strings(),
            ))
        }
    }

    fun prepend(adapter: String, entry: CodeClear): List<CodeClear> {
        val entries = listOf(entry) + load(adapter)
        val records = JSONArray()
        for ((time, codes) in entries) {
            records.put(JSONObject().put("time", time)
                .put("stored", JSONArray(codes.stored)).put("pending", JSONArray(codes.pending)))
        }
        prefs.edit().putString(adapter, records.toString()).apply()
        return entries
    }

    private fun JSONArray.strings() = List(length()) { getString(it) }
}
