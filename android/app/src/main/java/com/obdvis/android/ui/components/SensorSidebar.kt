package com.obdvis.android.ui.components

import androidx.activity.compose.BackHandler
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.obdvis.android.domain.LivePriority
import com.obdvis.android.domain.model.PidCategory
import com.obdvis.android.domain.model.PidDefinition
import com.obdvis.android.ui.theme.*

@Composable
fun SensorSidebar(
    pids: List<PidDefinition>,
    enabledPids: Set<PidDefinition>,
    latestValues: Map<String, Float>,
    rates: Map<String, Float>?,
    onToggle: (PidDefinition) -> Unit,
    onSetEnabled: (List<PidDefinition>, Boolean) -> Unit,
    normalizeChart: Boolean,
    onToggleNormalize: () -> Unit,
    modifier: Modifier = Modifier,
    priorityPicker: (@Composable (PidDefinition) -> Unit)? = null,
    setPicker: @Composable (Modifier) -> Unit,
    chart: @Composable (Modifier) -> Unit,
) {
    var selecting by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = selecting) { selecting = false }
    BoxWithConstraints(modifier) {
        val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val side = landscape && !selecting
        val panelWidth = (maxWidth * 0.4f).coerceIn(270.dp, 340.dp).coerceAtMost(maxWidth)
        val panelHeight = (maxHeight * 0.4f).coerceIn(100.dp, 216.dp).coerceAtMost(maxHeight)
        val panel = when {
            selecting -> Modifier.fillMaxSize()
            side -> Modifier.width(panelWidth).fillMaxHeight()
            else -> Modifier.fillMaxWidth().height(panelHeight).align(Alignment.BottomCenter)
        }
        // Keep the chart composed so opening the picker preserves pan and zoom.
        val plot = when {
            selecting -> Modifier.size(0.dp)
            side -> Modifier.fillMaxSize().padding(start = panelWidth)
            else -> Modifier.fillMaxSize().padding(bottom = panelHeight)
        }
        Box(plot.clipToBounds()) { chart(Modifier.fillMaxSize()) }
        val count = enabledPids.size
        val responding = rates?.let { hz -> enabledPids.count { (hz[it.id] ?: 0f) > 0f } }
        Column(panel.background(Surface).padding(horizontal = AppSpace.sm)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AppSpace.xs)) {
                setPicker(Modifier.weight(1f))
                TextButton(onClick = { selecting = !selecting }) {
                    Column {
                        Text(if (selecting) "Done" else if (side) "PIDs $count" else "Sensors ($count)")
                        Text(
                            if (rates == null) "Last in view" else "$responding active · %.1f Hz".format(rates.values.sum()),
                            style = MaterialTheme.typography.labelSmall, color = SubText,
                        )
                    }
                    Icon(if (selecting) Icons.Default.ExpandMore else Icons.Default.ExpandLess, null)
                }
                if (!selecting) FilterChip(selected = normalizeChart, onClick = onToggleNormalize,
                    label = { Text("%") }, modifier = Modifier.semantics { contentDescription = "Normalize chart to percent" })
            }
            if (selecting) {
                SensorPicker(pids, enabledPids, latestValues, rates, onToggle, onSetEnabled, priorityPicker)
            } else {
                val plotted = remember(pids, enabledPids, latestValues.keys, rates == null) {
                    pids.filter { it in enabledPids && (rates == null || it.id in latestValues) }
                }
                if (plotted.isEmpty() && rates != null) {
                    Text(
                        if (count == 0) "No PIDs selected. Tap ${if (side) "PIDs" else "Sensors"} to choose."
                        else "$count selected · Waiting for readings…",
                        style = MaterialTheme.typography.bodySmall, color = SubText,
                    )
                }
                LazyColumn {
                    items(plotted, key = { it.id }) { pid ->
                        SensorReading(pid, latestValues[pid.id], rates?.let { it[pid.id] ?: 0f })
                    }
                }
            }
        }
    }
}

