package com.obdvis.android.ui

import com.obdvis.android.ui.components.AppHeader
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.obdvis.android.domain.health.FindingSeverity
import com.obdvis.android.ui.theme.*

@Composable
fun SettingsScreen(viewModel: MainViewModel, onBack: () -> Unit) {
    val bgCheckIntervalMs by viewModel.bgCheckIntervalMs.collectAsState()
    val notificationsEnabled by viewModel.notificationsEnabled.collectAsState()
    val notificationMinSeverity by viewModel.notificationMinSeverity.collectAsState()
    val context = LocalContext.current

    // Local text state for the interval field; sync from ViewModel when it changes externally
    var intervalText by remember {
        mutableStateOf((bgCheckIntervalMs / 1000L).toString())
    }

    val notificationPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) viewModel.updateNotificationsEnabled(true)
    }

    fun requestNotificationEnable() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) viewModel.updateNotificationsEnabled(true)
            else notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.updateNotificationsEnabled(true)
        }
    }

    OBDvisTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Background),
        ) {
            AppHeader("Settings", onBack = onBack)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                SettingsSection(title = "Live chart") {
                    val seconds by viewModel.liveSeconds.collectAsState()
                    var input by remember { mutableStateOf(seconds.toString()) }
                    val duration = input.toIntOrNull()
                    OutlinedTextField(
                        value = input,
                        onValueChange = { text ->
                            input = text
                            text.toIntOrNull()?.takeIf { it > 0 }?.let(viewModel::updateLiveSeconds)
                        },
                        label = { Text("Default window (seconds)") },
                        supportingText = { Text(if (duration == null || duration <= 0)
                            "Enter a positive whole number. Current setting is $seconds s."
                            else "Used when opening or resetting Live.") },
                        isError = duration == null || duration <= 0,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    LivePrioritySetting(viewModel)
                }
                SettingsSection(title = "Background health checks") {
                    Text(
                        "1 second = continuous (default). Longer intervals reduce analysis work but may miss short events. Sensor recording continues at full speed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SubText,
                    )
                    Spacer(Modifier.height(12.dp))

                    val seconds = intervalText.toLongOrNull()
                    val isError = seconds == null || seconds !in 1..Long.MAX_VALUE / 1000L

                    OutlinedTextField(
                        value = intervalText,
                        onValueChange = { raw ->
                            val filtered = raw.filter { it.isDigit() }
                            intervalText = filtered
                            val s = filtered.toLongOrNull()
                            if (s != null && s in 1..Long.MAX_VALUE / 1000L) viewModel.updateBgCheckInterval(s * 1000L)
                        },
                        label = { Text("Interval (seconds)", color = SubText) },
                        isError = isError,
                        supportingText = if (isError) {
                            { Text("Enter a number greater than 0", color = MaterialTheme.colorScheme.error) }
                        } else null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = OnSurface,
                            unfocusedTextColor = OnSurface,
                            focusedBorderColor = Primary,
                            unfocusedBorderColor = ControlOutline,
                            cursorColor = Primary,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                HorizontalDivider(color = Border)

                SettingsSection(title = "Fault codes") {
                    val autoDtcRead by viewModel.autoDtcRead.collectAsState()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Automatic DTC reads", style = MaterialTheme.typography.bodyMedium, color = OnSurface)
                            Text(
                                "Read stored and pending codes during health checks, at most once every 5 minutes. You can always read codes manually on the DTC tab.",
                                style = MaterialTheme.typography.bodySmall,
                                color = SubText,
                            )
                        }
                        Switch(
                            modifier = Modifier.padding(start = AppSpace.md).semantics { contentDescription = "Automatic DTC reads" },
                            checked = autoDtcRead,
                            onCheckedChange = viewModel::updateAutoDtcRead,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Primary,
                                checkedTrackColor = Primary.copy(alpha = 0.4f),
                            ),
                        )
                    }
                }

                HorizontalDivider(color = Border)

                SettingsSection(title = "Notifications") {
                    Text(
                        "The drive notification stays active during Bluetooth drives and appears in the background during demos. Allow notifications and enable Connection Status in Android.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SubText,
                    )
                    TextButton(onClick = {
                        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        } else {
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                        }
                        context.startActivity(intent)
                    }) {
                        Text("Open Android notification settings")
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Notify on findings", style = MaterialTheme.typography.bodyMedium, color = OnSurface)
                            Text(
                                "Send a notification when background checks detect issues",
                                style = MaterialTheme.typography.bodySmall,
                                color = SubText,
                            )
                        }
                        Switch(
                            modifier = Modifier.padding(start = AppSpace.md).semantics { contentDescription = "Notify on findings" },
                            checked = notificationsEnabled,
                            onCheckedChange = { enabled ->
                                if (enabled) requestNotificationEnable()
                                else viewModel.updateNotificationsEnabled(false)
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Primary,
                                checkedTrackColor = Primary.copy(alpha = 0.4f),
                            ),
                        )
                    }

                    if (notificationsEnabled) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Minimum severity",
                            style = MaterialTheme.typography.bodySmall,
                            color = SubText,
                        )
                        Spacer(Modifier.height(4.dp))
                        severityOptions.forEach { (label, severity) ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().heightIn(min = AppSpace.touch)
                                    .selectable(selected = notificationMinSeverity == severity, role = Role.RadioButton,
                                        onClick = { viewModel.updateNotificationMinSeverity(severity) }),
                            ) {
                                RadioButton(
                                    selected = notificationMinSeverity == severity,
                                    onClick = null,
                                    colors = RadioButtonDefaults.colors(selectedColor = Primary),
                                )
                                Text(
                                    label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = OnSurface,
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LivePrioritySetting(viewModel: MainViewModel) {
    val enabled by viewModel.livePrioritiesEnabled.collectAsState()
    var showInfo by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("PID priorities (advanced)", Modifier.weight(1f))
        IconButton(onClick = { showInfo = true }) {
            Icon(Icons.Outlined.Info, contentDescription = "How PID priorities affect readings", tint = SubText)
        }
        Switch(checked = enabled, onCheckedChange = viewModel::updateLivePrioritiesEnabled,
            modifier = Modifier.semantics { contentDescription = "PID priorities" })
    }
    if (showInfo) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text("PID priorities") },
            text = {
                Text(
                    "In Live → Sensors, choose a level from 1 to 5 for each PID. Level 3 is the default. " +
                        "Your selection applies across all tabs and in the background. Save the sensor set to keep your choices.\n\n" +
                        "Each level sets how often a PID is requested compared with level 1.\n\n" +
                        "1     1×     Lowest\n" +
                        "2     2×\n" +
                        "3     3×     Normal\n" +
                        "4     4×\n" +
                        "5     5×     Highest\n\n" +
                        "For example, with only RPM at 5 and speed at 3, RPM gets 5 of every 8 requests " +
                        "and speed gets 3. That’s about 1.67× as often. Equal levels share requests evenly.\n\n" +
                        "Raising one PID’s priority leaves fewer readings for others. Adapter speed and " +
                        "missed responses affect the actual Hz shown in Live. OBD port voltage has its own schedule.\n\n" +
                        "Switching this off restores automatic polling and keeps your saved priorities.",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = { TextButton(onClick = { showInfo = false }) { Text("OK") } },
        )
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        Text(title, style = MaterialTheme.typography.titleSmall, color = OnSurface)
        Spacer(Modifier.height(12.dp))
        content()
    }
}

private val severityOptions = listOf(
    "Any finding (Info and above)" to FindingSeverity.INFO,
    "Low severity and above"       to FindingSeverity.LOW,
    "Medium severity and above"    to FindingSeverity.MEDIUM,
    "High severity only"           to FindingSeverity.HIGH,
)
