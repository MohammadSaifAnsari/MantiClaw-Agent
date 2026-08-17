# Manticlaw Master Product Roadmap & Execution Tracker

This document is the living, single source of truth for the complete product improvement plan, technical architecture, feature delivery, and release readiness across all 15 product parts and 4 release horizons.

---

## Release Horizon Matrix

| Horizon | Scope | Primary Objective & Exit Criteria | Status |
| :--- | :--- | :--- | :--- |
| **H0** | Parts 1–2, R1–R6 | **Baseline Honesty & Core Agent Intelligence**: No dead settings or stubs; de-hardcoded tuning; wired `Planner`, `SemanticSearchEngine` RAG, `AgenticToolRegistry` Sandbox & Dry-Run, Swarm mode, and acknowledged persistence. *Exit Criteria*: All unit tests passing (`BUILD SUCCESSFUL`). | **100% COMPLETED** |
| **H1** | Parts V, S, P, R7–R11, T, D1–D5 | **Play Store & Power-User Readiness**: Full Voice pipeline (STT/TTS); Macro recording/editing; GDPR data export/delete; PII masking validation; SharedPreferences hotkey persistence; canonical path security; crash-free rate >99.5%; R8 binary shrinking. | **IN PROGRESS** |
| **H2** | Parts M, C1–C2, TR1 | **Monetization & Ecosystem Foundation**: Play Billing integration (Free vs Pro); per-provider cost engine; cross-device encrypted sync server; hosted Skill Marketplace catalog; Advanced trigger engine (notification, geofence, battery). | **QUEUED** |
| **H3** | Parts I, E, C3–C5, O, TR2–TR3 | **Research-Grade Intelligence & Governance**: Golden-task Evals pipeline; cost/latency model routing; MCP Client & Server shim; Tasker interop; Wear OS app; Enterprise MDM & AI Safety guardrails. | **QUEUED** |

---

## Detailed Part Breakdown & Task Tracker

### Part 1 — UI Honesty & Refactoring (H0)
- [x] **A1 SIM Dry-Run Toggle**: Wired `isDryRun` mode to `AgenticToolRegistry` to intercept mutating actions.
- [x] **A2 Live Accessibility Tree**: Replaced hardcoded node tree with real `WindowTracker` / `AccessibilityDiagnostics`.
- [x] **A3 Dynamic Telemetry**: Rewired status cards to live `LearningEngine` and `HardwareHotkeyManager`.
- [x] **A4 Monospace Typography**: Dynamic monospace font selection.
- [x] **A5 Config Export/Import**: Implemented real JSON backup export and import routines.
- [x] **A6 Dynamic Halo Formatting**: Halo step counter uses configured `maxSteps`.
- [x] **A7 Version Name**: Uses `BuildConfig.VERSION_NAME`.
- [x] **A8 UI Component Refactoring**: Built `ManticlawComponents.kt` design system (`ManticlawTabs`, `ManticlawConfirmDialog`, `ManticlawTopBar`, `ManticlawButton`, `ManticlawBadge`, `ManticlawStat`, `ManticlawRow`).

---

### Part 2 — Agent Intelligence (H0)
- [x] **G1 Wire the Planner**: Integrated [`Planner.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/agent/Planner.kt) (`makePlan`/`replan`) in [`AgentLoop.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/agent/AgentLoop.kt). Renders active plan steps directly into system prompt context.
- [x] **G2 Honor `AgentTuning`**: Replaced hardcoded timeouts/thresholds with dynamic preferences (`sessionTimeoutMs`, `stuckThreshold`, `memoryCap`).
- [x] **G3 Real Semantic RAG**: Injected [`SemanticSearchEngine.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/memory/SemanticSearchEngine.kt) into [`MemoryRepositoryImpl`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/data/memory/MemoryRepository.kt). Retrieves top-K contextually relevant memories per turn.
- [x] **G4 Tool Sandbox & Dry-Run**: Wired `@Volatile var isDryRun` in [`AgenticToolRegistry.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/agent/tools/AgenticToolRegistry.kt) to simulate action outcomes.
- [x] **G5 LLM Retry & Failover**: Enabled `completeWithFailover(...)` in [`AgentLoop.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/agent/AgentLoop.kt).
- [x] **G6 Swarm Mode Trigger**: Added SWARM research dialog in [`ChatScreen.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/ui/chat/ChatScreen.kt) and `runSwarmResearch(...)` in [`ChatViewModel.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/ui/chat/ChatViewModel.kt) (`RESEARCHER`, `EXECUTOR`, `VERIFIER`).
- [x] **G7 Reason-Coded Verification**: Consumes `successMonitor.verifyLastDetailed(...)` with diagnostic reason codes.
- [x] **G8 Honest Form Auto-Fill**: Updated [`FormAutoFillTool.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/agent/tools/FormAutoFillTool.kt) to use `userEmail`, `userPhone`, `userName` from `UiPrefs`.
- [x] **G9 Honest Screen Reader**: Updated [`OcrTool.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/agent/tools/OcrTool.kt) to report accessibility tree extraction with VLM vision OCR fallback.
- [x] **G10 Stop Action Fix**: Updated [`AgentForegroundService.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/service/AgentForegroundService.kt) to invoke `agent.stopAll()`.

