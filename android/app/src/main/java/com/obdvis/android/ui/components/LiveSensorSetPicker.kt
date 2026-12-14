package com.obdvis.android.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.obdvis.android.domain.LiveSensorSets

private enum class SetDialog { LIST, SAVE_AS, RENAME, DELETE }

@Composable
fun LiveSensorSetPicker(
    sets: LiveSensorSets,
    onSelect: (String) -> Unit,
    onSaveAs: (String) -> Unit,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
    onSaveChanges: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var dialog by rememberSaveable { mutableStateOf<SetDialog?>(null) }
    TextButton(onClick = { dialog = SetDialog.LIST }, modifier = modifier) {
        Column(Modifier.fillMaxWidth()) {
            Text(if (sets.editedIds == null) "Sensor set" else "Modified set", style = MaterialTheme.typography.labelSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(sets.selected.name, Modifier.weight(1f, fill = false), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Default.ArrowDropDown, contentDescription = "Choose sensor set")
            }
        }
    }

    if (dialog == SetDialog.LIST) {
        SensorSetList(sets, onDismiss = { dialog = null }, onSelect = {
            dialog = null
            onSelect(it)
        }, onAction = { dialog = it }, onSaveChanges = {
            dialog = null
            onSaveChanges()
        })
    }

    if (dialog == SetDialog.DELETE) {
        AlertDialog(
            onDismissRequest = { dialog = SetDialog.LIST },
            title = { Text("Delete sensor set?") },
            text = { Text("Delete “${sets.selected.name}” and switch to Default sensors?") },
            confirmButton = {
                TextButton(onClick = { dialog = null; onDelete() }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { dialog = SetDialog.LIST }) { Text("Cancel") } },
        )
    }

    if (dialog == SetDialog.SAVE_AS || dialog == SetDialog.RENAME) {
        val renaming = dialog == SetDialog.RENAME
        var name by rememberSaveable(dialog, sets.selected.id) {
            mutableStateOf(if (renaming) sets.selected.name else "")
        }
        val available = sets.nameAvailable(name, sets.selected.id.takeIf { renaming })
        val length = LiveSensorSets.nameLength(name)
        val limit = LiveSensorSets.MAX_NAME_LENGTH
        val error = when {
            length > limit -> "Use at most $limit characters"
            length > 0 && !available -> "Name already in use"
            else -> null
        }
        AlertDialog(
            onDismissRequest = { dialog = SetDialog.LIST },
            title = { Text(if (renaming) "Rename sensor set" else "Save sensor set") },
            text = {
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Set name") },
                    isError = error != null, supportingText = { Text(error ?: "$length / $limit") })
            },
            confirmButton = {
                TextButton(enabled = available, onClick = {
                    if (renaming) onRename(name) else onSaveAs(name)
                    dialog = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { dialog = SetDialog.LIST }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SensorSetList(
    sets: LiveSensorSets,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
    onAction: (SetDialog) -> Unit,
    onSaveChanges: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).heightIn(max = 560.dp),
            shape = MaterialTheme.shapes.large, tonalElevation = 6.dp) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Sensor sets", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    if (sets.isSavedSet) Box {
                        var actionsOpen by remember { mutableStateOf(false) }
                        IconButton(onClick = { actionsOpen = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Sensor set actions")
                        }
                        DropdownMenu(actionsOpen, onDismissRequest = { actionsOpen = false }) {
                            DropdownMenuItem(text = { Text("Rename set") }, onClick = { onAction(SetDialog.RENAME) })
                            DropdownMenuItem(text = { Text("Delete set") }, onClick = { onAction(SetDialog.DELETE) })
                        }
                    }
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "Close") }
                }
                HorizontalDivider()
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).selectableGroup()) {
                    items(sets.choices, key = { it.id }) { set ->
                        val selected = set.id == sets.selected.id
                        Row(Modifier.fillMaxWidth()
                            .selectable(selected, role = Role.RadioButton, onClick = { onSelect(set.id) })
                            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                                RadioButton(selected = selected, onClick = null)
                            }
                            Text(set.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                HorizontalDivider()
                val canSave = sets.enabledPids.isNotEmpty()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val tint = if (canSave) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    Row(Modifier.weight(1f)
                        .clickable(enabled = canSave, role = Role.Button) { onAction(SetDialog.SAVE_AS) }
                        .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(24.dp), tint = tint)
                        Text("Save as new set", color = tint)
                    }
                    if (sets.isSavedSet && sets.editedIds != null) {
                        TextButton(enabled = canSave, onClick = onSaveChanges) { Text("Save changes") }
                    }
                }
            }
        }
    }
}
