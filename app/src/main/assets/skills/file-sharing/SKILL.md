# file-sharing

Share files between apps via Android's share sheet / intent system.

- Share the latest photo to WhatsApp
- Send "report.pdf" from Downloads to Gmail
- Share a link to the current YouTube video via Telegram

## Usage
`skill:file-sharing(<source>:<target>:<details>)`

Actions:
- `photo:<target_app>` — share latest photo to target app
- `file:<filename>:<target_app>` — share specific file
- `link:<url>:<target_app>` — share URL via target app

## Behavior
1. For photos: launch Gallery, select latest photo, tap Share icon
2. For files: launch Files app, navigate to file, long-press, tap Share
3. Wait for share sheet to appear
4. Tap target app icon in share sheet (e.g., "WhatsApp")
5. Select contact if needed, tap Send

## Loop budget
- Up to 10 steps
- Use vision fallback to identify share sheet icons

## Notes
- Share sheet is a system UI component — accessibility tree may vary
- Some apps have custom share targets
- Common targets: WhatsApp, Telegram, Gmail, Drive, Bluetooth

</parameter>
</invoke>