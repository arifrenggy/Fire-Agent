# Fire Agent

**An AI agent with its own Ubuntu machine, on your Android phone.**

Open the app and the machine installs itself: a popup downloads Ubuntu,
installs the base tools, and starts one engine process. Then you chat.
The agent works in Ubuntu, in the background, and tells you when it is
done.

## What it does

- **Chat first.** A clean chat screen with no bottom tabs, saved
  conversations in the drawer, streaming answers rendered as Markdown
  (headings, lists, tables, code), a copy-answer button, and a stop
  button. The Terminal lives in the chat three-dot menu; Pengaturan
  (Settings) opens from the drawer, the gear icon, or the same
  three-dot menu. Only planned features are shown.
- **One engine process.** Fire Engine runs inside Ubuntu through
  PRoot: the agent loop and the provider gateway in a single Python
  process. No second gateway process, no web dashboard.
- **Provider accounts in Settings, models in Chat.** OpenRouter, GLM,
  Gemini, Groq, Cohere, NVIDIA NIM, and OpenCode are connected in
  Pengaturan > Provider with your own API
  key, stored encrypted with Android Keystore; that page only connects
  accounts and shows connected status. The primary and backup models
  are picked from the small model picker above the chat composer, which
  lists all models from connected providers: free models first, paid
  or unverified models below, each labelled free or "bisa berbayar,
  tidak terverifikasi". Trial providers (Cohere, NVIDIA NIM) keep
  their trial limits and labels. The choice is
  saved and used by the next message, and a backup route can take over
  when the first provider hits its limit.
- **File attachments in Chat.** The attachment button picks up to 10
  files (25 MB each). They show as chips with name and size before
  sending (image chips and the sent chat bubble show a thumbnail),
  then copy into `/root/workspace/uploads/<session-id>/` in Ubuntu
  so the agent can read them by path. If a copy fails or a file is
  too large, sending is held with a clear message instead of
  claiming the file was sent. Image attachments (jpg, png, webp,
  gif; at most 4 images and 5 MB each per message) are also sent
  to the model as image content when the picked model supports
  vision, and the model button marks known vision and text-only
  models. A text-only model is told honestly that it cannot see
  the image instead of pretending it did; other image formats
  stay in the workspace and are not sent as image content.
- **No separate gateway.** Provider status, model listing, routing, and
  backup-route fallback are imitated natively in the app and engine.
  Nothing else is installed or started for them. Updating from 0.2.7 or
  earlier removes the old separate gateway process, its package, its
  data folder, and its stored secrets once, on first start.
- **A real terminal.** A PTY terminal into the same Ubuntu, opened from
  the chat three-dot menu, for watching the agent work or taking over
  yourself. Antigravity CLI signs in there
  with `agy`; its Google login is not an API key, so chat models come
  from the gateway providers.
- **Approval for dangerous commands.** Commands that can destroy work
  stop at a compact approval pop-up at the bottom of the screen, above
  the chat composer in Chat and still visible in Terminal/Settings,
  with a short summary, Detail for the full command text, and three
  permission levels: once only, always for the same action, or total
  for this chat session only. The approval notification carries
  Approve (once) and Reject buttons. Chat stays readable behind it.
  The decision is
  signed with a key in the Android Keystore that never enters Ubuntu,
  so the agent cannot approve its own commands from its terminal.
  Writes or deletes outside the workspace, uploads, and running a
  download need approval too, reading a private key is refused, and
  the engine's own files cannot be rewritten by the agent.
- **Phone storage and background work.** With your permission the agent
  reads and writes phone storage at `/root/phone`. Long tasks keep
  running with a notification when they finish.
- **Heartbeat and self-recovery.** The foreground service checks the
  engine every 10 seconds, shows its real status in Chat and Pengaturan,
  and restarts it automatically after a crash or an app update, with
  backoff if restarting keeps failing. The notification stop button
  stops the monitor too; it never restarts against your instruction.
