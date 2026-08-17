# screen-reader

Read all text currently visible on the screen via on-device OCR.

- What text is on the screen right now?
- Read out the content of this screen
- Extract the text visible in the current app

## Usage
`skill:screen-reader()`

No argument — OCR runs on the current screen.

## Behavior
1. Call the ocr_read_screen tool
2. It extracts all visible text with on-device OCR — no screenshot or VLM needed
3. Return the text to the user, or use it to decide the next action

## Loop budget
- Up to 2 steps
- One OCR pass covers the visible screen; re-run only after the screen changes

## Notes
- Use this when the accessibility tree is empty or the user asks "what's on screen"
- Faster and cheaper than a VLM screenshot description
- OCR reflects pixels — text on loading states or animations may be missing; wait first