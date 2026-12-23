# OBDvis

OBDvis is an Android app for monitoring, visualising, and interpreting live OBD-II data from
an ELM327 Bluetooth adapter. It combines real-time gauges and charts with a strong focus on
diagnostics, turning sensor values into explainable health findings using explicit rules,
rolling time windows, and driving context.

It also includes DTC reading and clearing, fuel-trim analysis, post-drive summaries, demo
mode, CSV export, and a read-only Android Auto companion surface.

The app is intentionally small in architecture: one Android app module, one activity, Jetpack
Compose UI, Kotlin coroutines/StateFlow, and no third-party architecture framework.

## Screenshots

Captured in demo mode with simulated sensor readings and fault codes. Select a screenshot to view it at full size.

| Overview | Live chart | Health | DTCs | Post-drive |
|---|---|---|---|---|
| [<img src="screenshots/overview.png" alt="RPM and speed gauges with temperature readings and G-force" width="180">](screenshots/overview.png) | [<img src="screenshots/live-chart.png" alt="Normalized traces for the five sensors in the Engine set" width="180">](screenshots/live-chart.png) | [<img src="screenshots/health.png" alt="Health findings showing fault codes and a possible charging issue at 12.2 V" width="180">](screenshots/health.png) | [<img src="screenshots/dtcs.png" alt="Stored fault codes P0300 and P0420" width="180">](screenshots/dtcs.png) | [<img src="screenshots/post-drive.png" alt="Drive summary with recorded trip statistics" width="180">](screenshots/post-drive.png) |

[Earlier UI redesign previews and validation notes (0.1.13)](docs/ui-redesign/README.md)

## Features

- Explainable, rule-based health checks with severity, confidence, supporting evidence,
  and clear data-limitations reporting.
- Rolling diagnostics for fuel trims, O2 sensors, temperatures, idle stability, charging,
  fuel-system state, emissions monitors, and other supported signals.
- Driving-context analysis shows idle, cruise, acceleration, and deceleration alongside engine
  warm-up. The post-drive report shows the share of the drive spent warming up.
- Fuel Trim Deep Dive with 60-second trends, per-bank values, and focused findings.
- Stored and pending DTC reading, generic system guidance, user-initiated web search,
  and clear-code confirmation. If either scan fails, the DTC screen labels that mode
  unavailable and shows when its previous codes were read. After a clear, the app
  reports whether it could verify the result.
- Persistent finding history and a post-drive summary with occurrences, operating-state
  breakdown, and peak values.
- Overview with prominent speed, an RPM arc, coolant and voltage readings, vehicle state, and G-force.
- The phone and Android Auto keep live readings visible for at least six seconds
  between updates, or eight seconds for ignition timing. Slower sensors retain
  their longer limits. Deselecting a sensor removes its reading immediately.
  Health and drive-end detection use separate freshness limits.
  Health marks an issue **Unconfirmed** if it can no longer evaluate the rule.
  The issue clears only after a check with enough data rules it out.
- Live OBD-II gauges and charts with selectable PIDs and normalization. Pan or pinch
  to inspect the whole drive. Tap the corner reset icon to follow the latest 90 seconds. CSV
  export includes every recorded reading, including during long drives.
- The set chosen in **Live → Sensors** controls polling on all tabs, in focus
  modes and in the background. Unselected gauges have no live readings and some
  health checks may lack data. Choose **Health → Use Auto diagnostics** to switch
  to the built-in set of diagnostic sensors and priorities. It stays selected
  until you change it in Live.
- Enable **Settings → Live chart → PID priorities (advanced)** to choose a level from
  1 to 5 for each selected PID in **Live → Sensors**. Level 3 is the default. A PID
  at level 5 gets five requests for every three at level 3 while both are available. Save the sensor set to reuse
  these choices. Higher priorities give a PID more turns and can reduce the rate
  for other sensors. Check the displayed Hz to see the effect. Turning the option
  off restores automatic polling and preserves saved priorities. When selected,
  OBD port voltage stays on its own schedule.
- Open **View recorded sensors** from a drive summary to explore the full recording.
  All recorded sensors start selected. Choose a built-in or saved Live sensor set
  to show its recorded sensors, or use **Sensors** to customize the selection.
  Pinch to zoom and tap a point for its time and raw value.
  Both charts leave gaps when polling a sensor stops and resumes. For older
  recordings, gaps are inferred when readings are more than 10 seconds apart.
  The reset button restores the whole drive. Selections leave your Live settings unchanged.
- Bluetooth ELM327 connection flow, a built-in demo mode, and read-only Android Auto views
  for key sensors and health findings.

## Connection diagnostics

Open **Overview → ECU Link → Connection diagnostics** during a drive or in Demo.
The panel refreshes once per second. It shows connection time, successful readings
per second over the last 10 seconds, and median and slowest response times for the
last 100 successful ECU polls. Adapter voltage contributes to the read rate only.
Failure counts cover sensor polls for the whole session, including deselected sensors.
The selected sensor list shows the age of each reading and any retry countdown.
If the ECU does not return a usable support bitmap, the app probes selected sensors.

You can cancel a pending Bluetooth connection. Each socket connection attempt times
out after 15 seconds. If an ELM327 command remains blocked two seconds beyond its
normal timeout, OBDvis closes the socket and ends the session. Select the adapter
again to reconnect.

## Background recording

During a Bluetooth drive you can lock the phone or switch apps. A foreground service
keeps the session active and a partial wake lock keeps the CPU awake in the background.
Allow notifications to see the adapter, elapsed time and active findings. Tap the
notification to return to the dashboard. Use **End Drive** in the app to finish.
Removing the app from Recents or force-stopping it can interrupt recording.

