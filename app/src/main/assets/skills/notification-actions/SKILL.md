# notification-actions

Read, interact with, and manage Android notifications. Supports inline replies, dismissals, and opening notification targets.

- Read my latest notifications
- Reply "On my way!" to the last WhatsApp message notification
- Dismiss all notifications from Facebook
- Open the notification from Gmail about my flight
- Clear all notifications

## Usage
`skill:notification-actions(<action>[:<filter>])`

Actions:
- `read` — list all active notifications (app, title, text)
- `reply:<text>` — inline-reply to the most recent actionable notification
- `reply:<app>:<text>` — reply to the latest notification from a specific app
- `dismiss:<app>` — dismiss all notifications from an app
- `dismiss_all` — clear all notifications
- `open` — tap the most recent notification to open its target
- `open:<app>` — open the latest notification from a specific app

## Behavior

### Read notifications
1. Swipe down from top to open notification shade (swipe from y=0 to y=screen_height/2)
2. Read the notification list via accessibility tree
3. Summarize: app name, title, text, timestamp
4. Swipe up to restore (or leave shade open if user wants to interact)

### Reply to notification
1. Open notification shade
2. Find the target notification (by app name or most recent)
3. If the notification has inline reply (expandable action), tap "Reply"
4. Type the reply text
5. Tap send
6. Verify sent state

### Dismiss notifications
1. Open notification shade
2. For each matching notification: swipe it left/right (or tap "Clear all")
3. Confirm shade is empty of target notifications

### Open notification
1. Open notification shade
2. Tap the target notification
3. Wait for the target app/activity to load
4. Report what screen opened

## Loop budget
- Up to 10 steps
- If notification shade doesn't open within 3 attempts, try GLOBAL_ACTION_NOTIFICATIONS

## Notes
- Uses GLOBAL_ACTION_NOTIFICATIONS (accessibility global action) to open shade reliably.
- Inline reply only works if the notification supports it (MessagingStyle).
- Some apps group notifications — may need to expand the group first.
- Respect privacy: do NOT read notification content aloud unless user asks.
- On Android 13+, notification permission is required for reading — the accessibility service has implicit access.