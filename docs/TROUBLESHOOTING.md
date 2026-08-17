# Troubleshooting Guide — Manticlaw

This guide addresses common runtime issues and operational errors in Manticlaw.

---

## 1. Accessibility Service Disconnects ("Tap Does Nothing")

### Symptom
The agent attempts UI actions (`tap_element`, `swipe`), but the device screen does not respond.

### Solution
1. Open Android System Settings $\rightarrow$ **Accessibility**.
2. Locate **Manticlaw** in Installed Services.
3. Toggle the service **OFF**, wait 3 seconds, then toggle it **ON**.
4. Verify connection status in Manticlaw $\rightarrow$ **Diagnostics & LiteRT Manager** screen.

---

## 2. API Key Rate Limits & Network Failures

### Symptom
LLM calls return 429 Too Many Requests or 5xx server errors.

### Solution
1. Open **Settings** $\rightarrow$ **AI Core**.
2. Enable **Multi-Provider Failover**. When primary LLM calls fail, Manticlaw automatically routes requests across OpenAI $\rightarrow$ Gemini $\rightarrow$ Local LiteRT.
3. Inspect recent failover events on the **Diagnostics** screen.

---

## 3. LiteRT On-Device Model Loading Issues

### Symptom
Local model inference throws `LiteRtException` or fails to initialize.

### Solution
1. Place `.tflite` model files in `app/src/main/assets/models/` or app-specific storage (`filesDir/litert_models/`).
2. Open **Diagnostics & LiteRT Manager** screen.
3. Tap **CLEAR CACHE** or **UNLOAD ALL** to reset the LiteRT interpreter delegates (GPU/NNAPI/CPU).

---

## 4. Screen Capture Permission Revocation

### Symptom
Vision-assisted tasks fail with screen capture error.

### Solution
Re-grant screen recording permission when prompted, or re-launch the foreground capture service via the top bar badge.
