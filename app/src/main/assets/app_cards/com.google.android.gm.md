# Gmail App Guide (`com.google.android.gm`)

## Key UI Elements & Navigation
- **Compose Button**: Floating Action Button (FAB) at bottom-right labeled "Compose" or pen icon.
- **Search Bar**: Top of screen labeled "Search in mail". Tap to search by sender, subject, or query.
- **Navigation Drawer**: Top-left hamburger icon (three horizontal lines). Contains Primary, Social, Promotions, Sent, Drafts, Trash, Spam.
- **Account Switcher**: Top-right circular profile avatar.

## Common Automation Workflows
1. **Send an Email**:
   - Tap "Compose" FAB.
   - Type recipient email into "To" field (id `to`).
   - Type subject into "Subject" field (id `subject`).
   - Type message body into "Compose email" area (id `body`).
   - Tap send arrow icon at top-right (id `send_button`).
2. **Search and Read Email**:
   - Tap top search bar.
   - Type query and press Enter.
   - Tap the desired email thread from results list.
3. **Reply / Forward**:
   - Scroll to bottom of message thread.
   - Tap "Reply" or "Reply all".