If recording pauses, check free space and tap **Retry**. Live monitoring continues.
The recording resumes with the next reading and the summary flags any gaps.
Recovery checkpoints retry every 15 seconds. If the final save fails, keep the
summary open to retry or export the available CSV before leaving.

The **End Drive** icon highlights after five seconds of fresh readings below
50 RPM and 5 km/h, once the engine has run. Movement or stale readings reset
the timer. The drive continues until you end it or the connection closes.

Background health checks run every second by default after startup. Under **Settings →
Background health checks**, increase the interval to reduce CPU work. This can delay
alerts or miss brief events. Bluetooth polling continues at full speed, so battery
savings may be limited. G-force tracking pauses while the app is in the background.
Demo mode shows an ongoing notification in the background without starting the
Bluetooth service or acquiring a wake lock. If the notification is missing, open
**Settings → Notifications → Open Android notification settings** and allow
**Connection Status**. The **Notify on findings** switch only controls separate alerts.

## Diagnostics

Health checks run every second on Overview, Live, DTCs and Health with Auto enabled.
Automatic DTC reads are off by default. Use **Read DTCs** on the DTC tab or turn on
**Settings → Fault codes → Automatic DTC reads**. When enabled, the next health check
reads codes if at least five minutes have passed since the last read in this session
or no read has been attempted yet. Clearing codes still triggers a verification read.

OBDvis keeps diagnostic logic deterministic and inspectable. Fresh sensor readings are held
in a local rolling buffer, then evaluated against explicit thresholds and real elapsed-time
windows. Rules can combine signals and operating conditions to identify patterns that a
single gauge or fault code may not reveal.

Each finding explains what was observed and how confident the app is. Noisy conditions must
persist before they are surfaced, stale readings are excluded, and missing data is reported
as a limitation rather than silently treated as healthy. Everything runs locally on the
device; findings are diagnostic hints, not automated repair instructions.

## Privacy

The active app processes vehicle data locally on the device. It does not send sensor data,
DTCs, location, or Bluetooth device information to a remote server. See `PRIVACY.md` for
the full privacy note.

## Requirements

- Android Studio Ladybug or newer, or an Android SDK install usable from Gradle.
- JDK 17.
- Android device or emulator with API 23+.
- For real vehicle data: an ELM327-compatible Bluetooth OBD-II adapter.

## Tested Configurations

OBDvis has been exercised on a growing set of real vehicles, Android devices, and OBD
adapters. See [Tested Configurations](TESTED_CONFIGURATIONS.md) for the current list and
instructions for contributing a result.

## Android SDK Setup

Gradle needs to know where your Android SDK is. Android Studio usually creates
`android/local.properties` for you when opening the project. For command-line builds,
set `ANDROID_HOME` or create `android/local.properties` yourself.

Example `android/local.properties` on Windows:

```properties
sdk.dir=C:/Users/YOUR_NAME/AppData/Local/Android/Sdk
```

Example on macOS:

```properties
sdk.dir=/Users/YOUR_NAME/Library/Android/sdk
```

Example on Linux:

```properties
sdk.dir=/home/YOUR_NAME/Android/Sdk
```

`android/local.properties` is intentionally ignored by Git because it contains a
machine-specific path. See `android/local.properties.example`.

## Build

From the repository root:

```powershell
cd android
.\gradlew.bat assembleDebug
```

On macOS/Linux:

```sh
cd android
./gradlew assembleDebug
```

Install the debug build from `android/app/build/outputs/apk/debug/`.

## Tests

```powershell
cd android
.\gradlew.bat test
```

The unit tests cover OBD response parsing, DTC parsing, PID priority scheduling,
rolling sample storage, vehicle state creation, diagnostics interpretation,
session recovery, DTC clearing, chart snapshots, and post-drive persistence.

## Contributing

Contributions are welcome. Please read `CONTRIBUTING.md` before opening an issue
or pull request. Security concerns should be reported privately; see
`SECURITY.md`. Planned directions are tracked in `ROADMAP.md`.

## Project Layout

- `android/app/src/main/java/com/obdvis/android/data/` - Bluetooth and ELM327 command I/O,
  response parsing, drive recordings, and history storage.
- `android/app/src/main/java/com/obdvis/android/domain/` - sessions, PID definitions, polling,
  sample storage, and diagnostics. In `health/`, `DiagnosticsInterpreter` runs the
  rules in a fixed order. Each vehicle system's thresholds and checks live together
  in its `*Rules.kt` file.
- `android/app/src/main/java/com/obdvis/android/ui/` - Compose screens, chart components,
  and the single `MainViewModel` that exposes state and actions to the UI.
- `android/app/src/main/java/com/obdvis/android/auto/` - Android Auto read-only templates.
- `android/app/src/test/` - JVM unit tests.

### Drive lifecycle

`SessionController` waits for history recovery before polling a Bluetooth or demo
session. `MainViewModel` forwards accepted readings to `DriveRecordingController`,
`SampleStore`, and `ChartBuffer`. `HealthMonitor` evaluates the sample store and
uses the same `DtcController` as the DTC screen. When a session ends, monitoring
stops and the recorder captures the summary before the ViewModel resets the
per-drive state. Final writes use the application scope so they can finish after
the activity closes.

## Safety Note

OBDvis is an informational tool. Diagnostic findings are rule-based hints from available
sensor data, not repair instructions or a certification that a vehicle is safe to drive.
Always follow safe driving practices and consult a qualified technician when needed.

## License

OBDvis is licensed under the Apache License 2.0. See [LICENSE](LICENSE).
Third-party components and their license terms are documented in
[Third-Party Software Notices](android/app/src/main/assets/THIRD_PARTY_NOTICES.txt).