@Composable
private fun SensorPicker(
    pids: List<PidDefinition>,
    enabledPids: Set<PidDefinition>,
    latestValues: Map<String, Float>,
    rates: Map<String, Float>?,
    onToggle: (PidDefinition) -> Unit,
    onSetEnabled: (List<PidDefinition>, Boolean) -> Unit,
    priorityPicker: (@Composable (PidDefinition) -> Unit)?,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var selectedOnly by rememberSaveable { mutableStateOf(false) }
    var category by rememberSaveable { mutableStateOf<PidCategory?>(null) }
    val categories = remember(pids) { PidCategory.entries.filter { group -> pids.any { it.category == group } } }
    val matches = remember(pids, enabledPids, query, selectedOnly, category) {
        val term = query.trim()
        pids.filter {
            (!selectedOnly || it in enabledPids) && (category == null || it.category == category) &&
                (it.name.contains(term, true) || it.id.contains(term, true) || it.hex?.equals(term.removePrefix("0x"), true) == true)
        }
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(AppSpace.xxs), contentPadding = PaddingValues(bottom = AppSpace.sm)) {
        item("search") {
            OutlinedTextField(query, { query = it }, singleLine = true,
                label = { Text("Search name or PID") }, modifier = Modifier.fillMaxWidth())
        }
        item("categories") {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(AppSpace.xs)) {
                item {
                    FilterChip(!selectedOnly && category == null, { selectedOnly = false; category = null },
                        { Text("All (${pids.size})") })
                }
                item {
                    FilterChip(selectedOnly, { selectedOnly = true; category = null },
                        { Text("Selected (${enabledPids.size})") })
                }
                items(categories) { group ->
                    FilterChip(category == group, { category = group; selectedOnly = false }, { Text(group.label) })
                }
            }
        }
        item("actions") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (matches.size == 1) "1 match" else "${matches.size} matches", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = SubText)
                TextButton(onClick = { onSetEnabled(matches, true) }, enabled = matches.any { it !in enabledPids }) { Text("All") }
                TextButton(onClick = { onSetEnabled(matches, false) }, enabled = matches.any { it in enabledPids }) { Text("None") }
            }
        }
        for (group in categories) {
            val members = matches.filter { it.category == group }
            if (members.isEmpty()) continue
            item(group.name) {
                Text(group.label.uppercase(), Modifier.padding(top = AppSpace.sm, bottom = AppSpace.xxs),
                    style = AppType.instrumentLabel, color = SubText)
            }
            items(members, key = { it.id }) { pid ->
                val enabled = pid in enabledPids
                Column(Modifier.fillMaxWidth().background(SurfaceVar, MaterialTheme.shapes.small)) {
                    Row(Modifier.fillMaxWidth()
                        .toggleable(enabled, role = Role.Checkbox, onValueChange = { onToggle(pid) })
                        .padding(horizontal = AppSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                        SensorReading(pid, latestValues[pid.id], rates?.let { it[pid.id] ?: 0f }, Modifier.weight(1f), showPid = true)
                        Checkbox(enabled, onCheckedChange = null, modifier = Modifier.padding(start = AppSpace.xs))
                    }
                    if (enabled && pid.hex != null) priorityPicker?.invoke(pid)
                }
            }
        }
        if (matches.isEmpty()) item { Text("No matching sensors", color = SubText) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LivePriorityPicker(pid: PidDefinition, selected: LivePriority, onSelect: (LivePriority) -> Unit) {
    FlowRow(Modifier.padding(horizontal = AppSpace.xs), horizontalArrangement = Arrangement.spacedBy(AppSpace.xs)) {
        Text("Priority", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelMedium, color = SubText)
        for (priority in LivePriority.entries) {
            val label = priority.level.toString()
            FilterChip(selected == priority, { onSelect(priority) }, { Text(label) },
                modifier = Modifier.semantics { contentDescription = "${pid.name} priority $label" })
        }
    }
}

@Composable
private fun SensorReading(pid: PidDefinition, value: Float?, rate: Float?, modifier: Modifier = Modifier, showPid: Boolean = false) {
    Row(modifier.alpha(if (rate == 0f) 0.45f else 1f).fillMaxWidth().heightIn(min = if (showPid) AppSpace.touch else 34.dp),
        horizontalArrangement = Arrangement.spacedBy(AppSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.size(8.dp).background(pid.color, CircleShape))
        Column(Modifier.weight(1f)) {
            Text(pid.name, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (showPid) Text(pid.hex?.let { "PID 0x$it" } ?: "ATRV", style = MaterialTheme.typography.labelSmall, color = SubText)
        }
        Text(value?.let { "%.1f %s".format(it, pid.unit).trimEnd() } ?: "—", style = MaterialTheme.typography.labelMedium)
        if (rate != null) Text("%.1f Hz".format(rate), style = MaterialTheme.typography.labelMedium, color = PrimaryVar)
    }
}
