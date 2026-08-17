# Contributing to Manticlaw

Thanks for your interest in contributing! Manticlaw is an autonomous on-device AI agent for Android, and every contribution — code, skills, docs, translations, bug reports — makes it better.

## Table of contents

- [Code of conduct](#code-of-conduct)
- [Getting started](#getting-started)
- [Project layout](#project-layout)
- [How the agent works](#how-the-agent-works)
- [Code style](#code-style)
- [Testing](#testing)
- [Ways to contribute](#ways-to-contribute)
- [Pull request process](#pull-request-process)
- [Commit conventions](#commit-conventions)

## Code of conduct

All contributors must follow the [Code of Conduct](CODE_OF_CONDUCT.md). Be respectful, constructive, and inclusive.

## Getting started

### Prerequisites

- **JDK 21** (required — the project compiles to Java 21 bytecode)
- **Android SDK with platform 37** — set `sdk.dir` in a gitignored `local.properties`
- No Android Studio is required, but it's the easiest way to run the app

### Build & verify

```bash
# Compile the main sources
./gradlew compileDebugKotlin

# Run the full unit test suite
./gradlew testDebugUnitTest

# Static analysis (lint + detekt)
./gradlew lintDebug
./gradlew detekt

# Build the debug APK
./gradlew assembleDebug
```

### Running the app

1. Install the debug APK (`app/build/outputs/apk/debug/app-debug.apk`).
2. Grant **Accessibility** permission to "Manticlaw Agent" (Settings → Accessibility).
3. Grant **Display over other apps** and **Notification** permissions when prompted.
4. Open Settings → AI Core and add an LLM API key (any OpenAI-compatible endpoint or Gemini).
5. Chat with the agent — try "open WhatsApp", "search the web for X", or browse the bundled skills.

> **Note**: the agent executes real device actions and sends screen content to your configured LLM/VLM provider. Never test with accounts containing sensitive data.

## Project layout

Manticlaw is a single-module Compose app. See the package table in [README.md](README.md#architecture) for a full overview. The most contributor-relevant packages:

| Path | What lives there |
|---|---|
| `app/src/main/java/com/manticlaw/app/agent/` | `AgentLoop` (the core state machine), planner/executor agents, tool registry |
| `app/src/main/java/com/manticlaw/app/accessibility/` | The UI automation engine (gestures, node search, window tracking) |
| `app/src/main/java/com/manticlaw/app/agent/tools/AgenticToolRegistry.kt` | Where device/search tools are defined — a common first PR target |
| `app/src/main/assets/skills/<id>/SKILL.md` | Markdown skills that teach the agent app-specific automation |
| `app/src/main/assets/app_cards/*.md` | Per-app quick-reference cards |
| `app/src/main/res/values/strings.xml` | All user-facing strings (English source for translations) |
| `app/src/test/java/` | Unit tests (JUnit 4, no Android runtime needed) |

## How the agent works

The core loop lives in `AgentLoop.kt` (an event-driven state machine, ~4,600 lines — the biggest file in the project):

1. **Observe** — capture the accessibility tree (or VLM screenshot as fallback) into a text observation.
2. **Decide** — send the goal + observation to the configured LLM (`UnifiedLlmClient`), which returns tool calls.
3. **Execute** — dispatch each tool call through `AgenticToolRegistry` → `DeviceScheduler` → `AccessibilityExecutor` (real gestures) or search/vision tools.
4. **Verify** — `SuccessMonitor` checks the screen actually changed; on failure `DiagnosisEngine` classifies the root cause and the loop replans or retries.
5. **Learn** — `LearningEngine` records episodes, extracts lessons, and can auto-create skills from successful sessions.

Fast paths (app-launch detection, bookmark/scroll requests, action-memo replay) bypass the LLM entirely when the request is unambiguous — keep this in mind when changing behavior: the same intent can be handled by several paths.

## Code style

- **Kotlin**, following the existing conventions in the codebase (explicit `val`/`const`, data classes for models, `runCatchingCancellable` for cancellable error handling).
- **Formatting** is enforced by **detekt with ktlint formatting rules** (`config/detekt/detekt.yml`, `autoCorrect = true`). Run `./gradlew detekt` before pushing; the report is advisory (`ignoreFailures = true`) but new formatting violations will be flagged in review.
- **Compose**: use the shared components in `ui/components/ManticlawComponents.kt` and the design tokens in `core/theme/` instead of raw Material API calls where practical.
- **Naming**: `SessionRepository`, `AgentLoop`, `DeviceScheduler` — descriptive, no Hungarian notation.
- **Comments**: the codebase documents *why* (design decisions, bug fixes, behavior rationale) — follow that pattern. Don't add obvious "what" comments.

## Testing

- Unit tests live in `app/src/test/java` and run on the JVM — no emulator required.
- **Every behavior change should include a test.** The repo has a large suite of regression tests mirroring fixed behaviors (see `AgentLoopAuditFixesTest`, `FullCodebaseBugFixesTest`) — pure-logic fixes belong in that pattern.
- Instrumented tests (`app/src/androidTest`) require a device; the CI only runs unit tests.
- Run the suite before opening a PR: `./gradlew testDebugUnitTest`.

## Ways to contribute

### Code

- Fix a bug from the issue tracker (look for the `good-first-issue` label).
- Add a new tool to `AgenticToolRegistry` (e.g., a new web search backend, a device capability).
- Improve agent reliability: stuck detection, verification, memory, prompt quality.
- UI/UX improvements to the Compose screens.
- New search/LLM provider integrations in `data/llm/` or `data/search/`.

### Skills (no Kotlin required!)

Skills are the easiest way to contribute. Create `app/src/main/assets/skills/<id>/SKILL.md` following an existing skill's format (frontmatter fields, tools used, example utterances). Test with the actual app you're automating. A good skill covers the common flows of one app and references only tools that exist.

### App cards

`app/src/main/assets/app_cards/<package>.md` — quick-reference cards for popular apps (layout, key screens, automation notes).

### Translations

`strings.xml` is English-only. Add a `values-<locale>/strings.xml` with translated strings — the most approachable first PR there is.

### Documentation & issues

- Improve this repo's docs (README, CONTRIBUTING, skill authoring).
- Answer questions and triage issues in the tracker.

## Pull request process

1. **Fork** the repo and create a branch: `fix/<what>`, `feat/<what>`, `skill/<app>`.
2. Keep the change **small and focused** — one PR per bug/feature/skill.
3. Follow the [PR template](.github/PULL_REQUEST_TEMPLATE.md).
4. Run `./gradlew testDebugUnitTest` and `./gradlew detekt` locally.
5. Push and open the PR — CI runs tests, lint, and builds the debug APK automatically.
6. Address review feedback. Maintainers may ask for tests on behavior changes.

## Commit conventions

- Write a concise, imperative summary line: `Fix stuck-detection false positive on slow loads`.
- Add a body when the change is non-obvious (why, not what — see the existing history).
- One logical change per commit.

---

**Questions?** Open a discussion or ask in your PR. Welcome aboard!