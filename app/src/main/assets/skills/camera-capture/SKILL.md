# camera-capture

Take photos or videos using the device camera with automatic shutter detection and gallery verification.

- Take a photo
- Capture a selfie
- Record a video
- Take a picture of this

## Usage
`skill:camera-capture(photo)` or `skill:camera-capture(video)`

The argument is the capture mode: `photo` (default) or `video`.

## Behavior
1. Use the `take_photo` tool — it handles launch, shutter tap (with OEM-specific fallbacks), and gallery verification automatically
2. If `take_photo` fails, fall back to: launch("camera") → wait_for_element("preview") → tap_element_visual("shutter button")
3. Verify the photo was saved using gallery_recent
4. Report the result to the user

## Loop budget
- Up to 8 steps
- If shutter tap fails twice, try tap_element_visual as last resort

## Notes
- Works across Samsung, Pixel, Xiaomi, OPPO, LineageOS cameras via OEM-specific view IDs
- Requires camera permission and accessibility service
- For video mode, switch to video mode before recording
- The take_photo tool is PREFERRED over manual camera launch + tap