- **Agent configuration, sessions, and plugins.** Pengaturan >
  Agent & konfigurasi holds dual mode (chat / background), working
  directory, tool/approval/provider timeouts, step limit, local answer
  cache, granular command permissions (deny list always wins, allow list
  skips the approval card only for commands you listed), and plugin
  hash allowlist. The same settings live in Ubuntu at
  `/root/.fire-agent/config.yaml` (+ `config.json`), sessions in
  `/root/.fire-agent/session/`, example plugins `halo.py`/`waktu.sh` seeded once (approval still required), plugins (`.py`/`.sh`, subprocess, JSON
  in) in `/root/.fire-agent/plugins/`, release notes in
  `/root/.fire-agent/release_notes.md`, version in
  `/etc/fire_agent_version`, and `FIRE_AGENT_*` environment variables
  describe mode, paths, timeouts, and cache in the terminal and tool
  processes. Saving settings reloads the engine with SIGUSR1, no
  restart. The agent reads all app settings and changes writable ones
  through its `app_settings` tool, only after your signed approval
  card; API keys, the bridge token, and the approval key are never
  opened to it, only whether a provider has a key.
- **Workspace explorer and agent log.** Pengaturan > File workspace
  browses `/root/workspace` read-only, with text preview and copy path /
  copy contents; symlinks leaving the workspace are never opened.
  Pengaturan > Log agent shows `/root/.fire-agent/agent.log`, the same
  fixed log the agent can read to debug itself. Provider keys and tokens
  are redacted before anything is written to it, and it rotates by size.
  Pengaturan > Log persetujuan shows the separate approval log
  (`approvals.log`): requested, approved, rejected, or timed out.
- **Search, export, plugin reload, cache control.** Drawer search
  matches chat titles and message contents with a snippet; the open
  chat exports as Markdown through the Android share sheet. Plugins
  reload from Pengaturan > Agent & konfigurasi without restarting the
  app, and the same page shows the answer-cache size and clears it.
  The background notification uses the flame mark and shows whether
  the engine is ready or actively working.
- **Allowed domains, phone status, notify, schedules, memory.**
  Domains you list in Pengaturan > Agent & konfigurasi are permanent
  network permission for one simple fetch from those hosts only;
  uploads, writing files, and combined commands still ask.
  The agent reads real battery, RAM, storage, and network status
  (`phone_status` tool, `/root/.fire-agent/phone_status.json`; data
  quota is not exposed by Android and is reported unknown), sends
  Android notifications with the `notify` tool, creates schedules
  (interval, daily time, five-field cron, or one-shot, with up to
  three retries, after your approval) that run in
  a new session and report by notification, and keeps cross-session
  working memory (`memory` tool) injected into every chat.
  Notifications never stack stale: one fixed id per kind, approval
  and install-progress notifications are cancelled the moment their
  event ends, agent notifications rotate through five slots, repeats
  are suppressed, and transient notifications expire on their own.
- **Plugin catalog and phone-screen bridge.** A curated bundled
  plugin catalog (`halo`, `waktu`, `teks`, `json_rapi`, `hitung`,
  `file_ringkas`) installs/removes from Pengaturan > Agent &
  konfigurasi or through the agent's `plugin_catalog` tool after
  your approval; there is no install-from-URL, and running a plugin
  still needs approval. With the "Fire Agent UI" accessibility
  service enabled by you in Android Settings, the `android_ui` tool
  can screenshot to `/root/workspace/screenshots`, read visible
  screen text, tap, swipe, type, press system buttons, and open
  apps — every action except status asks your approval card first,
  and password fields are never read or typed into.

- **Web search and page reading.** The `web_search` tool queries
  public SearXNG endpoints and DuckDuckGo and returns numbered
  titles, URLs, and snippets; `web_extract` reads a public page or
  PDF as clean text. Both are read-only, bounded in size and time,
  and never cached. When every search source is blocked, the tool
  says so instead of inventing results.
- **MCP servers you add yourself.** Pengaturan > Agent & konfigurasi
  accepts up to five MCP servers as JSON (stdio or HTTP, no OAuth).
  Their tools appear to the agent as `mcp__<server>__<tool>` and run
  through the same tool loop and approval rules. Only you can add or
  change servers; the agent cannot.
- **Subagent delegation.** `delegate_task` hands a side job to an
  isolated subagent with a fresh context, a subset of tools, and its
  own step limit. It cannot delegate again, and its commands still
  stop at your approval card.
- **Skills from a URL, voice answers.** A `SKILL.md` can be imported
  from a public https link (GitHub links included) after your
  approval card; the source URL and hash are stored with it, and
  private or loopback addresses are refused. With the "Bacakan
  jawaban" switch on, Android text-to-speech reads the final answer
  aloud with the device voice; nothing is sent anywhere.
