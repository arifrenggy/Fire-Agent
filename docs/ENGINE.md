# Fire Engine

One Python process inside Ubuntu (standard library only). Since 0.4.3 the
code is `app/src/main/assets/engine.py` (the stateful core: paths, config,
bridge token, runs, tool dispatch, HTTP handler) plus the
`app/src/main/assets/fire_engine/` package of pure/parameterized modules
(redaction, YAML config, approval crypto, permissions, providers, plugin
catalog data, UI validation, verification classification, context
compression, tool schemas, tool-call parsing, memory review, scheduling,
stream parsing, web fetch/extract, MCP client). Modules never read engine globals; `engine.py` re-exports
their public names, so behavior and the agent-facing API are unchanged.
The app installs the whole package next to `engine.py` in
`/root/sandalwood/fire_engine/` and replaces it wholesale on update so
stale modules cannot linger. It replaces the v0.1.0 pair of separate
Hermes and 9Router processes and the 9Router web dashboard.

Tests: `python3 -m unittest discover -s engine` (134 tests: engine
behavior, per-module units, and HTTP end-to-end journeys with a scripted
provider and real tools/approvals).

## Why not the full upstream trees

Hermes Agent (MIT, Nous Research) is a very large repository with a TUI, web
dashboard, messaging gateways, and many optional toolsets. 9Router (MIT,
decolua) is a JavaScript gateway with its own dashboard. Shipping both trees
to a modest phone, then running two runtimes, is the opposite of the goal.
Fire Engine therefore keeps the pathways this app actually plans,
written as one small process:

- Agent core pathways, following the Hermes shape: conversation loop,
  tool calling (terminal, read file, write file), approval before
  dangerous commands, stop, saved sessions driven by the Android UI.
- Gateway module, following 9Router's logic: provider routing for Groq,
  OpenRouter, and OpenCode Zen, model listing, connection test, and
  fallback to a backup route on HTTP 429, 5xx, or network failure, with
  the switch shown in chat instead of happening silently.

Antigravity signs in with a Google account through its own CLI (`agy` in
the Terminal). Its token is not an API key a gateway can reuse, so the
gateway reports that honestly rather than pretending to route it.

## Web tools (0.5.0)

`web_search` and `web_extract` live in `fire_engine/web.py` and use only
the standard library. Search tries public SearXNG JSON endpoints and
DuckDuckGo HTML, returning numbered titles, URLs and snippets. Extraction
reads HTML (headings, paragraphs, lists, resolved links) and PDFs
(literal and hex strings, including identity CMap fonts). Both are
read-only, bounded by a 2 MB/20 s budget, never cached, and need no
approval because they only fetch public pages. When every search source
is blocked or challenged, the tool says so instead of inventing results.

## MCP (0.5.1)

`fire_engine/mcp.py` speaks MCP 2024-11-05 over stdio or HTTP JSON-RPC,
without OAuth. Pengaturan > Agent & konfigurasi accepts up to five servers
as JSON; their tools are exposed as `mcp__<server>__<tool>` and run through
the normal tool loop. Servers are cached per settings and stay alive for
the engine process. No auth headers, resources, or prompts; the agent
cannot add or change servers, only the user in Pengaturan.

## Delegation (0.5.2)

`delegate_task` runs an isolated subagent: fresh context (no parent
transcript), a tool subset, its own step limit (1-12), and the parent's
stop flag and approval cards. It cannot delegate again. Results are the
subagent's final text, logged under `delegate` in agent.log.

## Schedules (0.5.3)

The schedule tool accepts a 5-field cron, a one-shot `runAt` (ISO 8601 or
YYYY-MM-DD HH:MM), and retries 0-3 with `retryDelaySeconds`. The Android
scheduler claims a run by advancing nextRunAt first; a one-shot is
disabled at claim and retried or left disabled after the result. Kotlin
mirrors cron next-run in ScheduleLogic, so a cron schedule keeps its
cadence without an engine call.

## Skills from a URL (0.5.4)

`skill action=import` fetches a SKILL.md from a public https URL (GitHub
blob links are rewritten to raw), validates frontmatter name/description,
asks for an approval card, and stores the skill with its source URL and
SHA-256. Only public hosts are allowed; loopback/private targets are
refused. Local imports exist only for tests via an env flag.

## Voice answers (0.5.4)

Android TextToSpeech reads the final answer when the "Bacakan jawaban"
switch is on (default off). It uses the device voice, sends no audio or
text anywhere, and stops when the next message starts. No extra
dependency or audio file; Markdown/link syntax is stripped first.

## Hermes TUI pathway to Android button

| Hermes pathway | Fire Agent Android surface |
|---|---|
| Send message / agent loop | Chat composer and streaming answer |
| Stop current run | Stop button in the composer |
| New session | New chat button and drawer |
| Session list / resume | Drawer saved chats with search |
| Model picker | Small picker above the chat composer; only connected providers, then all their models (free first, paid/unknown below with labels); primary and fallback sections |
| Provider setup | Pengaturan > Provider, native form; account connection and connected status only |
| Approve / deny command | Compact approval pop-up at the bottom of the screen (above the composer in Chat, also in Terminal/Settings); summary, Detail for the full command, Reject / once / always (same action) / total (this session only); notification Approve (once) and Reject buttons |
| Terminal tool output | Collapsible tool cards in chat (collapsed by default; Command/Output copy is a redacted summary capped at 300/600 characters), full PTY in the Terminal opened from the chat three-dot menu |
| Settings | Pengaturan from the drawer, the gear icon, or the chat three-dot menu; there are no bottom tabs |
| Status | Pengaturan and the install popup |

