package com.obdvis.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.obdvis.android.domain.polling.PidPriorityGroups
import com.obdvis.android.domain.polling.SensorLink
import com.obdvis.android.ui.theme.*

@Composable
internal fun ConnectionPanelScreen(viewModel: MainViewModel, modifier: Modifier, onBack: () -> Unit) {
    val demo = viewModel.isDemoSession
    val snapshot by viewModel.linkSnapshots.collectAsState(initial = null)
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(AppSpace.md),
        verticalArrangement = Arrangement.spacedBy(AppSpace.sm)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Connection diagnostics", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = onBack) { Text("Overview") }
            }
        }
        val link = snapshot ?: return@LazyColumn
        item {
            Surface(shape = MaterialTheme.shapes.medium, color = Surface) {
                Column(Modifier.fillMaxWidth().padding(AppSpace.md), verticalArrangement = Arrangement.spacedBy(AppSpace.sm)) {
                    val seconds = link.uptimeMs / 1000
                    Text(link.discovery, style = MaterialTheme.typography.titleMedium, color = PrimaryVar)
                    Metric("Connected", "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60))
                    Metric("Read rate · last 10 s", "%.1f Hz".format(link.rateHz))
                    Metric("Median response", link.medianMs?.let { "%.1f ms".format(it) } ?: "—")
                    Metric("Slowest response", link.worstMs?.let { "$it ms" } ?: "—")
                    Text("Latency uses the last 100 successful ECU reads. Adapter voltage is excluded.",
                        style = MaterialTheme.typography.bodySmall, color = SubText)
                    HorizontalDivider(color = Border)
                    Metric("Failed polls", link.failures.toString())
                    Metric("Transport errors", link.transportErrors.toString())
                    Metric("Unusable replies", (link.failures - link.transportErrors).toString())
                }
            }
        }
        item {
            val selected = link.sensors.filter { it.pid.hex != null }
            Text("Selected sensors · ${link.sensors.size}", style = MaterialTheme.typography.titleMedium)
            if (selected.any { it.supported != null }) {
                val source = if (demo) "simulated" else "advertised"
                Text("${selected.count { it.supported == true }} of ${selected.size} selected ECU sensors $source",
                    style = MaterialTheme.typography.bodySmall, color = SubText)
            } else if (link.sensors.isEmpty()) {
                Text("Choose sensors in Live to start polling.", color = SubText)
            }
        }
        items(link.sensors.sortedBy { it.supported == false }, key = { it.pid.id }) { sensor -> SensorLinkRow(sensor, demo) }
    }
}

@Composable
private fun Metric(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AppSpace.sm)) {
        Text(label, Modifier.weight(1f), color = SubText)
        Text(value, style = AppType.numeric)
    }
}

@Composable
private fun SensorLinkRow(sensor: SensorLink, demo: Boolean) {
    val age = sensor.ageMs
    val stale = age != null && age > PidPriorityGroups.displayMaxAgeMs(sensor.pid.id)
    val status = when {
        sensor.supported == false -> if (demo) "Not simulated" else "Not advertised"
        sensor.retryMs > 0 -> "Retry in ${(sensor.retryMs + 999) / 1000} s"
        age == null -> "Waiting"
        stale -> "Stale"
        else -> "Receiving"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AppSpace.xxs)) {
        Row(horizontalArrangement = Arrangement.spacedBy(AppSpace.sm)) {
            Text(sensor.pid.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(status, style = MaterialTheme.typography.labelMedium,
                color = if (stale || sensor.retryMs > 0) Warning else PrimaryVar)
        }
        val last = age?.let { "%.1f s ago".format(it / 1000.0) } ?: "—"
        Text("${sensor.pid.hex?.let { "01 $it" } ?: "ATRV"} · Last read $last · ${sensor.failures} failed",
            style = MaterialTheme.typography.bodySmall, color = SubText)
        HorizontalDivider(color = Border)
    }
}
