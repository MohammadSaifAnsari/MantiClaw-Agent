# settings-toggle

Toggle device settings like WiFi, Bluetooth, dark mode, brightness, volume.

- Turn on WiFi
- Disable Bluetooth
- Enable dark mode
- Set brightness to 50%
- Increase volume

## Usage
`skill:settings-toggle(<setting>:<value>)`

Settings: wifi, bluetooth, dark_mode, brightness, volume, nfc, location, airplane_mode.
Values: on/off for toggles, percentage or level for brightness/volume.

## Behavior
1. For quick toggles: swipe down from top to open Quick Settings, tap the toggle
2. For detailed settings: launch Settings app, navigate to the specific section
3. Verify the setting changed by reading the toggle state or system indicator

## Loop budget
- Up to 8 steps
- Quick Settings tiles are often not in the a11y tree — use tap_element_visual

## Notes
- Dark mode path varies by OEM (Display → Dark theme, or Accessibility → Color inversion)
- Brightness can also be adjusted via the brightness slider in Quick Settings
- Volume can be adjusted via hardware buttons or Settings → Sound