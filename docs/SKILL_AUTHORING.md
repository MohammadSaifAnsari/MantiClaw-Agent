# Skill Authoring Guide — Manticlaw

Skills are modular instruction documents (`SKILL.md`) that teach the Manticlaw agent how to perform specific automations on Android.

---

## 1. Skill Structure

A skill consists of a directory named after the skill ID containing a single `SKILL.md` file:

```markdown
# Open Camera & Take Photo

When asked to take a picture, photo, or camera snapshot.

## Steps
1. Launch the camera app (`launch` with `com.sec.android.app.camera` or `com.google.android.GoogleCamera`).
2. Wait 1 second for the viewfinder to settle.
3. Tap the shutter button (`tap` or `take_photo`).
4. Confirm photo was captured.
```

---

## 2. Frontmatter & Triggers

- **Title**: `# <Skill Name>`
- **Description / Triggers**: The introductory paragraph serves as the activation description. Include common trigger phrases so the `SkillRepository` can index the skill for prompt injection.

---

## 3. Action Syntax & Available Tools

The agent interprets instructions using available structured tools:

- `launch(packageName)`: Open an app by package ID.
- `tap(x, y)`: Tap at screen coordinates (x, y).
- `type(text)`: Input text into the currently focused editable field.
- `swipe(x1, y1, x2, y2)`: Drag/swipe from (x1, y1) to (x2, y2).
- `scroll(direction, amount)`: Scroll up, down, left, or right.
- `back`: Press the device BACK key.
- `home`: Press the device HOME key.
- `screenshot`: Capture current screen state.

---

## 4. App Guardrail & Security

The `AppGuardrail` automatically enforces safety rules:

- **Blocked Categories**: Financial/Banking apps, Medical/Health records, System Security settings.
- **Biometric Authentication**: When enabled, installing or uninstalling custom skills requires fingerprint/face verification.
