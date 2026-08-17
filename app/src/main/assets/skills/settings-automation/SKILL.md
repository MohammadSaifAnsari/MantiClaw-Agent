# settings-automation

Toggle device settings and navigate to specific settings pages. Handles WiFi, Bluetooth, brightness, volume, DND, airplane mode, and deep navigation.

- Turn on WiFi
- Disable Bluetooth
- Set brightness to 50%
- Enable Do Not Disturb
- Turn on airplane mode
- Open the battery settings page
- Switch to dark mode
- Increase volume to max

## Usage
`skill:settings-automation(<action>[:<value>])`

Actions:
- `wifi:on|off|toggle` — toggle WiFi
- `bluetooth:on|off|toggle` — toggle Bluetooth
- `brightness:<0-100>` — set screen brightness percentage
- `volume:<0-100>|max|mute` — set media volume
- `dnd:on|off` — Do Not Disturb mode
- `airplane:on|off|toggle` — airplane mode
- `dark_mode:on|off|toggle` — dark theme
- `hotspot:on|off` — WiFi hotspot
- `location:on|off` — location services
- `open:<page>` — navigate to a settings sub-page

Settings pages for `open:<page>`:
- battery, display, sound, network, wifi, bluetooth, storage, apps,
- notifications, security, location, developer, about, accessibility

## Behavior

### Quick toggles (WiFi, Bluetooth, Airplane, DND, Hotspot)
1. Try the quick-settings tile approach first:
   - Swipe down twice from top to open full quick settings
   - Find the tile by content-description (e.g., "Wi-Fi", "Bluetooth")
   - Tap the tile
   - Verify state changed (tile description updates to "On"/"Off")
2. Fallback: navigate via Settings app
   - launch(com.android.settings)
   - Navigate to the relevant section
   - Toggle the switch

### Brightness
1. Open quick settings (swipe down twice)
2. Find the brightness slider
3. Swipe/drag to the target position
   OR: open Settings > Display > Brightness and adjust

### Volume
1. Press volume up/down hardware keys (via accessibility GLOBAL_ACTION)
   OR: open Settings > Sound > Media volume slider

### Dark mode
1. Open Settings > Display > Dark theme
2. Toggle the switch
   OR: quick settings tile if available (Pixel)

### Open specific page
1. launch(com.android.settings)
2. Navigate via accessibility tree to the target section
3. Tap to open

## Loop budget
- Up to 8 steps for toggles
- Up to 12 steps for navigation to deep settings pages

## Notes
- Quick settings tiles vary by OEM. Use content-description matching.
- Samsung: tiles are in a grid, may need to swipe left to find less common ones.
- For brightness/volume sliders, compute the drag coordinates from the slider bounds.
- Some toggles require confirmation dialogs (e.g., airplane mode disables mobile data).
- If a toggle state doesn't change after tapping, retry once, then report failure.
- Settings package: com.android.settings (universal across OEMs).