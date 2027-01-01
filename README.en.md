# Hearth

> [中文说明](README.md) · **Download**: [Releases (v2.0.0 APK)](https://github.com/hongliangfrog/hearth/releases/tag/v2.0.0) · **License**: [MIT](LICENSE)

![Hearth Android App](docs/assets/hearth-home.png)

| Multi-Agent Chat | Group Chat (8 Specialists) | Personal Ledger & Memory |
| :---: | :---: | :---: |
| <img src="docs/assets/hearth-chat.jpg" width="240" alt="Hearth multi-agent chat list" /> | <img src="docs/assets/hearth-team.jpg" width="240" alt="Hearth multi-agent group chat" /> | <img src="docs/assets/hearth-profile.jpg" width="240" alt="Hearth personal ledger and memory" /> |

A **local-first, privacy-first home AI butler** living on your phone. Your data stays on your home host while letting you freely switch between local models (Ollama) and cloud LLM APIs. Every action is auditable and reversible.

## Highlights

- **Streaming Chat & Action Cards** — create reminders, notes, and tracked tasks with one-tap undo, voice input, and TTS.
- **Auto Recognition** — extracts deliveries, bills, bank alerts, trips, and appointments from SMS/notifications; OTPs are dropped locally on-device.
- **Personal Finance** — auto-bookkeeping, CSV imports (Alipay / WeChat / bank), duplicate charge & spending anomaly alerts.
- **Proactive Butler** — morning/evening briefings, weekly reviews, hard-deadline fallbacks (independent of the LLM), and quiet hours.
- **Trust & Privacy** — trust-zone routing for PII, tiered permissions, confirmation queue, outbound audit log, and undo history.
- **Offline Fallback** — automatically degrades from home hub (`hearthd`) → cloud API (explicit opt-in) → on-device model → offline queue replay.

## Architecture

- **`apps/android`** — Kotlin + Jetpack Compose Android client
- **`apps/hearthd`** — TypeScript home hub server (`:8700`) with built-in multi-engine support (`butler` / Hermes / dsh), MCP tools, LLM gateway, and scheduler
- **`packages/*`** — shared privacy guard, MCP server, and core modules
- **`contracts/`** — interface & privacy test contracts

## Quick Start

1. Copy `.env.example` → `.env` and `config/models.example.yaml` → `config/models.yaml`.
2. Start the server:
   ```bash
   pnpm install && pnpm test && pnpm build
   ```
3. Build Android:
   ```bash
   cd apps/android && ./gradlew :core:data:testDebugUnitTest :app:assembleDebug
   ```
   Or grab the prebuilt APK from [Releases](https://github.com/hongliangfrog/hearth/releases).

## License

[MIT](LICENSE) · Third-party components listed in [NOTICE.md](NOTICE.md).