- **Visible tool calls.** Every tool the agent really calls shows
  as a card in chat (name, argument summary, running/done/failed
  status, short result), interleaved with the agent's text in the
  order things happened, live and when the session is reopened.
  Cards start collapsed; tap one to open it and copy its Command and
  Output. What you copy is a redacted summary, not the full text:
  commands are capped at 300 characters and tool output at 600, and
  secrets are masked. Cards are persisted in the session, so a claim
  like "file edited" can be checked against the actual
  `write_file`/`terminal` cards.
- **File and terminal tools that cannot be faked.** The agent reads,
  creates, edits, lists, searches, and deletes files through
  `read_file`, `write_file`, `edit_file`, `list_files`,
  `search_files`, and `delete_file` (deletes always ask your
  approval card), and runs commands through `terminal`. An action
  request answered with narration and no tool call is held back by
  the engine, which nudges the model and forces a real tool call on
  the retry (Hermes stop-guard pattern); tool calls emitted as text
  and differing provider streaming shapes are parsed instead of
  dropped, and cached text answers never stand in for an action.
  Pengaturan > Agent & konfigurasi > Uji fitur > "Uji tool file &
  terminal" proves the whole write/read/edit/list/search/terminal/
  delete cycle directly in the engine, without the model.
- **Hermes-pattern mechanisms.** Verification is enforced by the
  engine, not only requested in the prompt: edits are recorded in a
  ledger and a final answer is held back until fresh evidence
  arrives (re-read plus a test/build/curl marker for code), so an
  unverified "done" never reaches you. The `process` tool is a
  background process registry (start/list/log/stop/restart with pid,
  port, and log recorded; a second server on the same name or port
  is refused while the first is alive). `skill` saves procedural
  `SKILL.md` recipes, `todo` persists across sessions, files are
  checkpointed before the agent's first edit and can be restored,
  `session_search` full-text searches saved sessions (SQLite FTS5),
  memory is two bounded files (`MEMORY.md`, `USER.md`) beside
  `memory.json` and updates automatically: after each finished turn
  the engine reviews the conversation in the background (Hermes
  pattern) and saves durable facts, skipping trivial turns, secrets,
  and unverified claims (toggle: Pengaturan > Agent & konfigurasi >
  Memory otomatis), the system context is frozen per session, long
  histories are compressed by the engine without an extra model
  call, and tools the phone cannot currently serve are not sent to
  the model.

## Install

Download the latest APK from
[Releases](https://github.com/arifrenggy/Fire-Agent/releases) and
install it. Updates install in place, so Ubuntu and chats stay.

First run:

1. Open the app. After the loading screen, the machine install popup runs
   on its own: Ubuntu, base tools, and the agent engine. Wait for the
   four steps to finish.
2. Open **Pengaturan > Provider**, pick a provider such as OpenRouter,
   GLM, Gemini, or Groq,
   paste your API key, and save to connect the account.
3. Go to **Chat**, pick the model from the picker above the composer
   (a backup model is optional, in the same picker), and give the
   agent a task.

## Honest limits

- Android can still kill background work. Allow the battery exemption in
  Pengaturan > Izin and do not swipe the app away while a task runs.
  Force Stop stops everything until you open the app again.
- The engine bridge listens on localhost only and holds provider keys in
  memory while chatting. Do not tunnel it to the public internet.
- The model runs at your provider. The phone runs the agent, its
  terminal, and the gateway, not the model.
- The full Hermes upstream tree is not shipped to the phone, and no
  separate gateway package is installed. The engine keeps the planned
  agent and provider pathways in one small process;
  see [docs/ENGINE.md](docs/ENGINE.md).

## Build from source

Requirements: JDK 17, Android SDK 35, NDK 27, Gradle 8.9.

```bash
./scripts/build-proot-android.sh   # builds PRoot + loader into app/src/main/jniLibs
python3 -m unittest discover -s engine
gradle testDebugUnitTest assembleRelease
```

Without the release keystore the APK is debug-signed and will not update
over the official release.

## Third-party components

- PRoot (Termux fork, GPL-2.0-or-later) and talloc (LGPL-3.0-or-later),
  built from pinned, checksum-verified sources by
  `scripts/build-proot-android.sh`.
- Termux terminal-view and terminal-emulator (Apache-2.0) for the PTY
  terminal.
- Ubuntu Base 24.04 ARM64 from Canonical, downloaded on first use and
  checksum-verified.
- Agent pathways follow Hermes Agent (MIT, Nous Research) and gateway
  logic follows 9Router (MIT, decolua). See
  [docs/THIRD-PARTY.md](docs/THIRD-PARTY.md).

## License

GPL-3.0. See [LICENSE](LICENSE).
