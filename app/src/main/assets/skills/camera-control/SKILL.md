# camera-control

Take photos and videos using the device camera app. Handles OEM-specific camera UIs via view-ID profiles and vision-based fallback.

- Take a photo
- Click a selfie
- Record a 10-second video
- Switch to front camera and take a photo
- Take a photo in portrait mode
- Open camera and capture a panorama

## Usage
`skill:camera-control(<action>[:<options>])`

Actions:
- `photo` — take a single photo (default)
- `selfie` — switch to front camera, then take photo
- `video:<duration>` — record video for N seconds, then stop
- `photo:<mode>` — take photo in a specific mode (portrait, night, pro, panorama)
- `burst:<count>` — take N photos in quick succession

## Behavior
1. launch(camera) — open the device camera app
   - The launch system tries multiple OEM packages automatically
2. Wait for camera preview to load (check for SurfaceView/TextureView in tree)
3. If `selfie`: tap the flip/switch camera button
4. If `video`: switch to video mode first
5. If `photo:<mode>`: switch to the specified mode
6. Tap the shutter button to capture
7. Wait for capture animation / thumbnail update
8. Report success

### Shutter button detection strategy (in order):
1. **View ID lookup** via AppSkillProfiles — matches known OEM view IDs
2. **Content description** — "Shutter", "Capture", "Take photo", "शटर", etc.
3. **Positional heuristic** — large circular button in bottom-center of screen
4. **VLM vision tap** — ask the vision model to locate and tap the shutter

### Mode switching:
- Look for mode text/tabs at bottom: "Photo", "Video", "Portrait", "Night", "Pro", "More"
- If mode not visible, tap "More" / "..." to reveal additional modes
- Swipe the mode selector if needed

## Loop budget
- Up to 10 steps
- If shutter not found within 4 attempts, fall back to VLM vision tap
- If camera app crashes, relaunch once

## Notes
- Camera apps are the most OEM-fragmented UI on Android.
- The AppSkillProfiles registry covers: Samsung, Pixel, Xiaomi/MIUI, OPPO/ColorOS,
  OnePlus, Vivo, Huawei/Honor, Motorola, Sony, ASUS, Nothing, LG, HTC, LineageOS,
  Open Camera, and GCam mods.
- If the device's camera isn't in the profile, the generic fallback + VLM handles it.
- Video recording: after tapping record, wait the specified duration, then tap
  the stop button (usually same position as shutter).
- Some camera apps show a "saving" animation after capture — wait for it.
- Front camera flip button is usually top-right or bottom-left.