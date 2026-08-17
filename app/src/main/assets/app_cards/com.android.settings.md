# Android Settings App Guide (`com.android.settings`)

## Key UI Elements & Navigation
- **Search Settings**: Top search bar "Search settings". Always prefer searching setting name directly.
- **Top Categories**: "Network & internet", "Connected devices", "Apps", "Notifications", "Battery", "Storage", "Sound & vibration", "Display", "Accessibility", "Security & privacy".
- **Toggle Switches**: Switches on the right edge of list rows (`android.widget.Switch`).

## Common Automation Workflows
1. **Toggle Wi-Fi / Bluetooth**:
   - Tap top "Search settings" bar.
   - Type "Wi-Fi" or "Bluetooth".
   - Tap matching entry and flip toggle switch.
2. **Check Battery Level / Usage**:
   - Tap "Battery" in settings list or search "Battery".
3. **App Permissions & Info**:
   - Tap "Apps" -> select target app -> inspect or toggle permissions/storage.
