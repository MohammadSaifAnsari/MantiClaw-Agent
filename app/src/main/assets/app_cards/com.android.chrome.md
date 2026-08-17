# Google Chrome App Guide (`com.android.chrome`)

## Key UI Elements & Navigation
- **Manticlawbox / Address Bar**: Top URL bar labeled "Search or type URL" (id `url_bar` or `search_box_text`).
- **Tab Switcher**: Square button showing tab count at top-right (id `tab_switcher_button`).
- **Menu**: Three vertical dots at top-right (id `menu_button`).
- **Home Button**: House icon at top-left.

## Common Automation Workflows
1. **Navigate to URL**:
   - Tap top address bar / Manticlawbox.
   - Type destination URL (e.g. `https://example.com`).
   - Press Enter / Submit on keyboard.
2. **Search the Web**:
   - Tap address bar.
   - Type search query and press Enter.
3. **Open New Tab**:
   - Tap tab switcher button -> tap "+" icon at top-left.
