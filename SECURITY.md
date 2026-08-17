# Security Policy

Manticlaw is an automation agent with deep device access (accessibility, screen
capture, credential vault) — security is treated seriously here.

## Supported versions

| Version | Supported |
|---|---|
| latest (main) | ✅ |
| previous release | ✅ |
| older releases | ❌ |

## Reporting a vulnerability

**Do not open a public issue for security vulnerabilities.** Use GitHub's
[private vulnerability reporting](https://github.com/MohammadSaifAnsari/MantiClaw-Agent/security/advisories/new)
(preferred), or email the maintainers privately via the GitHub profile contact
info.

Please include:

- Type of vulnerability (RCE, credential leak, privilege escalation, PII exposure, etc.)
- Affected component (accessibility service, credential vault, LLM provider plumbing, memory store, ...)
- Step-by-step reproduction, and impact
- Suggested fix, if you have one

We aim to acknowledge reports within **72 hours** and to ship a fix within
**14 days** for critical issues.

## What matters most

- **Credential vault** (`data/prefs/CredentialVault.kt`) — biometric-gated storage; any bypass is critical.
- **Encryption** (`data/prefs/SecureStorage.kt`) — key derivation, rotation, and storage.
- **PII handling** (`logging/PiiMasker.kt`, memory stores) — the agent processes real screen content; masking must never regress.
- **LLM API keys** — must only ever be stored encrypted, never logged or committed.
- **Accessibility service** (`accessibility/`, `service/ManticlawAccessibilityService.kt`) — prompt-injection resistance and command safety (see `guardrail/AppGuardrail.kt`).

## Safe disclosure

- Never include real credentials, tokens, or personal data in reports.
- Redact screenshots/screen captures before attaching them.
- If you demonstrate on a device, use test accounts.

## Out of scope

- Third-party LLM/VLM provider outages or policy issues.
- Issues caused by the user's own LLM API key or provider configuration.

Thanks for helping keep Manticlaw safe.