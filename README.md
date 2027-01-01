<div align="center">

# Hearth

**A local-first, privacy-first home AI butler living on your phone**  
Data stays on your home host · Switch freely between Ollama & Cloud LLMs · 8 Specialist Agents · Fully auditable & reversible

<p>
  <a href="https://github.com/hongliangfrog/hearth/releases/tag/v2.0.0"><img src="https://img.shields.io/badge/Release-v2.0.0%20APK-2563eb?style=flat-square&logo=android&logoColor=white" alt="Release v2.0.0" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-10b981?style=flat-square" alt="License MIT" /></a>
  <img src="https://img.shields.io/badge/Client-Kotlin%20%2B%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Server-TypeScript%20%2B%20MCP-3178C6?style=flat-square&logo=typescript&logoColor=white" alt="TypeScript" />
  <img src="https://img.shields.io/badge/Privacy-Local--first-0f172a?style=flat-square" alt="Local-first" />
</p>

<p>
  <a href="README.zh-CN.md">中文说明</a> ·
  <a href="https://github.com/hongliangfrog/hearth/releases/tag/v2.0.0">Download APK</a> ·
  <a href="docs/MANUAL.md">Manual</a> ·
  <a href="docs/ARCHITECTURE.md">Architecture</a>
</p>

<table align="center">
  <tr>
    <td align="center"><img src="docs/assets/hearth-chat.jpg" width="260" alt="Hearth multi-agent chat list" /></td>
    <td align="center"><img src="docs/assets/hearth-team.jpg" width="260" alt="Hearth multi-agent group chat" /></td>
    <td align="center"><img src="docs/assets/hearth-profile.jpg" width="260" alt="Hearth personal ledger and memory" /></td>
  </tr>
  <tr>
    <td align="center"><sub><b>Multi-Agent Chat</b><br/>Chief Butler + 7 Specialists</sub></td>
    <td align="center"><sub><b>Group Chat</b><br/>Collaborate & confirm before acting</sub></td>
    <td align="center"><sub><b>Ledger & Memory</b><br/>Finances, schedules, health & notes</sub></td>
  </tr>
</table>

</div>

---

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
