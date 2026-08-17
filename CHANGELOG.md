# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- Open-source community scaffolding: CONTRIBUTING.md, CODE_OF_CONDUCT.md,
  SECURITY.md, issue/PR templates, and GitHub Actions CI (tests, lint, detekt,
  debug APK artifact).

## [1.1.0] — 2026-08-17

Initial open-source release of the Manticlaw agent platform:

- Autonomous agent loop: goal → plan → execute → verify, with replanning,
  stuck detection, and diagnosis-driven recovery.
- Real UI automation via Android Accessibility API (taps, swipes, typing,
  scrolling, deep navigation).
- Multi-modal perception: VLM screen understanding with grounded tapping,
  OCR fallback, voice input (STT), and TTS output.
- Skills (`assets/skills/`) and app cards (`assets/app_cards/`) — markdown-defined
  app automations.
- Memory & learning: multi-tier memory, semantic RAG (LiteRT embeddings),
  episode recording, lesson extraction, auto-skill creation.
- Scheduled & proactive automation via WorkManager and system-event triggers.
- On-device LLM inference (LiteRT: Gemma 2B, TinyLlama, Phi) with pluggable
  tokenizers and GPU/NNAPI delegates.
- Cloud LLM support: any OpenAI-compatible endpoint + Google Gemini, with
  automatic failover.
- Security: biometric-gated credential vault, AES-256 encrypted preferences,
  PII masking, app guardrails, security audit logging.
- Extras: swarm research mode, macro recording, deep links, MCP bridge client,
  diagnostics screens, Halo quick-settings tile, push-to-talk overlay.