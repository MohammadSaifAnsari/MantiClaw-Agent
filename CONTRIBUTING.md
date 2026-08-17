# Contributing to Manticlaw

Thank you for your interest in contributing to **Manticlaw**! Manticlaw is an autonomous, on-device AI agent platform for Android.

---

## 1. Project Architecture Overview

Manticlaw is built with Kotlin, Jetpack Compose, and Hilt dependency injection following modern Android architecture patterns:

- **`agent/`**: Core `AgentLoop` state machine, tool registries, verification pipelines, and learning engine.
- **`accessibility/`**: Real UI automation engine (`GestureManager`, `NodeSearchEngine`, `AccessibilityMetrics`).
- **`data/llm/`**: `UnifiedLlmClient` routing across `LlmClient` (OpenAI-compatible), `GeminiClient` (Google AI Studio), and `LocalLlmClient` (LiteRT).
- **`data/skill/`**: `SkillRepository` and `SkillMarketplace` for local and remote skill management.
- **`ui/`**: Jetpack Compose screens (`ChatScreen`, `SessionsScreen`, `MemoryScreen`, `ScheduleScreen`, `SkillsScreen`, `DiagnosticsScreen`, `SettingsScreen`).

---

## 2. Development Setup

### Prerequisites
- JDK 17 or higher
- Android SDK (API Level 34+)
- Gradle 8.x (bundled via `gradlew`)

### Build & Verify Commands
```powershell
# Compile Kotlin sources
.\gradlew.bat compileDebugKotlin

# Run unit tests
.\gradlew.bat testDebugUnitTest

# Assemble Debug APK
.\gradlew.bat assembleDebug

# Run static analysis
.\gradlew.bat detekt
```

---

## 3. Pull Request Guidelines

1. **Keep PRs Focused**: Avoid giant refactors. Keep changes scoped to a single feature or bug fix.
2. **Never Break Compilation**: Run `.\gradlew compileDebugKotlin` and `.\gradlew testDebugUnitTest` prior to opening your PR.
3. **Follow Architectural Conventions**:
   - Do NOT perform blocking file or network I/O on the main looper thread.
   - Use Hilt for dependency injection (`@Singleton` / `@HiltViewModel`).
   - Preserve existing API signatures and docstrings.
