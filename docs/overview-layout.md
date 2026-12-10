# Overview layout and presets

Proposal for a future customizable phone Overview. A driver can use the default dashboard immediately, choose a preset in one step, or edit the individual cards in a preset.

## Shared card sizes

Let the available content width and the user's text size determine how many columns fit. Use a common gutter and align the edges of cards in each row.

| Size | Default use | Layout |
| --- | --- | --- |
| Compact | Coolant, oil | One column with room for a label, value, and unit. |
| Gauge | RPM, road speed | One column with a common dial aspect ratio and space for the unavailable state. |
| Wide | Drive status, G-force, motion and response | Prefer two columns. Use the available column on a narrow screen. |

These are preferred widths and minimum content heights. A wide card can be shallow, as in the G-force summary. Cards in a row share its height and can grow together for larger text.

## Customization later

| User intent | Interaction |
| --- | --- |
| Start driving | Open **Overview** with the balanced default layout. Setup takes no taps. |
| Choose a different emphasis | Open **Customize overview**, preview a preset, and tap **Apply**. For example, a **Motion** preset could bring G-force up beside the primary gauges on a wide screen. |
| Adjust an individual card | Open **Edit cards** from the preset preview. Show or hide cards, move them up or down, and pick from the sizes that each card supports. **Automatic** uses the preset's size. Show changes in the preview as they are made. |

**Save** applies edits as **My layout**. **Cancel** returns to the active layout. Keep My layout available when someone tries a built-in preset. **Restore preset defaults** resets the draft and takes effect on Save.

Represent a layout as an ordered list of stable card IDs with visibility and an optional size preference. Rotation and split-screen use that same order, fitting each preferred span to the available columns. This lets users arrange the dashboard once and keeps card preferences independent of sensor polling.

## Design review

- Apply a preset, move one card, cancel an edit, and return to My layout after trying another preset.
- Check the same saved layout in portrait, landscape, and split-screen. Its reading order should be predictable, including with larger text and unavailable readings.
