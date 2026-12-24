# Fire Agent 🔥

**An AI agent with its own Ubuntu machine, on your Android phone.**

[Releases](https://github.com/arifrenggy/Fire-Agent/releases) · [Engine docs](docs/ENGINE.md) · [Third-party docs](docs/THIRD-PARTY.md) · [License](LICENSE) (GPL-3.0)

Open the app and the machine installs itself: a popup downloads Ubuntu, installs the base tools, and starts one engine process. Then you chat. The agent works inside that Ubuntu — reading and writing files, running commands, searching the web — keeps going in the background, and tells you when it is done. Anything that could destroy your work stops at your approval first.

<details>
<summary><strong>What can Fire Agent do?</strong></summary>

Bring your own API key for OpenRouter, GLM, Gemini, Groq, Cohere, NVIDIA NIM, or OpenCode — and every model you can reach appears in one picker, free models on top.

|  |  |
|--|--|
| **Its own Ubuntu, installed by the app** | Ubuntu Base 24.04 (ARM64) runs through PRoot. The agent loop and the provider gateway are a single Python engine process inside it — no second gateway, no web dashboard. |
| **Chat first** | A clean chat screen with saved conversations in the drawer, streaming Markdown answers, copy and stop buttons. The Terminal and Pengaturan (Settings) are one menu tap away. |
| **All models in one picker, free first** | Every model from connected providers is listed above the composer: free models on top with a free label, paid or unverified models below, honestly labelled. A backup model takes over when the first provider hits its limit. |
| **A real terminal** | A PTY terminal into the same Ubuntu — watch the agent work, or take over yourself. |
| **Tools, not narration** | `read_file`, `write_file`, `edit_file`, `list_files`, `search_files`, `delete_file`, `terminal`. Every call shows as a card in chat — name, arguments, status, short result — so a claim like "file edited" can be checked against the actual card. |
| **Attachments** | Pick up to 10 files (25 MB each); they copy into the session's upload folder in Ubuntu so the agent can read them by path. Images also go to the model as image content when it supports vision; a text-only model is told honestly that it cannot see the picture. |
| **Web search and page reading** | `web_search` queries public SearXNG endpoints and DuckDuckGo; `web_extract` reads a public page or PDF as clean text. Read-only, bounded in size and time, never cached. When every source is blocked, the tool says so instead of inventing results. |
| **Background work that survives** | Long tasks keep running with a notification when they finish. A heartbeat checks the engine every 10 seconds, shows its real status, and restarts it after a crash or an app update — the stop button is always respected. |
| **The phone's real status** | `phone_status` reads real battery, RAM, storage, and network values. Data quota is reported as unknown, because Android does not expose it. |
| **Phone storage** | With your permission the agent reads and writes phone storage at `/root/phone`. |
| **Approval before damage — three levels** | Commands that can destroy work stop at a compact approval card: once, always for this action, or total for this chat session. The notification carries Approve (once) and Reject. The decision is signed with a key in the Android Keystore that never enters Ubuntu, so the agent cannot approve its own commands from its terminal. |
| **A message queue** | While the agent is working, the next message waits in the composer queue and is sent in order when the run finishes. Up to 10 can wait, each can be cancelled before it sends, attachments included. |
| **An audit trail (phase 2)** | Every approval request is logged — requested, approved, rejected, or timed out — in a separate approval log, viewable from **Pengaturan > Log persetujuan**. |
| **MCP servers you add yourself** | Up to five MCP servers (stdio or HTTP) as JSON. Their tools appear as `mcp__<server>__<tool>` and pass the same approval rules. No OAuth; only you can add or change servers — the agent cannot. |
| **Subagents** | `delegate_task` hands a side job to an isolated subagent with a fresh context, a subset of tools, and its own step limit. It cannot delegate again, and its commands still stop at your approval card. |
| **Schedules and one-shot timers** | Interval, daily time, five-field cron, or one-shot — created after your approval, run in a fresh session, report by notification, up to three retries. |
| **Skills** | Import a `SKILL.md` from a public https link after your approval; the source URL and hash are stored with it, and private or loopback addresses are refused. |
| **Plugins** | Small `.py`/`.sh` plugins with JSON in/out, plus a curated bundled catalog. Running a plugin still needs your approval. |
| **Spoken answers** | Flip **Bacakan jawaban** and Android text-to-speech reads the final answer aloud with the device voice. Nothing is sent anywhere. |

</details>


## Install

Download the latest APK (v0.5.5) from [Releases](https://github.com/arifrenggy/Fire-Agent/releases) and install it. Updates install in place — Ubuntu and chats stay.

First run:

1. Open the app. The install popup runs on its own: Ubuntu, base tools, and the engine. Wait for the four steps.
2. Open **Pengaturan > Provider**, pick a provider such as OpenRouter, GLM, Gemini, or Groq, paste your API key, and save.
3. Go to **Chat**, pick a model from the picker above the composer (a backup model is optional), and give the agent a task.

## Where things live

| Place | What |
|--|--|
| **Pengaturan > Provider** | Connect accounts; API keys are stored encrypted with the Android Keystore. |
| **Model picker, in Chat** | Primary and backup model, free models first. |
| **Pengaturan > Agent & konfigurasi** | Chat/background mode, working directory, timeouts, step limit, command permissions, plugins and skills, MCP servers, allowed domains. |
| **Pengaturan > File workspace** | Read-only browse of `/root/workspace`, with text preview and copy. |
| **Pengaturan > Log agent / Log persetujuan** | The agent log and the separate approval (audit) log. |
| `/root/.fire-agent/` in Ubuntu | Config, sessions, plugins, memory — the same files the terminal sees. |

## Honest limits

- Android can still kill background work. Allow the battery exemption in **Pengaturan > Izin** and don't swipe the app away while a task runs. Force Stop stops everything until you open the app again.
- The engine bridge listens on localhost only. Do not tunnel it to the public internet.
- The model runs at your provider. The phone runs the agent, the terminal, and the gateway — not the model.
- MCP has no OAuth, and only you can add or change servers.
- Antigravity is available only as a Terminal login (`agy`); it is not a chat provider.
- Phone status reads real battery, RAM, storage, and network values; data quota is reported as unknown rather than guessed.

## Build from source

Requirements: JDK 17, Android SDK 35, NDK 27, Gradle 8.9.

```bash
./scripts/build-proot-android.sh   # builds PRoot + loader into app/src/main/jniLibs
python3 -m unittest discover -s engine
gradle testDebugUnitTest assembleRelease
```

Without the release keystore the APK is debug-signed and will not update over the official release.

## Third-party components

- PRoot (Termux fork, GPL-2.0-or-later) and talloc (LGPL-3.0-or-later), built from pinned, checksum-verified sources by `scripts/build-proot-android.sh`.
- Termux terminal-view and terminal-emulator (Apache-2.0) for the PTY terminal.
- Ubuntu Base 24.04 ARM64 from Canonical, downloaded on first use and checksum-verified.
- Agent pathways follow Hermes Agent (MIT, Nous Research) and gateway logic follows 9Router (MIT, decolua). See [docs/THIRD-PARTY.md](docs/THIRD-PARTY.md).

## License

GPL-3.0. See [LICENSE](LICENSE).
