"""Tool schemas sent to the provider (data only).

Toolset gating (Hermes check_fn pattern) stays in engine.build_tools.
"""


TOOLS = [
    {"type": "function", "function": {
        "name": "terminal",
        "description": ("REQUIRED for running anything: execute a shell "
                        "command in Ubuntu and return its real output "
                        "and exit status. Describing a command in chat "
                        "does NOT run it. Working directory is the "
                        "workspace (/root/workspace by default); phone "
                        "storage is /root/phone when permission is "
                        "granted. Dangerous commands automatically show "
                        "the user an approval card, so call this instead "
                        "of asking permission in text."),
        "parameters": {"type": "object", "properties": {
            "command": {"type": "string",
                        "description": "Exact shell command to run"}},
            "required": ["command"]}}},
    {"type": "function", "function": {
        "name": "web_search",
        "description": ("REQUIRED to find information on the internet: "
                        "search a query and get numbered titles, URLs and "
                        "snippets. Use this instead of guessing or of curl "
                        "when you only need to find sources. Returns 3-10 "
                        "results; if it says the search was blocked, say so "
                        "honestly instead of inventing answers."),
        "parameters": {"type": "object",
                       "properties": {
                           "query": {"type": "string",
                                     "description": "Search query, in the "
                                     "language the user wrote it"},
                           "limit": {"type": "integer",
                                     "description": "3-10, default 8"}},
                       "required": ["query"]}}},
    {"type": "function", "function": {
        "name": "web_extract",
        "description": ("REQUIRED to read a web page or PDF: fetch a URL and "
                        "return its readable text (headings, paragraphs, "
                        "lists, links). Use this instead of curl for reading "
                        "content, with a URL from web_search or from the "
                        "user. HTML and PDF are supported; images and binaries "
                        "are not. Returns at most 20000 characters."),
        "parameters": {"type": "object",
                       "properties": {
                           "url": {"type": "string",
                                   "description": "Full https:// URL"},
                           "maxChars": {"type": "integer",
                                        "description": "Optional cap, default "
                                                       "20000"}},
                       "required": ["url"]}}},
    {"type": "function", "function": {
        "name": "read_file",
        "description": ("REQUIRED to see a file: read a text file and "
                        "return its real content. Never claim a file "
                        "exists or guess its content without calling "
                        "this. Path may be absolute or relative to the "
                        "workspace."),
        "parameters": {"type": "object", "properties": {
            "path": {"type": "string"}}, "required": ["path"]}}},
    {"type": "function", "function": {
        "name": "write_file",
        "description": ("REQUIRED to create or replace a file: write "
                        "content to path, creating folders. Typing code "
                        "or file content in your chat reply does NOT "
                        "create any file; only this tool does. Path may "
                        "be absolute or relative to the workspace."),
        "parameters": {"type": "object", "properties": {
            "path": {"type": "string"}, "content": {"type": "string"}},
            "required": ["path", "content"]}}},
    {"type": "function", "function": {
        "name": "edit_file",
        "description": ("Edit an existing file by replacing exact "
                        "old_text with new_text. Prefer this over "
                        "rewriting a whole file. old_text must match "
                        "the file exactly; read the file first. Fails "
                        "without changing anything when old_text is "
                        "missing or matches more than once (unless "
                        "replace_all is true)."),
        "parameters": {"type": "object", "properties": {
            "path": {"type": "string"},
            "old_text": {"type": "string"},
            "new_text": {"type": "string"},
            "replace_all": {"type": "boolean"}},
            "required": ["path", "old_text", "new_text"]}}},
    {"type": "function", "function": {
        "name": "list_files",
        "description": ("List files and folders at a path (default the "
                        "workspace) with sizes. Use this to check what "
                        "really exists instead of guessing or claiming "
                        "a project/folder was created."),
        "parameters": {"type": "object", "properties": {
            "path": {"type": "string"},
            "recursive": {"type": "boolean"}},
            "required": []}}},
    {"type": "function", "function": {
        "name": "search_files",
        "description": ("Search file contents under a folder for a "
                        "text query and return matching file:line "
                        "results. Use it to find code/text instead of "
                        "guessing where something is."),
        "parameters": {"type": "object", "properties": {
            "query": {"type": "string"},
            "path": {"type": "string"}},
            "required": ["query"]}}},
    {"type": "function", "function": {
        "name": "delete_file",
        "description": ("Delete one file. Always shows the user an "
                        "approval card first, so call this instead of "
                        "asking permission in text or using rm for a "
                        "single file. A checkpoint snapshot is kept."),
        "parameters": {"type": "object", "properties": {
            "path": {"type": "string"}}, "required": ["path"]}}},
    {"type": "function", "function": {
        "name": "app_settings",
        "description": ("Read all Fire Agent app settings (provider, model, "
                        "fallback, mode, working directory, timeouts, cache, "
                        "command permissions, paths, which providers have a "
                        "key) or change one writable setting. Writable keys "
                        "for action=set: provider, model, fallbackProvider, "
                        "fallbackModel, backgroundMode, workingDirectory, "
                        "toolTimeoutSeconds, approvalTimeoutSeconds, "
                        "providerTimeoutSeconds, maxSteps, cacheEnabled, "
                        "cacheTtlSeconds, allowCommands, denyCommands, "
                        "pluginAllowHashes, allowedDomains (permanent "
                        "per-domain network permission, one hostname per "
                        "line, *.example.com for subdomains). "
                        "action=list_keys returns that "
                        "writableKeys list; action=get returns values plus "
                        "providers with hasKey. API keys, "
                        "tokens, and passwords are never readable or "
                        "writable here; the user enters keys in Pengaturan. "
                        "A change shows the user an approval card first."),
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string", "enum": ["get", "set", "list_keys"]},
            "key": {"type": "string"},
            "value": {"anyOf": [{"type": "string"}, {"type": "number"},
                                 {"type": "boolean"},
                                 {"type": "array", "items": {"type": "string"}}],
                      "description": "New value for action=set"}},
            "required": ["action"]}}},
    {"type": "function", "function": {
        "name": "delegate_task",
        "description": ("Run an isolated subagent on a task with its own "
                        "context and a subset of tools; it does not see "
                        "the parent conversation. prompt is the task; "
                        "optional tools limits the subset (default the "
                        "safe read/web/terminal set); maxSteps 1-12 "
                        "default 8. The result is the subagent's final "
                        "text. Never use it for a simple one-step answer."),
        "parameters": {"type": "object",
                       "properties": {
                           "prompt": {"type": "string",
                                      "description": "Task for the subagent"},
                           "tools": {"type": "array",
                                     "items": {"type": "string"},
                                     "description": "Optional tool name subset"},
                           "maxSteps": {"type": "integer",
                                        "description": "1-12, default 8"}},
                       "required": ["prompt"]}}},
    {"type": "function", "function": {
        "name": "memory",
        "description": ("Working memory across sessions: current task, "
                        "step reached, and notes. action=get reads it, "
                        "set_task saves task+step, add_note appends a "
                        "note, clear erases it. It is injected into "
                        "every chat context, so update it as work moves."),
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string",
                       "enum": ["get", "set_task", "add_note", "clear",
                       "read_files", "append_memory", "append_user",
                       "replace_memory", "replace_user"]},
            "task": {"type": "string"}, "step": {"type": "string"},
            "note": {"type": "string"},
            "content": {"type": "string"}}, "required": ["action"]}}},
    {"type": "function", "function": {
        "name": "schedule",
        "description": ("Recurring tasks run by the Android app. "
                        "action=create needs title, prompt, and either "
                        "intervalMinutes (5-10080) or dailyTime HH:MM; "
                        "it asks the user's approval first. list, "
                        "delete, enable, disable manage schedules by id. "
                        "Results land in a new session plus a notification."),
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string",
                       "enum": ["create", "list", "delete", "enable",
                                "disable"]},
            "id": {"type": "string"}, "title": {"type": "string"},
            "prompt": {"type": "string"},
            "intervalMinutes": {"type": "integer"},
            "dailyTime": {"type": "string"}},
            "required": ["action"]}}},
    {"type": "function", "function": {
        "name": "phone_status",
        "description": ("Real phone status written by the Android app: "
                        "battery percent/charging, RAM, storage, network "
                        "type and metered flag. Check before heavy work."),
        "parameters": {"type": "object", "properties": {},
                       "required": []}}},
    {"type": "function", "function": {
        "name": "plugin_catalog",
        "description": ("Curated bundled plugin repository. "
                        "action=list shows catalog plugins, whether "
                        "installed, and their SHA-256. action=install "
                        "or remove by name asks the user's approval "
                        "first; installing never allowlists a plugin, "
                        "running it still needs approval. Only bundled "
                        "catalog plugins can be installed this way; "
                        "there is no install-from-URL."),
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string",
                       "enum": ["list", "install", "remove"]},
            "name": {"type": "string"}},
            "required": ["action"]}}},
    {"type": "function", "function": {
        "name": "android_ui",
        "description": ("See and operate the phone screen through "
                        "the Fire Agent UI accessibility service, "
                        "which the user must enable in Android "
                        "Settings > Accessibility. action=status "
                        "checks it. screenshot saves a PNG to "
                        "/root/workspace/screenshots/, tree reads "
                        "visible text/buttons (password fields hidden), "
                        "tap_text/tap/swipe/type_text/global/open_app "
                        "operate the screen. Every action except "
                        "status asks the user's approval card first, "
                        "per action. Coordinates are relative "
                        "0-1000. delaySeconds (0-10) gives the user "
                        "time to switch apps after approving."),
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string",
                       "enum": ["status", "screenshot", "tree",
                                "tap_text", "tap", "swipe", "type_text",
                                "global", "open_app"]},
            "text": {"type": "string"},
            "x": {"type": "number"}, "y": {"type": "number"},
            "x1": {"type": "number"}, "y1": {"type": "number"},
            "x2": {"type": "number"}, "y2": {"type": "number"},
            "durationMs": {"type": "integer"},
            "delaySeconds": {"type": "integer"},
            "replace": {"type": "boolean"},
            "target": {"type": "string",
                       "enum": ["back", "home", "recents",
                                "notifications", "quick_settings"]},
            "package": {"type": "string"}},
            "required": ["action"]}}},
    {"type": "function", "function": {
        "name": "skill",
        "description": ("Procedural memory: SKILL.md recipes saved "
                        "after complex work so the next session reuses "
                        "a proven route. action=list shows skills and "
                        "staleness, read loads one (do this before "
                        "using its recipe), write saves name+"
                        "description+content, import fetches a SKILL.md "
                        "from a public https/raw GitHub URL after your "
                        "approval and records its source/hash, archive "
                        "removes it from the index, curator archives "
                        "skills unused for 30 days and reports stale "
                        "ones."),
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string",
                       "enum": ["list", "read", "write", "import",
                                "archive", "curator"]},
            "name": {"type": "string"},
            "description": {"type": "string"},
            "content": {"type": "string"},
            "url": {"type": "string",
                    "description": "URL untuk import (raw GitHub atau https publik)."}},
            "required": ["action"]}}},
    {"type": "function", "function": {
        "name": "todo",
        "description": ("Persistent task list across sessions. "
                        "action=list, add (text), update (id, status "
                        "pending/in_progress/done), complete, delete, "
                        "clear. Keep it current on multi-step work."),
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string",
                       "enum": ["list", "add", "update", "complete",
                                "delete", "clear"]},
            "id": {"type": "string"}, "text": {"type": "string"},
            "status": {"type": "string",
                       "enum": ["pending", "in_progress", "done"]}},
            "required": ["action"]}}},
    {"type": "function", "function": {
        "name": "checkpoint",
        "description": ("Undo snapshots: the engine snapshots a file "
                        "before your first write_file edit to it in a "
                        "run. action=list shows checkpoints, restore "
                        "(id) puts the old content back."),
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string", "enum": ["list", "restore"]},
            "id": {"type": "string"}},
            "required": ["action"]}}},
    {"type": "function", "function": {
        "name": "session_search",
        "description": ("Full-text search (SQLite FTS5) over saved "
                        "chat sessions. Use it to recall what was "
                        "decided or done in earlier sessions instead "
                        "of guessing."),
        "parameters": {"type": "object", "properties": {
            "query": {"type": "string"},
            "limit": {"type": "integer"}},
            "required": ["query"]}}},
    {"type": "function", "function": {
        "name": "process",
        "description": ("Background process registry for servers and "
                        "long jobs. action=start runs command detached "
                        "with a log file and records pid/port; starting "
                        "the same name or port while it is alive is "
                        "refused, so stop or reuse the old server "
                        "instead of stacking a second one. list, log, "
                        "stop, restart manage it by id or name. Use "
                        "this instead of nohup in terminal for serve."),
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string",
                       "enum": ["list", "start", "stop", "restart", "log"]},
            "id": {"type": "string"}, "name": {"type": "string"},
            "command": {"type": "string"}, "port": {"type": "integer"}},
            "required": ["action"]}}},
    {"type": "function", "function": {
        "name": "notify",
        "description": ("Send an Android notification to the user now, "
                        "for example when a background task finishes or "
                        "needs attention."),
        "parameters": {"type": "object", "properties": {
            "title": {"type": "string"}, "text": {"type": "string"}},
            "required": ["text"]}}},
]
