# Manticlaw App Improvement Plan

## Overview
Comprehensive analysis of the Manticlaw codebase reveals several categories of improvements needed, organized by priority. This plan covers security gaps, architectural debt, performance optimizations, missing features, testing gaps, and documentation needs.

---

## Architecture Overview

```mermaid
graph TD
    A[User Prompt] --> B[AgentLoop]
    B --> C[Planner]
    C --> D[LLM - UnifiedLlmClient]
    D --> E[DeviceScheduler]
    E --> F[AccessibilityExecutor]
    E --> G[VisionPipeline]
    B --> H[LearningEngine]
    H --> I[EpisodeRecorder]
    H --> J[LessonDao]
    B --> K[SuccessMonitor]
    K --> L[SkillRepository]
    F --> M[NodeSearchEngine]
    F --> N[GestureManager]
    G --> O[VisionCache]
    G --> P[VlmClient]
```

---

## Priority 1: Critical Security & Build Issues

| # | Item | File | Description |
|---|------|------|-------------|
| 1 | Model integrity hashes | `ModelManager.kt:112` | Fill EXPECTED_HASHES with real SHA-256 digests for bundled LiteRT models |
| 2 | Deprecated API key constant | `SecureStorage.kt:81` | Migrate all KEY_AGENT_API_KEY references to provider-scoped keys |
| 3 | Deprecated window APIs | `Theme.kt:82` | Remove statusBarColor/navigationBarColor (no-op on API 35+) |
| 4 | Build verification | Root `build.gradle` | Ensure all changes compile - Gradle build was denied previously |

## Priority 2: Architectural Debt

| # | Item | Description |
|---|------|-------------|
| 5 | Consolidate `runCatchingCancellable` | Duplicated in `AgentLoop.kt`, `LearningEngine.kt`, and others - move to `core/` package |
| 6 | VisionCache TTL/size limits | Current cache has no eviction policy |
| 7 | Circuit breaker for LLM | Prevent cascading failures during provider outages |
| 8 | Adaptive step timeout | Currently fixed 45s, should adjust based on action complexity |
| 9 | Memory pressure monitoring | Proactively clear caches on low memory |
| 10 | Batch Room writes | SessionRepository writes per-message, should batch |

## Priority 3: Testing Gaps

| # | Item | Description |
|---|------|-------------|
| 11 | Skill integration tests | End-to-end flow testing |
| 12 | Performance regression tests | Agent loop latency baselines |
| 13 | VisionPipeline coverage | Increase test coverage |
| 14 | Accessibility fuzzing | Fuzz test tree parsing |
| 15 | Network chaos testing | Simulate LLM call failures |
| 16 | UI test fixtures | Common app patterns (Reddit, YouTube, Instagram) |

## Priority 4: New Skills & Features

| # | Item | Description |
|---|------|-------------|
| 17 | Email Automation | Compose, send, search emails |
| 18 | Payment/Wallet | GPay, PhonePe interaction |
| 19 | Maps/Navigation | Search locations, directions |
| 20 | File Sharing | Share files between apps via intent |
| 21 | Skill versioning | Track Android version compatibility |
| 22 | Skill metrics | Success rate, avg steps, latency |
| 23 | Skill marketplace UI | Browse, install, rate community skills |

## Priority 5: Developer Experience

| # | Item | Description |
|---|------|-------------|
| 24 | KDoc for public APIs | Comprehensive documentation |
| 25 | ADRs | Architecture Decision Records |
| 26 | README diagrams | Mermaid diagrams for agent loop, vision, learning |
| 27 | Debug overlay | Real-time agent state display |
| 28 | Skill hot-reload | Development-time skill reloading |
| 29 | Skill testing framework | Unit test skills without full agent |
| 30 | Profiling hooks | Phase timing measurement |

## Priority 6: Security & Privacy Enhancements

| # | Item | Description |
|---|------|-------------|
| 31 | Key rotation reminders | UI notifications for API key rotation |
| 32 | Audit logging | Log all sensitive operations |
| 33 | LLM rate limiting | Prevent API abuse |
| 34 | E2E encryption | Session history sync encryption |
| 35 | StrongBox integration | Secure enclave for capable devices |
| 36 | Biometric gate | Auth for sensitive skill execution |

## Priority 7: Platform & Scalability

| # | Item | Description |
|---|------|-------------|
| 37 | Multi-provider LLM | Automatic failover between providers |
| 38 | Skill A/B testing | Compare skill implementations |
| 39 | Federated learning | Privacy-preserving lesson sharing |
| 40 | Plugin architecture | Custom accessibility strategies |
| 41 | Foldable support | Multi-window scenarios |
| 42 | PWA companion | Remote monitoring web app |
| 43 | Multi-device handoff | Continue tasks on another device |

## Priority 8: Documentation

| # | Item | Description |
|---|------|-------------|
| 44 | CONTRIBUTING.md | Development setup guide |
| 45 | Skill authoring guide | How to create and test skills |
| 46 | Accessibility docs | Service requirements and permissions |
| 47 | Troubleshooting guide | Common issues and fixes |
| 48 | Architecture video | Video walkthrough |
| 49 | Known limitations | Document workarounds |

</parameter>