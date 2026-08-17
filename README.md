# Manticlaw

![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)
![Platform: Android](https://img.shields.io/badge/platform-Android-3DDC84?logo=android)
![minSdk 26](https://img.shields.io/badge/minSdk-26-brightgreen.svg)
![Kotlin](https://img.shields.io/badge/Kotlin-2.3-purple.svg)
[![CI](https://github.com/MohammadSaifAnsari/MantiClaw-Agent/actions/workflows/ci.yml/badge.svg)](https://github.com/MohammadSaifAnsari/MantiClaw-Agent/actions/workflows/ci.yml)

**Manticlaw** is an autonomous, on-device AI agent platform for Android. It can see your screen, understand natural-language goals, and execute them end-to-end — tapping, typing, scrolling, and navigating apps through the Android Accessibility API — with cloud LLM providers (OpenAI-compatible, Google Gemini) or a fully local LiteRT inference path.

## Features

- **Autonomous agent loop** — goal → plan → execute → verify. Multi-step plans with replanning, stuck-detection, success verification with diagnostic reason codes, and retry/failover across providers.
- **Real UI automation** — taps, swipes, gestures, text input, scrolling, and deep-screen navigation via an Accessibility Service, backed by a node-tree search engine and window tracking.
- **Multi-modal perception** — VLM screen understanding (vision pipeline with grid overlay + grounded tapping), OCR fallback, image attachments, microphone voice input (STT), and TTS voice output.
- **Skills & app cards** — markdown-defined skills (`assets/skills/<id>/SKILL.md`) teach the agent app-specific automations; bundled app cards describe popular apps (WhatsApp, Gmail, YouTube, Maps, Amazon, Flipkart...).
- **Memory & learning** — multi-tier memory with semantic RAG search (on-device embeddings via LiteRT with TF-IDF fallback), episode recording, lesson extraction, and user-profile persistence.
- **Scheduled & proactive automation** — recurring task scheduling (WorkManager), proactive triggers (battery-low, screen-on, user-present).
- **On-device LLM** — LiteRT inference for local models (Gemma 2B, TinyLlama, Phi) with pluggable tokenizers, NNAPI/GPU delegates, and interpreter pooling.
- **Security & privacy** — biometric-gated credential vault, encrypted preferences (Tink AES-256), PII masking before LLM context, app guardrails (blocked categories), security audit logging, GDPR export/delete.
- **Extras** — swarm research mode, macro recording, deep-link shortcuts, MCP bridge client, diagnostics & LiteRT manager, dynamic-island-style Halo overlay with Quick Settings tile, push-to-talk overlay bubble.

## Architecture

Manticlaw is a single-module Android app built with **Kotlin + Jetpack Compose + Hilt**, following modern Android architecture:

```mermaid
graph TD
    A[User Prompt] --> B[AgentLoop]
    B --> C[Planner]
    C --> D[UnifiedLlmClient]
    D --> E[DeviceScheduler]
    E --> F[AccessibilityExecutor]
    E --> G[VisionPipeline]
    B --> H[LearningEngine]
    B --> I[SuccessMonitor]
    I --> J[SkillRepository]
    F --> K[NodeSearchEngine]
    F --> L[GestureManager]
    G --> M[VlmClient]
```

| Package | Responsibility |
|---|---|
| `agent/` | `AgentLoop` state machine, `Planner`, executors, tool registry, verifier (`SuccessMonitor`), swarm engine, learning engine |
| `accessibility/` | UI automation engine — `GestureManager`, `NodeSearchEngine`, `AccessibilityExecutor`, `WindowTracker` |
| `data/llm/` | `UnifiedLlmClient` routing across OpenAI-compatible, Gemini, and local LiteRT providers |
| `data/local/` | Room database (sessions, memory, triggers), `LiteRtEngine`, `LocalLlmClient` |
| `data/skill/` | `SkillRepository` + `SkillMarketplace` for local and remote skill management |
| `litert/` | LiteRT interpreter pool, delegate manager (GPU/NNAPI/CPU), inference scheduler, model manager |
| `memory/` | Multi-tier memory, semantic search (embedding engine), experience store, user profile |
| `service/` | Foreground agent service, overlay services, screen capture, accessibility service, quick-settings tile |
| `ui/` | Jetpack Compose screens — Chat, Sessions, Memory, Schedule, Skills, Diagnostics, Settings |
| `voice/` | Audio recording, streaming STT, TTS |
| `vision/` | VLM client, image preprocessing, grid overlay, grounded tapping |

## Screenshots

Screenshots and a short demo video are coming soon — in the meantime, grab the debug APK from the latest CI run to try the app. To contribute screenshots, drop them in `docs/screenshots/` and fill in the table in a PR.

| Chat | Diagnostics | Skills |
|---|---|---|
| _coming soon_ | _coming soon_ | _coming soon_ |

## Getting started

### Prerequisites

- JDK 21
- Android SDK (API level 37) — set `sdk.dir` in a gitignored `local.properties`
- Gradle 9.6 (bundled via `gradlew`)

### Build & verify

```bash
# Compile
./gradlew compileDebugKotlin

# Run unit tests
./gradlew testDebugUnitTest

# Build the debug APK
./gradlew assembleDebug

# Static analysis
./gradlew detekt
./gradlew lintDebug
```

### Configuration

- LLM API keys are entered in-app (Settings → AI Core) and stored encrypted.
- For release builds, create a gitignored `keystore.properties` (see `app/build.gradle.kts` for the format).

## Skills

Skills are modular instruction documents that teach the agent how to perform specific automations. A skill is a directory named after its ID containing a single `SKILL.md`:

```markdown
# Open Camera & Take Photo

When asked to take a picture, photo, or camera snapshot.

## Steps
1. Launch the camera app (`launch` with `com.sec.android.app.camera` or `com.google.android.GoogleCamera`).
2. Wait 1 second for the viewfinder to settle.
3. Tap the shutter button (`tap` or `take_photo`).
4. Confirm the photo was captured.
```

- **Title**: `# <Skill Name>`
- **Triggers**: the introductory paragraph serves as the activation description; include common trigger phrases so `SkillRepository` can index the skill.
- **Action syntax**: the agent interprets instructions using structured tools such as `launch(packageName)`, `tap(x, y)`, `type(text)`, `swipe(x1, y1, x2, y2)`, `scroll(direction, amount)`, `back`, `home`, `screenshot`.
- **Guardrails**: `AppGuardrail` blocks financial/banking apps, medical records, and system-security settings. When biometric gating is enabled, installing/uninstalling skills requires fingerprint or face verification.

Bundled skills live in `app/src/main/assets/skills/`; users can install community skills from the Skills marketplace.

## On-device models

Drop `.tflite` model flatbuffers into `app/src/main/assets/models/`:

```
models/
├── gemma-2b.tflite          # Gemma 2B (Q4 quantized, ~1.4GB)
├── tinyllama-1.1b.tflite    # TinyLlama 1.1B (Q4, ~700MB)
└── all-minilm-l6-v2.tflite  # sentence-embedding model for semantic RAG
```

Set the model spec in Settings → AI Core as `local-<family>:<path>` (e.g. `local-gemma:models/gemma-2b.tflite`), where `<family>` selects the tokenizer. Tokenizer files (HuggingFace `tokenizer.json`) go in `assets/tokenizers/<family>/tokenizer.json` and are loaded at startup by `LocalLlmClient`.

- Models are extracted from the APK to `filesDir/litert_models/` on first load (LiteRT needs a seekable file).
- NNAPI delegate is used by default; GPU is opt-in (some int8-quantized models fail GPU compilation).
- Inference is serialized per model via a mutex — LiteRT interpreters are not thread-safe.
- Embedding model sources: Gemma → https://ai.google.dev/gemma/docs/tf_lite; TinyLlama → Hugging Face; AI Edge Torch → https://github.com/google-ai-edge/ai-edge-torch.

## Troubleshooting

**Accessibility service disconnects ("tap does nothing")**
1. Open System Settings → Accessibility → Manticlaw.
2. Toggle the service OFF, wait 3 seconds, toggle ON.
3. Verify connection status in Manticlaw → Diagnostics screen.

**LLM rate limits / network failures**
Enable **Multi-Provider Failover** in Settings → AI Core. On failure the agent automatically routes OpenAI → Gemini → Local LiteRT. Inspect failover events on the Diagnostics screen.

**LiteRT model loading issues**
1. Verify the model file is in `assets/models/` (or `filesDir/litert_models/`).
2. Open Diagnostics & LiteRT Manager → tap **CLEAR CACHE** / **UNLOAD ALL** to reset interpreter delegates.

**Screen capture permission revoked**
Re-grant the screen-recording permission when prompted, or restart the capture service from the top bar badge.

## Roadmap

| Horizon | Scope | Status |
|---|---|---|
| H0 | Baseline agent intelligence: planner, semantic RAG, tool sandbox, swarm mode, acknowledged persistence | Done |
| H1 | Play Store & power-user readiness: voice pipeline, macros, GDPR, PII masking, binary shrinking | In progress |
| H2 | Monetization & ecosystem: Play Billing, cost engine, encrypted sync, hosted Skill Marketplace, advanced triggers | Queued |
| H3 | Research-grade intelligence: evals pipeline, model routing, MCP client/server, Wear OS, enterprise guardrails | Queued |

## Contributing

Contributions of all kinds are welcome — code, skills, app cards, translations, docs, and bug reports. Please read [CONTRIBUTING.md](CONTRIBUTING.md) and follow the [Code of Conduct](CODE_OF_CONDUCT.md) before opening an issue or PR.

- **Fastest path to a first PR**: write a [skill](CONTRIBUTING.md#skills-no-kotlin-required) for an app, or translate `strings.xml`.
- **CI** runs unit tests, lint, detekt, and builds a debug APK on every PR — see [.github/workflows/ci.yml](.github/workflows/ci.yml).
- Report vulnerabilities privately per [SECURITY.md](SECURITY.md).
- Release history: [CHANGELOG.md](CHANGELOG.md).

## License

[MIT](LICENSE) © Manticlaw contributors