Only planned features are shown. There is no microphone button. The
attachment button in Chat copies up to 10 files (25 MB each) into
`/root/workspace/uploads/<session-id>/` before the message is sent;
a failed copy holds the message instead of claiming success. The
saved user message lists those paths (image lines add mime, size,
and dimensions in parentheses); that path list is the single
Android-to-engine attachment contract. `fire_engine/vision.py`
reads only paths inside the uploads folder, verifies image magic
bytes, and sends at most 4 jpg/png/webp/gif images of 5 MB each as
OpenAI-compatible `image_url` data URIs when the routed model is a
known vision model. Text-only and unknown models receive no image
and an honest cannot-see note instead. Base64 exists only in that
provider payload: sessions, history, and logs keep paths and text,
and image data URIs are redacted from log lines.

## Bridge

The app talks to the engine at `127.0.0.1:20129` with a random token.
The token reaches the engine over stdin at startup, never through the
environment, because the agent's terminal shares the same Ubuntu and
could read `/proc/<pid>/environ` (audit 2026-12-23, critical 1). The
token is transport hygiene only: approval decisions additionally
require an ECDSA signature from a private key in the Android Keystore
that never enters Ubuntu. The engine verifies it with the public key,
the only approval material in its environment. File tools follow a
path policy: writes are free in the workspace and `/root/phone`,
protected paths (engine code, shell startup files, system trees) are
refused outright, and writes elsewhere need the approval card.

API keys are stored encrypted with Android Keystore in the app and
sent to the engine in memory per chat; the engine does not write them to
disk or logs. The port is localhost only; do not tunnel it to the public
internet.

## Agent-facing files and settings (0.3.0, sync fixed in 0.3.1)

The in-app agent asked for these from inside Ubuntu; they now exist and
are written by the app (`Engine.syncAgentFiles`), not invented by the
model. Sync runs behind the loading screen (preload: saved sessions,
then settings into Ubuntu), again on every engine start, and every
10 seconds from the heartbeat monitor — each file independently, with
failures logged to `agent.log` instead of swallowed. The engine also
self-heals its own files at startup and mirrors config from the chat
settings snapshot, so one failed app-side sync can no longer leave
folders without files. `heartbeat.json` is the in-Ubuntu pulse proof
(rewritten every 10 seconds); the monitor itself lives in Android.

| Path | What |
|---|---|
| `/root/.fire-agent/config.yaml` / `config.json` | Every non-secret setting: mode, working directory, provider/model, fallback, timeouts, step limit, cache, command permissions, paths |
| `/root/.fire-agent/session/<id>.json` + `current.json` | Saved run record per chat (routes without keys, redacted events), restored when a chat arrives with no history |
| `/root/.fire-agent/plugins/` | `.py`/`.sh` plugins (examples `halo.py`/`waktu.sh` seeded once, approval still required), run as subprocesses with JSON on stdin/argv, never imported into the engine. Curated bundled catalog (`halo`, `waktu`, `teks`, `json_rapi`, `hitung`, `file_ringkas`) via `plugin_catalog` tool / Pengaturan, approval-gated, no install-from-URL |
| `/root/workspace/screenshots/` | Screenshots from the `android_ui` tool (accessibility service the user enables; per-action approval; password fields never read/typed) |
| `/root/.fire-agent/agent.log` | Redacted debug log, readable by the agent |
| `/root/.fire-agent/release_notes.md` | Truthful release notes, rewritten by the app |
| `/root/.fire-agent/heartbeat.json` | Engine pulse proof: version, pid, uptime, updated every 10 seconds |
| `/root/.fire-agent/cache.json` | Answer cache file (not a folder); tool-using answers are not cached |
| `/etc/fire_agent_version` | Engine version |

`FIRE_AGENT_*` environment variables (mode, workspace, config/session/
plugins/log paths, timeouts, cache) are set in the Terminal and in tool
and plugin subprocesses, with secret-shaped variables stripped. Config
precedence is environment > `config.yaml` > defaults, values clamped;
saving Pengaturan > Agent & konfigurasi rewrites the file and sends the
engine SIGUSR1 to reload without a restart. Permission allow/deny lists
and plugin hash allowlists are never read from the config file — the
agent shares this Ubuntu, so a file it can reach must not widen its own
permissions. They live in app settings and arrive per chat request.

The `app_settings` tool reads the full settings snapshot (providers
carry `hasKey` only) and changes one writable key at a time through the
signed approval card; the app validates and applies it, then rewrites
config and reloads the engine. API keys, the bridge token, and the
approval private key are not readable or writable through it.

Dual mode: chat mode streams in the composer; background mode runs the
task while the user moves around the app, with a stop control, approval
card, and a done notification. The engine also exposes `POST
/background` + `/background/status` and `POST /session` on the
token-guarded localhost bridge. Answer cache: exact same messages and
model, no tool use, bounded entries with a TTL, stored without keys.