---

### Part 3 — Reliability & Data Integrity (H0 / H1)
- [x] **R2 Acknowledged Writes**: Made `appendMessage` in [`SessionRepository.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/data/session/SessionRepository.kt) persistent and acknowledged under lock.
- [x] **R4 Complete Backups**: Upgraded [`BackupManager.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/data/backup/BackupManager.kt) with `UiPrefs` and `integrityStatus`.
- [x] **R5 ManticlawSync v2**: Upgraded [`ManticlawSyncManager.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/sync/ManticlawSyncManager.kt) to export/import real memory and skill payloads.
- [x] **R7 Hotkey Persistence**: Added SharedPreferences persistence to [`HardwareHotkeyManager.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/hotkey/HardwareHotkeyManager.kt).
- [x] **R8 Pinned Hashes**: Populated `EXPECTED_HASHES` map in [`ModelManager.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/litert/ModelManager.kt).
- [x] **R11 Path-Traversal Check**: Added canonical path verification in [`BehaviorRecorder.kt`](file:///d:/Download/Manticlaw/app/src/main/java/com/manticlaw/app/behavior/BehaviorRecorder.kt).

---

### Part V — Voice & Multimodal (H1)
- [x] **V1 Voice Input Pipeline**: Direct PCM audio recording with silence detection and transcription.
- [x] **V2 Speech Synthesis**: TTS voice playback of assistant thoughts and replies.
- [x] **V3 Hands-Free Loop**: Continuous listening turn after TTS finishes speaking.
- [x] **V4 Image Attachments**: Multi-image VLM vision context payload handling.

---

### Part S — Automation Power-User (H1)
- [x] **S1 Macro Recording**: Sequence recording and playback of device tap/swipe/type actions.
- [x] **S2 Deep Link Shortcuts**: Direct launcher shortcuts for app automation bookmark phrases.
- [x] **S3 Webhook Listener**: HTTP webhook intent handling for external session triggers.
- [x] **S4 Scheduled Automation**: Manager for interval and weekly recurring tasks.

---

### Part P & D — Security, GDPR & Store Readiness (H1)
- [x] **P1 PII Masking Validation**: Sanitize credentials, emails, and phone numbers before LLM context.
- [x] **P2 Biometric Skill Install**: Biometric prompt confirmation for sensitive skill installations.
- [x] **D1 Play Policy Compliance**: In-app privacy disclosure screen and accessibility rationale cards.
- [x] **D2 GDPR Self-Service**: One-tap "Export My Data" and "Delete All My Data" flow.
- [x] **D5 Binary Diet**: R8 code shrinking, resource shrinking, and ABI splits.

---

### Parts 10–15 — Monetization, Cloud & Intelligence v2 (H2 & H3)
- [ ] **M1–M4 Commercialization**: Budget caps, provider cost dashboard, Play Billing freemium model.
- [ ] **C1–C5 Ecosystem**: Cross-device encrypted sync server, hosted Skill Marketplace catalog, MCP Client/Server shim.
- [ ] **I1–I7 Intelligence v2**: Evals pipeline, cost/latency model routing, memory compaction, proactive suggestions.
- [ ] **E1–E4 Enterprise**: MDM managed-config, compliance audit log, LLM safety guardrails.
- [ ] **TR1–TR3 Triggers & Hardware**: Notification, geofence, battery triggers; Wear OS companion app.
- [ ] **O1–O4 Ops & Community**: Skill authoring linter, localization pipeline (EN/ZH), SBOM generation.
