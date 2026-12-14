# Privacy

OBDvis is designed to run locally.

## Data Processing

The active Android app reads OBD-II sensor values, DTCs, Bluetooth adapter details, and
linear acceleration sensor values needed for the in-app experience. This data is processed
on the device for dashboards, health checks, charts, Android Auto templates, notifications,
and post-drive summaries.

OBDvis stores each received PID value and its elapsed time in a local drive recording.
Deleting the saved drive in Drive History also removes its recorded measurements.

After receiving a sensor reading, OBDvis saves the adapter's Bluetooth address in local
settings. While the adapter remains paired, OBDvis highlights it at the top of the list.
Opening the app does not start a Bluetooth connection.

After an adapter acknowledges a DTC clear, OBDvis stores the time and the previously
reported stored and pending codes on the device, grouped by the adapter's Bluetooth
address. Saved drive summaries include clears acknowledged during that drive. Demo clears
are included in saved demo drives and are kept separate from adapter history.

The active app does not upload vehicle data, DTCs, Bluetooth device information, location,
or driving summaries to a remote service.

## Permissions

- Bluetooth permissions are used to discover and connect to paired ELM327 adapters.
- Fine location is requested only on Android versions where Bluetooth scanning requires it.
- Notification permission is used for optional health notifications.
- Android Auto metadata is used to expose the read-only car app templates.

## Local Exports

CSV export is user-initiated. Exported files are written only to the location selected by
the user through Android's document picker.

## External DTC Searches

Tapping a diagnostic trouble code opens the device's search provider or web browser with
that code as the search query. This is user-initiated and may send the code to the selected
search provider under that provider's privacy policy. OBDvis itself does not make the
network request.
