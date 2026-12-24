#!/usr/bin/env python3
"""Fire Engine: one Python process inside Ubuntu (engine.py core
plus the fire_engine package beside it).

Agent core pathways (chat loop, tools, approval, stop, sessions are driven
by the Android UI) with a provider gateway module in the same process:
provider routing, model listing, and fallback on rate limits, ported in
spirit from 9Router's gateway logic (MIT, decolua/9router) and the agent
loop shape of Hermes (MIT, Nous Research). No second gateway process and
no web dashboard. Standard library only, so install stays small.
"""
import hashlib
import ipaddress
import json
import os
import re
import shutil
import signal
import sqlite3
import subprocess
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse
from urllib.request import Request, urlopen

# Engine modules (0.4.3 split): pure/parameterized units live in the
# fire_engine package installed next to this file; engine.py keeps the
# stateful core (paths, config, token, runs, tools, HTTP handler) and
# re-exports the public names below for compatibility.
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from fire_engine.approval_crypto import (  # noqa: E402
    _A, _B, _G, _N, _P, _b64url_decode, _ec_add, _ec_mul,
    approval_decision_message, approval_message,
    approval_message_v2)
from fire_engine.approval_crypto import (  # noqa: E402
    verify_approval_signature as _verify_approval_signature)
from fire_engine.context import compress_messages  # noqa: E402
from fire_engine.memory_review import (  # noqa: E402
    _MEMORY_REVIEW_PROMPT, _REMEMBER_RE, _TRIVIAL_RE, _clean_memory_entry,
    _last_user_text, _parse_memory_review, memory_review_worth)
from fire_engine.permissions import (  # noqa: E402
    DANGEROUS, DANGEROUS_RE, SECRET_SETTING_WORDS, SETTING_ALIASES,
    SETTING_KEYS, _NETWORK_CMD_RE, _PIPE_SHELL_RE, _SCP_HOST_RE,
    _URL_HOST_RE, command_permission, domain_matches, extract_hosts,
    action_key, classify_command, content_hash, is_dangerous,
    network_domain_allowed, normalize_setting, sanitize_settings)
from fire_engine.plugin_catalog import (  # noqa: E402
    PLUGIN_CATALOG, _catalog_source, catalog_entry)
from fire_engine.providers import (model_capabilities,
                                    record_model_usage)  # noqa: E402
from fire_engine.providers import (  # noqa: E402
    PROVIDERS, GatewayError, list_model_options, list_models)
from fire_engine.providers import http_json as _http_json_impl  # noqa: E402
from fire_engine.redaction import _SECRET_PATTERNS, redact_log  # noqa: E402
from fire_engine.scheduling import (_parse_run_at, cron_next,
                                       schedule_next_run)  # noqa: E402
from fire_engine.stream_parser import _merge_tool_call  # noqa: E402
from fire_engine.tool_calls import (  # noqa: E402
    TOOL_NAME_ALIASES, TOOL_REQUIRED, _ACTION_RE, _CLAIM_RE,
    answer_claims_done, normalize_tool_call, parse_text_tool_calls,
    request_needs_tools)
from fire_engine.tools_schema import TOOLS  # noqa: E402
from fire_engine.vision import (  # noqa: E402
    image_attachment_paths, is_vision_model, prepare_messages)
from fire_engine.mcp import mcp_call, mcp_tool_schemas  # noqa: E402
from fire_engine.web import web_extract, web_search  # noqa: E402
from fire_engine.ui_validation import (  # noqa: E402
    ANDROID_UI_ACTIONS, ANDROID_UI_GLOBALS, _ui_coord,
    validate_android_ui)
from fire_engine.verification import (  # noqa: E402
    _CODE_EXTS, _FUNCTIONAL_VERIFY_RE, _MUTATING_RE, _REREAD_VERIFY_RE,
    _is_code_target, command_mutates, command_verification_kind)
from fire_engine.yaml_config import (  # noqa: E402
    _clamp_int, _deep_merge, _yaml_scalar, parse_simple_yaml)

VERSION = "0.5.22"
PORT = 20129
# The bridge token arrives on stdin from the Android app, never through
# the environment: the agent's own terminal runs in this same Ubuntu and
# could read /proc/<pid>/environ, take the token, and approve its own
# dangerous commands (audit 2026-12-23, critical 1). Approval decisions
# additionally require an ECDSA signature from a private key that lives
# in the Android Keystore and never enters Ubuntu at all; only the
# public key is passed here, through the environment, because leaking it
# is harmless.
TOKEN = ""
APPROVAL_PUBKEY = os.environ.get("SANDALWOOD_APPROVAL_PUBKEY", "")
WORKSPACE = os.environ.get("FIRE_AGENT_WORKSPACE",
    os.environ.get("SANDALWOOD_WORKSPACE", "/root/workspace"))
PHONE = "/root/phone"
# Fixed agent-facing paths the in-app agent asked for. The Android app
# writes config.yaml/config.json, release_notes.md, and the version file;
# the engine writes session records and the response cache. File tools
# may read these paths but never rewrite them (path_policy below).
FIRE_HOME = os.environ.get("FIRE_AGENT_HOME", "/root/.fire-agent")
CONFIG_PATH = os.environ.get("FIRE_AGENT_CONFIG", FIRE_HOME + "/config.yaml")
SESSION_DIR = os.environ.get("FIRE_AGENT_SESSION_DIR", FIRE_HOME + "/session")
PLUGINS_DIR = os.environ.get("FIRE_AGENT_PLUGINS_DIR", FIRE_HOME + "/plugins")
CACHE_PATH = os.environ.get("FIRE_AGENT_CACHE", FIRE_HOME + "/cache.json")
RELEASE_NOTES_PATH = FIRE_HOME + "/release_notes.md"
HEARTBEAT_PATH = FIRE_HOME + "/heartbeat.json"
APPROVAL_LOG_PATH = FIRE_HOME + "/approvals.log"
MEMORY_PATH = os.environ.get("FIRE_AGENT_MEMORY", FIRE_HOME + "/memory.json")
SCHEDULES_PATH = os.environ.get("FIRE_AGENT_SCHEDULES",
                                FIRE_HOME + "/schedules.json")
PHONE_STATUS_PATH = os.environ.get("FIRE_AGENT_PHONE_STATUS",
                                   FIRE_HOME + "/phone_status.json")
SKILLS_DIR = os.environ.get("FIRE_AGENT_SKILLS_DIR", FIRE_HOME + "/skills")
MEMORY_MD_PATH = os.environ.get("FIRE_AGENT_MEMORY_MD",
                                FIRE_HOME + "/MEMORY.md")
USER_MD_PATH = os.environ.get("FIRE_AGENT_USER_MD", FIRE_HOME + "/USER.md")
PROCESSES_PATH = os.environ.get("FIRE_AGENT_PROCESSES",
                                FIRE_HOME + "/processes.json")
PROCESS_LOG_DIR = os.environ.get("FIRE_AGENT_PROCESS_LOG_DIR",
                                 FIRE_HOME + "/process-logs")
TODO_PATH = os.environ.get("FIRE_AGENT_TODO", FIRE_HOME + "/todo.json")
CHECKPOINT_DIR = os.environ.get("FIRE_AGENT_CHECKPOINT_DIR",
                                FIRE_HOME + "/checkpoints")
VERSION_FILE = os.environ.get("FIRE_AGENT_VERSION_FILE", "/etc/fire_agent_version")
STARTED_AT = time.time()
# Fixed, agent-readable debug log. It lives outside the workspace so the
# file tools can read it but cannot rewrite it; the Android app shows the
# same file in Pengaturan > Log agent. Secrets are redacted before write.
LOG_PATH = os.environ.get("FIRE_AGENT_LOG",
    os.environ.get("SANDALWOOD_LOG", "/root/.fire-agent/agent.log"))
_LOG_LOCK = threading.Lock()
# Secret redaction: fire_engine.redaction.


def _append_log(path, event, detail=""):
    line = "%s %-18s %s" % (
        time.strftime("%Y-%m-%d %H:%M:%S"), str(event)[:18],
        redact_log(detail).replace("\n", " ")[:1000])
    with _LOG_LOCK:
        os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
        if os.path.exists(path) and os.path.getsize(path) > 512 * 1024:
            with open(path, "rb") as f:
                f.seek(-256 * 1024, os.SEEK_END)
                tail = f.read().split(b"\n", 1)[-1]
            with open(path, "wb") as f:
                f.write(tail)
        with open(path, "a", encoding="utf-8") as f:
            f.write(line.rstrip() + "\n")


def log_event(event, detail=""):
    """Append one bounded, redacted line to the agent-readable log."""
    try:
        _append_log(LOG_PATH, event, detail)
    except Exception:
        pass


def log_approval(detail):
    """Approval decisions get their own auditable, redacted log."""
    log_event("persetujuan", detail)
    try:
        _append_log(APPROVAL_LOG_PATH, "persetujuan", detail)
    except Exception:
        pass


# ---------------------------------------------------------------- config
# config.yaml is a small YAML subset (sections, key: value, dash lists,
# inline [a, b] lists) parsed with the standard library only. Precedence:
# FIRE_AGENT_* environment > config.yaml > defaults. Permission allow/deny
# lists and plugin hash allowlists are deliberately NOT read from this
# file: the agent shares this Ubuntu, so a file it can reach must never
# widen its own permissions. Those live in the Android app settings and
# arrive per chat request; changing them needs the signed approval card.
DEFAULT_CONFIG = {
    "mode": "chat",
    "working_directory": "/root/workspace",
    "timeouts": {"tool_seconds": 180, "approval_seconds": 600,
                 "provider_seconds": 120},
    "agent": {"max_steps": 24},
    "cache": {"enabled": True, "ttl_seconds": 300, "max_entries": 100},
    "plugins": {"enabled": True},
    "memory": {"auto_review": True},
}
_CONFIG_LOCK = threading.Lock()


# YAML parsing/clamps: fire_engine.yaml_config.


def _under(path, root):
    return path == root or path.startswith(root.rstrip("/") + "/")


def _valid_workdir(path):
    resolved = os.path.realpath(str(path or "/root/workspace"))
    if _under(resolved, "/root/workspace") \
            or _under(resolved, os.path.realpath(WORKSPACE)) \
            or _under(resolved, PHONE):
        return resolved
    return "/root/workspace"


def load_config(path=None, environ=None):
    """Effective config from file + FIRE_AGENT_* environment, clamped."""
    env = os.environ if environ is None else environ
    file_values = {}
    try:
        with open(path or CONFIG_PATH, encoding="utf-8") as f:
            file_values = parse_simple_yaml(f.read())
    except Exception:
        file_values = {}
    # Never let the file widen permissions or plugin trust (see above).
    file_values.pop("permissions", None)
    if isinstance(file_values.get("plugins"), dict):
        file_values["plugins"].pop("allow_hashes", None)
    config = _deep_merge(DEFAULT_CONFIG, file_values)
    # Flat aliases the generated config.yaml also carries for readability.
    for flat, section, key in (
            ("tool_timeout_seconds", "timeouts", "tool_seconds"),
            ("approval_timeout_seconds", "timeouts", "approval_seconds"),
            ("provider_timeout_seconds", "timeouts", "provider_seconds"),
            ("max_steps", "agent", "max_steps"),
            ("cache_enabled", "cache", "enabled"),
            ("cache_ttl_seconds", "cache", "ttl_seconds"),
            ("memory_auto_review", "memory", "auto_review")):
        if flat in file_values:
            config[section][key] = file_values[flat]
    env_map = {
        "FIRE_AGENT_MODE": ("mode", None),
        "FIRE_AGENT_WORKSPACE": ("working_directory", None),
        "FIRE_AGENT_WORKING_DIRECTORY": ("working_directory", None),
        "FIRE_AGENT_TOOL_TIMEOUT": ("timeouts", "tool_seconds"),
        "FIRE_AGENT_APPROVAL_TIMEOUT": ("timeouts", "approval_seconds"),
        "FIRE_AGENT_PROVIDER_TIMEOUT": ("timeouts", "provider_seconds"),
        "FIRE_AGENT_MAX_STEPS": ("agent", "max_steps"),
        "FIRE_AGENT_CACHE_ENABLED": ("cache", "enabled"),
        "FIRE_AGENT_CACHE_TTL": ("cache", "ttl_seconds"),
        "FIRE_AGENT_MEMORY_AUTO_REVIEW": ("memory", "auto_review"),
    }
    for name, (section, key) in env_map.items():
        if name in env and str(env[name]).strip() != "":
            value = _yaml_scalar(str(env[name]))
            if key is None:
                config[section] = value
            else:
                config[section][key] = value
    config["mode"] = config.get("mode") if config.get("mode") in (
        "chat", "background") else "chat"
    config["working_directory"] = _valid_workdir(
        config.get("working_directory"))
    config["timeouts"]["tool_seconds"] = _clamp_int(
        config["timeouts"].get("tool_seconds"), 180, 10, 3600)
    config["timeouts"]["approval_seconds"] = _clamp_int(
        config["timeouts"].get("approval_seconds"), 600, 30, 3600)
    config["timeouts"]["provider_seconds"] = _clamp_int(
        config["timeouts"].get("provider_seconds"), 120, 10, 600)
    config["agent"]["max_steps"] = _clamp_int(
        config["agent"].get("max_steps"), 24, 1, 100)
    config["cache"]["enabled"] = bool(config["cache"].get("enabled", True))
    config["cache"]["ttl_seconds"] = _clamp_int(
        config["cache"].get("ttl_seconds"), 3600, 0, 86400)
    config["cache"]["max_entries"] = _clamp_int(
        config["cache"].get("max_entries"), 100, 0, 500)
    config["plugins"]["enabled"] = bool(
        config["plugins"].get("enabled", True))
    if not isinstance(config.get("memory"), dict):
        config["memory"] = {}
    config["memory"]["auto_review"] = bool(
        config["memory"].get("auto_review", True))
    return config


CONFIG = load_config()


def reload_config(source="manual"):
    """Reload config.yaml without restarting (SIGUSR1 lands here)."""
    global CONFIG
    with _CONFIG_LOCK:
        CONFIG = load_config()
        current = CONFIG
    log_event("config", "dimuat ulang (%s): mode=%s timeout tool=%ss "
              "approval=%ss provider=%ss cache=%s" % (
                  source, current["mode"],
                  current["timeouts"]["tool_seconds"],
                  current["timeouts"]["approval_seconds"],
                  current["timeouts"]["provider_seconds"],
                  current["cache"]["enabled"]))
    return current


def _sigusr1(_signum, _frame):
    reload_config("SIGUSR1")



def verify_approval_signature(message, signature_b64, pubkey_b64=None):
    """Engine facade: default to the Keystore public key from the
    environment; the pure verifier lives in fire_engine.approval_crypto."""
    return _verify_approval_signature(
        message, signature_b64,
        APPROVAL_PUBKEY if pubkey_b64 is None else pubkey_b64)

# Provider registry: fire_engine.providers.

# Dangerous-command policy: fire_engine.permissions.


# File tools get a real path policy, not a regex (audit critical 2).
# Writes are free inside the workspace and phone storage; protected
# paths are refused outright, even with approval, because rewriting the
# engine or shell startup files is how the approval gate itself dies;
# writes anywhere else need the user's approval card. Reads follow the
# same shape, minus the phone/workspace distinction for /root.
PROTECTED_PREFIXES = (
    "/root/sandalwood", "/root/.hermes", "/root/.fire-agent",
    "/root/.ssh", "/root/.config/fish",
    "/etc", "/usr", "/bin", "/sbin", "/proc", "/sys", "/dev", "/boot",
)
PROTECTED_FILES = ("/root/.bashrc", "/root/.bash_profile", "/root/.profile")


def _resolved(path, workspace=None):
    # Relative paths belong to the run's workspace (the working
    # directory setting), not always the global default: a model
    # writing "catatan.txt" while the workspace is elsewhere must
    # find the file where list_files and terminal see it.
    if not path or not os.path.isabs(str(path)):
        path = os.path.join(workspace or WORKSPACE, str(path or ""))
    return os.path.realpath(path)


def _under(path, root):
    return path == root or path.startswith(root.rstrip("/") + "/")


AGENT_READABLE = (LOG_PATH, APPROVAL_LOG_PATH, CONFIG_PATH, FIRE_HOME + "/config.json",
                  RELEASE_NOTES_PATH, VERSION_FILE, HEARTBEAT_PATH,
                  CACHE_PATH, MEMORY_PATH, SCHEDULES_PATH, PHONE_STATUS_PATH,
                  MEMORY_MD_PATH, USER_MD_PATH, PROCESSES_PATH, TODO_PATH)


def path_policy(path, write, workspace=None):
    """Returns 'allow', 'approval', or 'deny' for a file tool path."""
    resolved = _resolved(path, workspace)
    if not write and (resolved in [_resolved(p) for p in AGENT_READABLE]
                      or _under(resolved, _resolved(SESSION_DIR))
                      or _under(resolved, _resolved(PLUGINS_DIR))
                      or _under(resolved, _resolved(SKILLS_DIR))):
        return "allow"
    if resolved in PROTECTED_FILES or any(
            _under(resolved, p) for p in PROTECTED_PREFIXES):
        return "deny"
    if _under(resolved, _resolved(workspace or WORKSPACE)) \
            or _under(resolved, _resolved(WORKSPACE)) \
            or _under(resolved, PHONE):
        return "allow"
    if not write and _under(resolved, "/root"):
        return "allow"
    return "approval"


def http_json(url, key, payload=None, timeout=None):
    """Gateway HTTP with the live config timeout. Kept as an engine
    facade so stream_completion and tests patching engine.http_json
    keep working after the module split."""
    if timeout is None:
        timeout = CONFIG["timeouts"]["provider_seconds"]
    return _http_json_impl(url, key, payload, timeout=timeout)


# ------------------------------------------------------- app settings
# The agent may read every app setting and change the writable ones, but
# secrets are never part of it: API keys stay encrypted in Android
# Keystore, the bridge token stays on stdin, and the approval private key
# never enters Ubuntu. A change needs the same signed approval card as a
# dangerous command; the Android app then applies and validates it.
# Settings/permission policy: fire_engine.permissions.


# ---------------------------------------------------------------- plugins
# Plugins are .py/.sh files in /root/.fire-agent/plugins. They are never
# imported into the engine process (that would hand them the bridge
# token); each runs as a subprocess with JSON on stdin/argv and a clean
# FIRE_AGENT_* environment. Running one needs the approval card unless
# the user allowlisted its exact SHA-256 in app settings, because the
# agent could otherwise write a plugin and call it to skip the gate.
def list_plugins():
    found = []
    try:
        names = sorted(os.listdir(PLUGINS_DIR))
    except Exception:
        return found
    for name in names:
        if not (name.endswith(".py") or name.endswith(".sh")):
            continue
        path = os.path.join(PLUGINS_DIR, name)
        if not os.path.isfile(path) or os.path.islink(path):
            continue
        stem = re.sub(r"[^A-Za-z0-9_]+", "_", name.rsplit(".", 1)[0]).strip("_")
        if not stem:
            continue
        try:
            with open(path, "rb") as f:
                digest = hashlib.sha256(f.read()).hexdigest()
            description = ""
            with open(path, encoding="utf-8", errors="replace") as f:
                for line in f:
                    text = line.strip().lstrip("#").strip()
                    if text and not text.startswith("!"):
                        description = text[:160]
                        break
        except Exception:
            continue
        found.append({"name": stem, "file": name, "path": path,
                      "sha256": digest, "description": description})
    return found


def plugin_tools(config):
    if not config.get("plugins", {}).get("enabled", True):
        return []
    tools = []
    for plugin in list_plugins():
        tools.append({"type": "function", "function": {
            "name": "plugin_" + plugin["name"],
            "description": ("Plugin %s (%s). %s Runs as a subprocess; "
                            "JSON input." % (plugin["name"], plugin["file"],
                                             plugin["description"])),
            "parameters": {"type": "object", "properties": {
                "input": {"type": "string",
                          "description": "JSON string passed to the plugin"}},
                "required": []}}})
    return tools


# ------------------------------------------------------- plugin catalog
# A curated, bundled repository: the only plugins installable in one
# tap / one tool call are the ones shipped inside this engine file,
# with their SHA-256 shown before approval. There is deliberately no
# "install arbitrary code from a URL" path: downloading code from the
# internet still goes through the terminal, where the dangerous-command
# approval card shows the exact command. Installing a catalog plugin
# does not allowlist it; running it still needs the approval card
# unless the user put its hash in pluginAllowHashes.
# Catalog data/entry: fire_engine.plugin_catalog.


def plugin_catalog_list():
    installed = {p["file"]: p for p in list_plugins()}
    out = []
    for name in sorted(PLUGIN_CATALOG):
        entry = catalog_entry(name)
        current = installed.get(entry["file"])
        out.append({
            "name": name, "file": entry["file"],
            "description": entry["description"],
            "sha256": entry["sha256"],
            "kind": "skill",
            "installed": True,
            "installedMatchesCatalog": bool(
                current and current["sha256"] == entry["sha256"]),
            "tool": "plugin_" + name,
        })
    return out


def install_catalog_plugin(name):
    """Write one bundled catalog plugin. Refuses to overwrite a
    different file with the same name, so a user's own plugin is
    never silently replaced by the catalog version."""
    entry = catalog_entry(name)
    if entry is None:
        return {"ok": False, "error": "Plugin katalog tidak dikenal: %s. "
                "Pilihan: %s" % (name, ", ".join(sorted(PLUGIN_CATALOG)))}
    os.makedirs(PLUGINS_DIR, exist_ok=True)
    path = os.path.join(PLUGINS_DIR, entry["file"])
    if os.path.islink(path):
        return {"ok": False, "error": "%s adalah tautan; tidak ditimpa."
                % entry["file"]}
    if os.path.exists(path):
        with open(path, encoding="utf-8", errors="replace") as f:
            if f.read() == entry["source"]:
                return {"ok": True, "alreadyInstalled": True,
                        "name": entry["name"], "file": entry["file"],
                        "sha256": entry["sha256"],
                        "tool": "plugin_" + entry["name"]}
        return {"ok": False, "error":
                "%s sudah ada dengan isi berbeda; tidak ditimpa. "
                "Hapus atau ganti namanya dulu bila memang mau versi "
                "katalog." % entry["file"]}
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(entry["source"])
    os.chmod(tmp, 0o755)
    os.replace(tmp, path)
    log_event("plugin", "katalog dipasang: %s (%s)" %
              (entry["name"], entry["file"]))
    return {"ok": True, "name": entry["name"], "file": entry["file"],
            "sha256": entry["sha256"], "tool": "plugin_" + entry["name"],
            "note": "Terpasang. Menjalankannya tetap meminta kartu "
                    "persetujuan kecuali hash-nya diizinkan pengguna."}


def remove_catalog_plugin(name):
    entry = catalog_entry(name)
    if entry is None:
        return {"ok": False, "error": "Plugin katalog tidak dikenal: %s"
                % name}
    path = os.path.join(PLUGINS_DIR, entry["file"])
    if not os.path.exists(path):
        return {"ok": True, "alreadyAbsent": True, "name": entry["name"],
                "file": entry["file"]}
    if os.path.islink(path) or not os.path.isfile(path):
        return {"ok": False, "error": "%s bukan file plugin biasa; "
                "tidak dihapus." % entry["file"]}
    with open(path, encoding="utf-8", errors="replace") as f:
        if f.read() != entry["source"]:
            return {"ok": False, "error":
                    "%s isinya bukan versi katalog; tidak dihapus dari "
                    "katalog supaya plugin buatan pengguna aman."
                    % entry["file"]}
    os.remove(path)
    log_event("plugin", "katalog dihapus: %s (%s)" %
              (entry["name"], entry["file"]))
    return {"ok": True, "name": entry["name"], "file": entry["file"]}


def run_plugin_catalog(args, run, emit):
    action = str(args.get("action", "list")).lower()
    if action == "list":
        return json.dumps({"catalog": plugin_catalog_list()},
                          ensure_ascii=False, indent=2)
    name = str(args.get("name", "")).strip().lower()
    entry = catalog_entry(name)
    if entry is None:
        return ("Plugin katalog tidak dikenal: %s. Pilihan: %s"
                % (name, ", ".join(sorted(PLUGIN_CATALOG))))
    if action in ("install", "remove"):
        verb = "Pasang" if action == "install" else "Hapus"
        emit({"type": "tool",
              "text": "%s plugin katalog %s" % (verb, name)})
        refusal = ask_approval(
            run, emit,
            "%s plugin katalog %s (%s, sha256 %s…). %s"
            % (verb, name, entry["file"], entry["sha256"][:12],
               entry["description"]))
        if refusal:
            return refusal
        result = (install_catalog_plugin(name) if action == "install"
                  else remove_catalog_plugin(name))
        return json.dumps(result, ensure_ascii=False, indent=2)
    return "Action plugin_catalog tidak dikenal: " + action


# ------------------------------------------------------------------ cache
_CACHE_LOCK = threading.Lock()


def _cache_key(routes, messages):
    material = json.dumps({
        "routes": [{"provider": r.get("provider"), "model": r.get("model")}
                   for r in routes],
        "messages": messages}, sort_keys=True, ensure_ascii=False)
    return hashlib.sha256(material.encode()).hexdigest()


_CACHE_STATE_RE = re.compile(
    r"\b(jam berapa|tanggal berapa|hari apa|sekarang jam|"
    r"baterai|battery|isi file|status|terbaru|hari ini|"
    r"what time|current|latest|today)\b", re.I)


def _cache_blocked(messages):
    for message in reversed(messages or []):
        if message.get("role") == "user":
            return bool(_CACHE_STATE_RE.search(
                str(message.get("content") or "")))
    return False


def cache_lookup(routes, messages, config):
    cache = config.get("cache", {})
    if not cache.get("enabled") or cache.get("ttl_seconds", 0) <= 0:
        return None
    if any(m.get("role") == "tool" for m in messages):
        return None
    if _cache_blocked(messages):
        return None
    key = _cache_key(routes, messages)
    with _CACHE_LOCK:
        try:
            with open(CACHE_PATH, encoding="utf-8") as f:
                entries = json.load(f)
        except Exception:
            return None
        entry = entries.get(key) if isinstance(entries, dict) else None
        if not entry:
            return None
        if time.time() - float(entry.get("time", 0)) > cache["ttl_seconds"]:
            return None
        return entry.get("text") or None


def cache_store(routes, messages, text, config):
    cache = config.get("cache", {})
    if not cache.get("enabled") or not text or cache.get("max_entries", 0) <= 0:
        return
    if any(m.get("role") == "tool" for m in messages):
        return
    if _cache_blocked(messages) or len(text) > 20000:
        return
    key = _cache_key(routes, messages)
    with _CACHE_LOCK:
        try:
            with open(CACHE_PATH, encoding="utf-8") as f:
                entries = json.load(f)
            if not isinstance(entries, dict):
                entries = {}
        except Exception:
            entries = {}
        entries[key] = {"time": time.time(),
                        "text": redact_log(text)[:20000]}
        newest = sorted(entries.items(),
                        key=lambda kv: kv[1].get("time", 0), reverse=True)
        entries = dict(newest[:cache["max_entries"]])
        try:
            os.makedirs(os.path.dirname(CACHE_PATH) or ".", exist_ok=True)
            tmp = CACHE_PATH + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(entries, f, ensure_ascii=False)
            os.replace(tmp, CACHE_PATH)
        except Exception as e:
            log_event("cache", "gagal menyimpan cache: %s" % e)


# ---------------------------------------------------------------- session
def _safe_session_id(session_id):
    clean = re.sub(r"[^A-Za-z0-9_.-]+", "_", str(session_id or ""))[:80]
    return clean.strip(".") or "tanpa-id"


def _redact_value(value):
    if isinstance(value, dict):
        return {k: _redact_value(v) for k, v in value.items()}
    if isinstance(value, list):
        return [_redact_value(v) for v in value]
    if isinstance(value, str):
        return redact_log(value)
    return value


def save_session(run, request, status, final_text=""):
    """Persist one run under /root/.fire-agent/session/<id>.json so the
    agent can verify and resume it; the app drawer remains the UI copy.
    Routes are stored without keys, events are redacted."""
    try:
        os.makedirs(SESSION_DIR, exist_ok=True)
        session_id = _safe_session_id(run.session_id or request.get("sessionId"))
        record = {
            "id": session_id,
            "requestId": run.request_id or request.get("requestId", ""),
            "status": status,
            "mode": run.config.get("mode", "chat"),
            "updatedAt": int(time.time()),
            "routes": [{"provider": r.get("provider"), "model": r.get("model")}
                       for r in request.get("routes") or []],
            "messages": _redact_value(sanitize_settings(
                list(request.get("messages") or []) + (
                    [{"role": "assistant",
                      "content": redact_log(final_text or "")[:20000]}]
                    if final_text else []))),
            "finalText": redact_log(final_text or "")[:20000],
            "events": [redact_log(e)[:500] for e in run.events[-50:]],
        }
        path = os.path.join(SESSION_DIR, session_id + ".json")
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(record, f, ensure_ascii=False, indent=2)
        os.replace(tmp, path)
        with open(os.path.join(SESSION_DIR, "current.json"), "w",
                  encoding="utf-8") as f:
            json.dump({"sessionId": session_id, "status": status,
                       "updatedAt": record["updatedAt"]}, f)
        return path
    except Exception as e:
        log_event("sesi", "gagal menyimpan sesi: %s" % e)
        return ""


def load_session(session_id):
    path = os.path.join(SESSION_DIR, _safe_session_id(session_id) + ".json")
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return None


def _atomic_write_text(path, text):
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    tmp = path + ".tmp." + uuid.uuid4().hex[:8]
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(text)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def _write_if_changed(path, text):
    try:
        with open(path, encoding="utf-8") as f:
            if f.read() == text:
                return True
    except Exception:
        pass
    try:
        os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            f.write(text)
        os.replace(tmp, path)
        return True
    except Exception as e:
        log_event("sinkron", "gagal menulis %s: %s" % (path, e))
        return False


def write_heartbeat(active_runs=0):
    """Verifiable pulse inside Ubuntu: the Android heartbeat monitor is
    invisible from here, so the engine leaves a timestamped file the
    agent can check instead of guessing from the process list."""
    payload = {
        "version": VERSION, "pid": os.getpid(),
        "uptimeSeconds": int(time.time() - STARTED_AT),
        "activeRuns": active_runs, "updatedAt": int(time.time()),
    }
    return _write_if_changed(
        HEARTBEAT_PATH, json.dumps(payload, ensure_ascii=False) + "\n")


def seed_builtin_skills():
    """Bundled catalog entries are skills, not manual plugins.

    Hermes pattern: skills are SKILL.md instructions the agent
    reads; system plugins load automatically. The old catalog was
    instruction scripts behind a manual install, so each entry is
    seeded as a built-in skill automatically, no user install.
    Contract for UI (Anggota 2): hide the manual plugin catalog;
    show these as built-in skills. plugin_catalog list now reports
    kind "skill", installed true.
    """
    for name in sorted(PLUGIN_CATALOG):
        entry = catalog_entry(name)
        folder = os.path.join(SKILLS_DIR, name)
        path = os.path.join(folder, "SKILL.md")
        if os.path.exists(path):
            continue
        try:
            os.makedirs(folder, exist_ok=True)
            body = ("---\nname: %s\ndescription: %s\n---\n\n"
                    "# %s\n\n%s\n\nJalankan resep bawaan ini lewat "
                    "terminal bila perlu, dengan persetujuan biasa.\n"
                    "```\n%s```\n" % (
                        name, entry["description"], name,
                        entry["description"], entry["source"]))
            _write_if_changed(path, body)
        except Exception as e:
            log_event("skill", "seed %s gagal: %s" % (name, e))


def ensure_agent_files():
    """Self-heal the agent-facing files from inside Ubuntu.

    The Android app is the primary writer (config from Pengaturan), but
    its sync used to fail silently and never retry while the engine
    stayed up, so verification found folders without files. The engine
    now guarantees the pieces it owns: folders, cache file, version
    file, heartbeat, and a session pointer. config.yaml/config.json
    are mirrored per chat from the settings snapshot (below)."""
    for folder in (FIRE_HOME, SESSION_DIR, PLUGINS_DIR, SKILLS_DIR,
                   PROCESS_LOG_DIR, CHECKPOINT_DIR):
        try:
            os.makedirs(folder, exist_ok=True)
        except Exception as e:
            log_event("sinkron", "gagal membuat %s: %s" % (folder, e))
    if not os.path.exists(CACHE_PATH):
        _write_if_changed(CACHE_PATH, "{}\n")
    if not os.path.exists(MEMORY_PATH):
        _write_if_changed(MEMORY_PATH, json.dumps(
            {"currentTask": "", "step": "", "notes": []}) + "\n")
    if not os.path.exists(SCHEDULES_PATH):
        _write_if_changed(SCHEDULES_PATH, "[]\n")
    if not os.path.exists(PHONE_STATUS_PATH):
        _write_if_changed(PHONE_STATUS_PATH, json.dumps(
            {"available": False,
             "note": "Aplikasi Android belum menulis status HP."}) + "\n")
    if not os.path.exists(PROCESSES_PATH):
        _write_if_changed(PROCESSES_PATH, "[]\n")
    if not os.path.exists(TODO_PATH):
        _write_if_changed(TODO_PATH, "[]\n")
    ensure_memory_files()
    seed_builtin_skills()
    _write_if_changed(VERSION_FILE,
                      "Fire Agent %s\nengine %s\n" % (VERSION, VERSION))
    if not os.path.exists(os.path.join(SESSION_DIR, "current.json")):
        _write_if_changed(
            os.path.join(SESSION_DIR, "current.json"),
            json.dumps({"sessionId": "", "status": "belum ada sesi",
                        "updatedAt": int(time.time())}) + "\n")
    write_heartbeat()


def _yaml_quoted(value):
    return '"' + str(value).replace("\\", "\\\\").replace('"', '\\"') + '"'


def build_config_yaml(settings, config):
    """Mirror of the Android AgentConfigYaml body, so a chat can repair
    a missing config.yaml even if the app-side sync failed. The
    generated-sha256 header format matches the app's, so its
    hand-edited-file detection keeps working either way."""
    settings = settings or {}

    def lines(name, values):
        items = [str(v).strip() for v in values or [] if str(v).strip()]
        if not items:
            return "  %s: []\n" % name
        return "  %s:\n" % name + "".join(
            "    - %s\n" % _yaml_quoted(i) for i in items)

    body = (
        "# Fire Agent config. Dibuat aplikasi dari Pengaturan.\n"
        "# Agent mengubah pengaturan lewat tool app_settings\n"
        "# (kartu persetujuan pengguna), bukan menulis file ini.\n"
        "# API key/token/password tidak pernah ada di file ini.\n"
        "version: %s\n" % _yaml_quoted(VERSION)
        + "mode: %s\n" % config.get("mode", "chat")
        + "working_directory: %s\n" % _yaml_quoted(
            settings.get("workingDirectory")
            or config.get("working_directory", "/root/workspace"))
        + "provider: %s\n" % _yaml_quoted(settings.get("provider", ""))
        + "model: %s\n" % _yaml_quoted(settings.get("model", ""))
        + "fallback_provider: %s\n" % _yaml_quoted(
            settings.get("fallbackProvider", ""))
        + "fallback_model: %s\n" % _yaml_quoted(
            settings.get("fallbackModel", ""))
        + "timeouts:\n"
        + "  tool_seconds: %s\n" % config["timeouts"]["tool_seconds"]
        + "  approval_seconds: %s\n" % config["timeouts"]["approval_seconds"]
        + "  provider_seconds: %s\n" % config["timeouts"]["provider_seconds"]
        + "agent:\n  max_steps: %s\n" % config["agent"]["max_steps"]
        + "cache:\n"
        + "  enabled: %s\n" % str(config["cache"]["enabled"]).lower()
        + "  ttl_seconds: %s\n" % config["cache"]["ttl_seconds"]
        + "  max_entries: %s\n" % config["cache"]["max_entries"]
        + "plugins:\n  enabled: true\n"
        + "memory:\n  auto_review: %s\n" % str(
            settings.get("autoMemory", config.get("memory", {}).get(
                "auto_review", True))).lower()
        + "permissions:\n"
        + lines("allow_commands", settings.get("allowCommands"))
        + lines("deny_commands", settings.get("denyCommands"))
        + lines("allowed_domains", settings.get("allowedDomains"))
        + "paths:\n"
        + '  workspace: "/root/workspace"\n'
        + '  phone: "/root/phone"\n'
        + '  config: "/root/.fire-agent/config.yaml"\n'
        + '  session_dir: "/root/.fire-agent/session"\n'
        + '  plugins_dir: "/root/.fire-agent/plugins"\n'
        + '  memory: "/root/.fire-agent/memory.json"\n'
        + '  schedules: "/root/.fire-agent/schedules.json"\n'
        + '  phone_status: "/root/.fire-agent/phone_status.json"\n'
        + '  skills_dir: "/root/.fire-agent/skills"\n'
        + '  memory_md: "/root/.fire-agent/MEMORY.md"\n'
        + '  user_md: "/root/.fire-agent/USER.md"\n'
        + '  processes: "/root/.fire-agent/processes.json"\n'
        + '  todo: "/root/.fire-agent/todo.json"\n'
        + '  checkpoints: "/root/.fire-agent/checkpoints"\n'
        + '  log: "/root/.fire-agent/agent.log"\n')
    digest = hashlib.sha256(body.encode()).hexdigest()
    return "# generated-sha256: %s\n" % digest + body


def sync_config_mirror(settings, config):
    """Write config.json + config.yaml from the chat settings snapshot
    when they are missing or stale. A hand-edited config.yaml (no valid
    generated header) is preserved, same rule as the Android sync."""
    if not settings:
        return
    clean = sanitize_settings(settings)
    _write_if_changed(FIRE_HOME + "/config.json",
                      json.dumps(clean, ensure_ascii=False, indent=2) + "\n")
    generated = build_config_yaml(clean, config)
    try:
        with open(CONFIG_PATH, encoding="utf-8") as f:
            existing = f.read()
    except Exception:
        existing = ""
    header = re.match(r"# generated-sha256: ([0-9a-f]{64})\n", existing)
    intact = bool(header) and hashlib.sha256(
        existing[header.end():].encode()).hexdigest() == header.group(1)
    if not existing.strip() or intact:
        _write_if_changed(CONFIG_PATH, generated)



# ------------------------------------------------- memory, schedules
# Working memory across sessions: current task, step, and notes the
# agent writes for itself. Injected into the system context of every
# chat (bounded), so a restart does not erase where work stood. The
# file lives in the protected .fire-agent folder; only this tool
# writes it, and secrets are redacted before storage.
_MEMORY_LOCK = threading.RLock()
_SCHEDULE_LOCK = threading.Lock()


def ensure_memory_files():
    """Create bounded MEMORY.md/USER.md (Hermes pattern) once,
    seeding MEMORY.md from the older memory.json so nothing is lost."""
    if not os.path.exists(MEMORY_MD_PATH):
        lines = ["# Memory", "", "Catatan agent lintas sesi.", ""]
        try:
            with open(MEMORY_PATH, encoding="utf-8") as f:
                old = json.load(f)
            if old.get("currentTask"):
                lines.append("- Tugas berjalan: " + str(old["currentTask"]))
            if old.get("step"):
                lines.append("- Sudah sampai: " + str(old["step"]))
            for note in (old.get("notes") or [])[-20:]:
                if isinstance(note, dict) and note.get("text"):
                    lines.append("- " + str(note["text"]))
        except Exception:
            pass
        _write_if_changed(MEMORY_MD_PATH,
                          redact_log(chr(10).join(lines))[:2200] + chr(10))
    if not os.path.exists(USER_MD_PATH):
        _write_if_changed(USER_MD_PATH,
                          "# User" + chr(10)*2 + "Preferensi pengguna yang dinyatakan." + chr(10))


def load_memory():
    try:
        with open(MEMORY_PATH, encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            data.setdefault("currentTask", "")
            data.setdefault("step", "")
            data.setdefault("notes", [])
            return data
    except Exception:
        pass
    return {"currentTask": "", "step": "", "notes": []}


def save_memory(memory):
    memory = dict(memory or {})
    memory["currentTask"] = redact_log(
        str(memory.get("currentTask", "")))[:500]
    memory["step"] = redact_log(str(memory.get("step", "")))[:500]
    notes = []
    for note in (memory.get("notes") or [])[-100:]:
        if isinstance(note, dict):
            text = redact_log(str(note.get("text", "")))[:500]
            if text:
                notes.append({"time": int(note.get("time") or time.time()),
                              "text": text})
    memory["notes"] = notes
    memory["updatedAt"] = int(time.time())
    with _MEMORY_LOCK:
        os.makedirs(os.path.dirname(MEMORY_PATH) or ".", exist_ok=True)
        tmp = MEMORY_PATH + ".tmp." + uuid.uuid4().hex[:8]
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(memory, f, ensure_ascii=False, indent=2)
        os.replace(tmp, MEMORY_PATH)
    return memory


def memory_context():
    memory = load_memory()
    parts = []
    if memory.get("currentTask"):
        parts.append("Tugas berjalan: " + memory["currentTask"])
    if memory.get("step"):
        parts.append("Sudah sampai: " + memory["step"])
    for note in (memory.get("notes") or [])[-20:]:
        parts.append("- " + str(note.get("text", "")))
    if not parts:
        return ""
    return ("\n\nMemory lintas sesi (ditulis agent sendiri lewat tool "
            "memory, perbarui bila berubah):\n" + "\n".join(parts))[:4000]


def run_memory(args):
    action = str(args.get("action", "get")).lower()
    if action in ("set_task", "add_note", "clear"):
        with _MEMORY_LOCK:
            return _run_memory_locked(args, action)
    return _run_memory_locked(args, action)


def _run_memory_locked(args, action):
    memory = load_memory()
    if action == "get":
        return json.dumps(memory, ensure_ascii=False, indent=2)
    if action == "set_task":
        memory["currentTask"] = str(args.get("task", ""))
        memory["step"] = str(args.get("step", memory.get("step", "")))
        save_memory(memory)
        return "Memory tugas tersimpan: %s (langkah: %s)" % (
            memory["currentTask"], memory["step"])
    if action == "add_note":
        text = str(args.get("note", "")).strip()
        if not text:
            return "Catatan kosong tidak disimpan."
        memory.setdefault("notes", []).append(
            {"time": int(time.time()), "text": text})
        saved = save_memory(memory)
        return "Catatan memory tersimpan (%d catatan)." % len(saved["notes"])
    if action == "clear":
        save_memory({"currentTask": "", "step": "", "notes": []})
        return "Memory dibersihkan."
    if action == "read_files":
        ensure_memory_files()
        return json.dumps({
            "memoryMd": _read_bounded(MEMORY_MD_PATH, MEMORY_MD_LIMIT),
            "userMd": _read_bounded(USER_MD_PATH, USER_MD_LIMIT),
            "limits": {"memoryMd": MEMORY_MD_LIMIT,
                       "userMd": USER_MD_LIMIT}},
            ensure_ascii=False, indent=2)
    if action == "append_memory":
        return _append_bounded(MEMORY_MD_PATH, args.get("note", ""),
                               MEMORY_MD_LIMIT, "# Memory\n")
    if action == "append_user":
        return _append_bounded(USER_MD_PATH, args.get("note", ""),
                               USER_MD_LIMIT, "# User\n")
    if action in ("replace_memory", "replace_user"):
        path = MEMORY_MD_PATH if action == "replace_memory" else USER_MD_PATH
        limit = MEMORY_MD_LIMIT if action == "replace_memory" \
            else USER_MD_LIMIT
        content = redact_log(str(args.get("content") or ""))[:limit]
        if not content.strip():
            return "Isi pengganti kosong tidak disimpan."
        ensure_memory_files()
        _write_if_changed(path, content.rstrip() + "\n")
        return "Tersimpan di %s (%d/%d karakter)." % (
            path, len(content), limit)
    return "Action memory tidak dikenal: " + action


def load_schedules():
    try:
        with open(SCHEDULES_PATH, encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, list):
            return [s for s in data if isinstance(s, dict)]
    except FileNotFoundError:
        return []
    except Exception:
        # Corrupt schedules must not be silently overwritten by the
        # next save: quarantine a copy first (audit A14).
        try:
            os.replace(SCHEDULES_PATH, SCHEDULES_PATH + ".bak")
        except Exception:
            pass
    return []


def save_schedules(schedules):
    with _SCHEDULE_LOCK:
        os.makedirs(os.path.dirname(SCHEDULES_PATH) or ".", exist_ok=True)
        tmp = SCHEDULES_PATH + ".tmp." + uuid.uuid4().hex[:8]
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(schedules, f, ensure_ascii=False, indent=2)
        os.replace(tmp, SCHEDULES_PATH)
    return schedules


# Next-run calculation: fire_engine.scheduling.


def run_schedule(args, run, emit):
    action = str(args.get("action", "list")).lower()
    schedules = load_schedules()
    if action == "list":
        return json.dumps({"schedules": schedules,
                           "note": "Jadwal dijalankan aplikasi Android "
                                   "saat waktunya tiba; hasil masuk "
                                   "sesi baru dan notifikasi."},
                          ensure_ascii=False, indent=2)
    if action == "create":
        title = str(args.get("title", "")).strip()[:120]
        prompt = str(args.get("prompt", "")).strip()[:4000]
        if not title or not prompt:
            return "Jadwal perlu title dan prompt."
        daily = str(args.get("dailyTime", "") or "").strip()
        interval = args.get("intervalMinutes")
        cron = str(args.get("cron", "") or "").strip()
        run_at_raw = args.get("runAt")
        run_at = (_parse_run_at(run_at_raw)
                  if run_at_raw not in (None, "") else None)
        if daily and not re.match(r"^([01]\d|2[0-3]):([0-5]\d)$", daily):
            return "dailyTime harus format HH:MM, contoh 08:00."
        if cron and (daily or interval not in (None, "")):
            return "Pakai cron saja, atau interval/dailyTime saja."
        if cron and cron_next(cron, time.time()) is None:
            return "cron tidak valid: 5 field, contoh '0 9 * * 1-5'."
        if len(schedules) >= 20:
            return "Maksimal 20 jadwal; hapus yang tidak dipakai dulu."
        if run_at is not None and run_at <= time.time():
            return ("runAt harus di masa depan "
                    "(ISO 8601 atau YYYY-MM-DD HH:MM).")
        if not cron and run_at is None:
            if not daily:
                try:
                    interval = int(interval)
                except Exception:
                    return ("Jadwal perlu intervalMinutes (5-10080), "
                            "dailyTime HH:MM, cron, atau runAt.")
                if not 5 <= interval <= 10080:
                    return "intervalMinutes harus 5-10080."
        retries = _clamp_int(args.get("retries"), 0, 0, 3)
        retry_delay = _clamp_int(args.get("retryDelaySeconds"), 300, 30, 3600)
        if cron:
            when = "cron " + cron
        elif run_at is not None:
            when = "satu kali " + time.strftime("%Y-%m-%d %H:%M",
                                               time.localtime(run_at))
        else:
            when = ("tiap hari %s" % daily) if daily else (
                "tiap %d menit" % interval)
        refusal = ask_approval(
            run, emit, "Buat jadwal %s: %s — %s"
            % (when, title, prompt[:200]))
        if refusal:
            return refusal
        schedule = {
            "id": uuid.uuid4().hex[:12], "title": title, "prompt": prompt,
            "intervalMinutes": None if (daily or cron or run_at) else interval,
            "dailyTime": daily or None, "cron": cron or None,
            "runAt": run_at, "retries": retries,
            "retryDelaySeconds": retry_delay, "enabled": True,
            "createdAt": int(time.time()), "lastRunAt": None}
        schedule["nextRunAt"] = schedule_next_run(schedule)
        schedules.append(schedule)
        save_schedules(schedules)
        log_event("jadwal", "dibuat %s %s" % (when, title))
        return json.dumps({"ok": True, "schedule": schedule},
                          ensure_ascii=False, indent=2)
    if action in ("delete", "enable", "disable"):
        schedule_id = str(args.get("id", ""))
        target = next((s for s in schedules
                       if s.get("id") == schedule_id), None)
        if target is None:
            return "Jadwal tidak ditemukan: " + schedule_id
        if action == "delete":
            save_schedules([s for s in schedules
                            if s.get("id") != schedule_id])
            return "Jadwal dihapus: " + str(target.get("title", ""))
        target["enabled"] = action == "enable"
        if target["enabled"]:
            target["nextRunAt"] = schedule_next_run(target)
        save_schedules(schedules)
        return "Jadwal %s: %s" % (
            "diaktifkan" if target["enabled"] else "dimatikan",
            target.get("title", ""))
    return "Action schedule tidak dikenal: " + action


def run_phone_status():
    try:
        with open(PHONE_STATUS_PATH, encoding="utf-8") as f:
            data = json.load(f)
    except Exception:
        return ("Status HP belum tersedia: aplikasi belum menulis "
                "phone_status.json. Jangan mengarang baterai/RAM.")
    return json.dumps(data, ensure_ascii=False, indent=2)


# --------------------------------------------------------- android UI
# Bridge to the Android accessibility service. The engine cannot see
# or touch the phone screen; the app can, but only after the user
# enables "Fire Agent UI" in Android accessibility settings, and every
# action except status still needs the signed approval card first.
# The approved request is handed to the app (SSE event plus a poll
# fallback for background runs); the app executes it and posts the
# result back with the bridge token, which nothing inside Ubuntu
# knows, so a result cannot be forged from the agent's terminal.
# Request validation: fire_engine.ui_validation. Pending registry stays here.
PENDING_ANDROID_UI = {}
_ANDROID_UI_LOCK = threading.Lock()


def pending_android_ui():
    with _ANDROID_UI_LOCK:
        return sorted(PENDING_ANDROID_UI.values(),
                      key=lambda r: r["since"])


def complete_android_ui(request_id, result):
    """Deliver the app's result to the waiting tool call. Only ids
    the engine itself issued (after approval) can complete."""
    with _ANDROID_UI_LOCK:
        slot = PENDING_ANDROID_UI.pop(str(request_id or ""), None)
    if slot is None:
        return False
    slot["_event_result"] = str(result or "")[:12000]
    slot["_event"].set()
    return True


def run_android_ui(args, run, emit):
    clean, approval_text, log_text = validate_android_ui(args)
    if clean is None:
        return approval_text
    action = clean["action"]
    emit({"type": "tool", "text": "Layar HP: " + action})
    if action != "status":
        refusal = ask_approval(run, emit, approval_text,
                               log_description=log_text)
        if refusal:
            return refusal
    request_id = uuid.uuid4().hex
    slot = {"id": request_id, "requestId": run.request_id,
            "action": action, "args": clean, "since": int(time.time()),
            "_event": threading.Event(), "_event_result": ""}
    run.android_ui[request_id] = [slot["_event"], slot]
    with _ANDROID_UI_LOCK:
        PENDING_ANDROID_UI[request_id] = slot
    emit({"type": "android_ui_request", "id": request_id,
          "action": action, "args": clean})
    log_event("layar-hp", "%s diminta ke aplikasi" % action)
    try:
        # The app executes on its side (screenshot is async there);
        # 90 seconds covers the optional 10-second switch-app delay.
        done = slot["_event"].wait(timeout=90)
    finally:
        with _ANDROID_UI_LOCK:
            PENDING_ANDROID_UI.pop(request_id, None)
        run.android_ui.pop(request_id, None)
    if run.stopped.is_set():
        return "Dihentikan pengguna."
    if not done:
        return ("Aplikasi tidak menjawab permintaan layar HP dalam 90 "
                "detik. Pastikan layanan aksesibilitas Fire Agent UI "
                "menyala di Pengaturan Android > Aksesibilitas, lalu "
                "coba android_ui action=status.")
    result = slot["_event_result"]
    log_event("layar-hp", "%s selesai: %s" % (action, result[:200]))
    return result or "Aplikasi selesai tanpa hasil tertulis."


def run_notify(args, emit):
    title = str(args.get("title", "Fire Agent")).strip()[:80] or "Fire Agent"
    text = str(args.get("text", "")).strip()[:500]
    if not text:
        return "Notifikasi perlu text."
    emit({"type": "notify", "title": title, "text": text})
    log_event("notifikasi", "%s: %s" % (title, text))
    return "Notifikasi dikirim ke aplikasi: %s — %s" % (title, text)


# ------------------------------------------- Hermes-pattern mechanisms
# Learned from Hermes Agent's internals (MIT, Nous Research) and adapted
# to one phone: verification is a mechanism in the engine, not only a
# prompt rule, and background processes live in a registry instead of
# the model's memory. The inside agent claimed a Laravel portfolio was
# done without writing files, then forgot a still-running serve; both
# failures are structural, so both fixes are structural.
# Classification: fire_engine.verification (ledger on Run below).


def record_edit(run, target, kind="file"):
    target = str(target or "").strip()[:300]
    if not target:
        return
    run.edited_targets[target] = {
        "time": int(time.time()), "kind": kind,
        "code": _is_code_target(target) or kind == "terminal",
        "reread": False}
    log_event("verifikasi", "edit tercatat, menunggu bukti: " + target)


def pending_verification(run):
    return sorted(run.edited_targets.keys())


def record_verification(run, evidence, ok=True, functional=False,
                        reread_path=""):
    """Fresh evidence clears the ledger. Re-reading proves a document;
    code also needs a functional check (test/build/curl marker), which
    is the exact gap the Laravel claim fell through."""
    if not ok or not run.edited_targets:
        return False
    if functional:
        cleared = pending_verification(run)
        run.edited_targets.clear()
        run.verification_evidence.append({
            "time": int(time.time()), "evidence": str(evidence)[:300],
            "cleared": cleared})
        log_event("verifikasi", "bukti diterima: " + str(evidence)[:200])
        return True
    if reread_path:
        resolved = _resolved(reread_path)
        for target in list(run.edited_targets):
            if _resolved(target) == resolved:
                if run.edited_targets[target].get("code"):
                    run.edited_targets[target]["reread"] = True
                    log_event("verifikasi",
                              "file kode dibaca ulang, masih perlu uji: "
                              + target)
                else:
                    del run.edited_targets[target]
                    run.verification_evidence.append({
                        "time": int(time.time()),
                        "evidence": "baca ulang " + target,
                        "cleared": [target]})
                return True
    return False




# Process registry: servers the agent starts detached are recorded with
# pid + process start-time + port + log path, so list/stop/restart do
# not depend on the model remembering, and a second serve on the same
# name/port is refused while the first is alive. The start-time check
# refuses to kill a recycled pid that is no longer our process.
_PROCESS_LOCK = threading.Lock()


def _pid_start_time(pid):
    try:
        with open("/proc/%d/stat" % int(pid), encoding="utf-8") as f:
            return f.read().rsplit(") ", 1)[-1].split()[19]
    except Exception:
        return ""


def load_processes():
    try:
        with open(PROCESSES_PATH, encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, list):
            return [p for p in data if isinstance(p, dict)]
    except Exception:
        pass
    return []


def save_processes(processes):
    with _PROCESS_LOCK:
        os.makedirs(os.path.dirname(PROCESSES_PATH) or ".", exist_ok=True)
        tmp = PROCESSES_PATH + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(processes[-50:], f, ensure_ascii=False, indent=2)
        os.replace(tmp, PROCESSES_PATH)
    return processes


def process_alive(entry):
    pid = int(entry.get("pid") or 0)
    if pid <= 0:
        return False
    try:
        os.kill(pid, 0)
        with open("/proc/%d/stat" % pid, encoding="utf-8") as f:
            state = f.read().rsplit(") ", 1)[-1].split()[0]
        if state == "Z":
            return False
    except Exception:
        return False
    recorded = str(entry.get("pidStartTime") or "")
    return not recorded or recorded == _pid_start_time(pid)


def refresh_processes():
    processes = load_processes()
    changed = False
    for entry in processes:
        alive = process_alive(entry)
        status = "jalan" if alive else "berhenti"
        if entry.get("status") != status:
            entry["status"] = status
            if not alive and not entry.get("stoppedAt"):
                entry["stoppedAt"] = int(time.time())
            changed = True
    if changed:
        save_processes(processes)
    return processes


def _process_port(command, explicit=None):
    if explicit:
        try:
            return int(explicit)
        except Exception:
            pass
    match = re.search(r"--port[= ](\d{2,5})", command or "") \
        or re.search(r"(?:127\.0\.0\.1|localhost|0\.0\.0\.0):(\d{2,5})",
                     command or "") \
        or re.search(r"\bPORT=(\d{2,5})\b", command or "")
    return int(match.group(1)) if match else None


def _stop_process_entry(entry):
    if not process_alive(entry):
        entry["status"] = "berhenti"
        return "sudah berhenti"
    pid = int(entry["pid"])
    recorded = str(entry.get("pidStartTime") or "")
    if recorded and recorded != _pid_start_time(pid):
        return "ditolak: pid sudah dipakai proses lain"
    try:
        os.killpg(os.getpgid(pid), signal.SIGTERM)
    except Exception:
        try:
            os.kill(pid, signal.SIGTERM)
        except Exception as e:
            return "gagal berhenti: %s" % e
    for _ in range(30):
        if not process_alive(entry):
            break
        time.sleep(0.1)
    if process_alive(entry):
        try:
            os.killpg(os.getpgid(pid), signal.SIGKILL)
        except Exception:
            pass
        time.sleep(0.2)
    entry["status"] = "berhenti" if not process_alive(entry) else "jalan"
    entry["stoppedAt"] = int(time.time())
    return "berhenti" if entry["status"] == "berhenti" else "masih jalan"


def run_process(args, run, emit):
    action = str(args.get("action", "list")).lower()
    processes = refresh_processes()
    if action == "list":
        return json.dumps(processes, ensure_ascii=False, indent=2)
    if action in ("stop", "restart", "log"):
        key = str(args.get("id") or args.get("name") or "").strip()
        entry = next((p for p in processes
                      if key in (p.get("id"), p.get("name"))), None)
        if entry is None:
            return "Proses tidak ditemukan di registry: " + key
        if action == "log":
            try:
                path = entry.get("logPath", "")
                size = os.path.getsize(path)
                with open(path, "rb") as f:
                    f.seek(max(0, size - 8000))
                    return f.read().decode(
                        "utf-8", "replace") or "(log kosong)"
            except Exception as e:
                return "Log tidak terbaca: %s" % e
        result = _stop_process_entry(entry)
        save_processes(processes)
        log_event("proses", "%s %s: %s" % (action, entry.get("name"), result))
        if action == "stop" or result.startswith("ditolak"):
            return "Proses %s (%s) %s." % (
                entry.get("name"), entry.get("pid"), result)
        args = dict(args, action="start", name=entry.get("name"),
                    command=entry.get("command"), port=entry.get("port"))
        action = "start"
        processes = refresh_processes()
    if action == "start":
        command = str(args.get("command") or "").strip()
        name = re.sub(r"[^A-Za-z0-9_.-]+", "-",
                      str(args.get("name") or "proses").strip())[:60] \
            or "proses"
        if not command:
            return "process start perlu command."
        port = _process_port(command, args.get("port"))
        for entry in processes:
            if entry.get("status") == "jalan" and (
                    entry.get("name") == name
                    or (port and entry.get("port") == port)):
                return ("Proses %s sudah jalan (pid %s, port %s, log %s). "
                        "Pakai ulang sesudah curl membuktikan isinya "
                        "sekarang, atau process action=stop dulu; jangan "
                        "start kedua di atasnya." % (
                            entry.get("name"), entry.get("pid"),
                            entry.get("port"), entry.get("logPath")))
        permission = command_permission(command, run.settings)
        strict = classify_command(command, run.workspace)
        if permission == "deny" or strict == "deny":
            return ("Perintah ini ditolak kebijakan ketat/daftar "
                    "larangan pengguna dan tidak dijalankan.")
        if (strict == "ask" or is_dangerous(command)) \
                and permission != "allow":
            refusal = ask_approval(run, emit, command)
            if refusal:
                return refusal
        os.makedirs(PROCESS_LOG_DIR, exist_ok=True)
        os.makedirs(run.workspace, exist_ok=True)
        entry_id = uuid.uuid4().hex[:12]
        log_path = os.path.join(PROCESS_LOG_DIR, name + ".log")
        try:
            if os.path.getsize(log_path) > 1048576:
                os.replace(log_path, log_path + ".1")
        except Exception:
            pass
        try:
            log_file = open(log_path, "ab")
            proc = subprocess.Popen(
                ["/bin/sh", "-lc", command], cwd=run.workspace,
                env=build_tool_env(run), stdin=subprocess.DEVNULL,
                stdout=log_file, stderr=subprocess.STDOUT,
                start_new_session=True)
            log_file.close()
            # Reap the child when it exits so a stopped server does
            # not linger as a zombie the registry thinks is alive.
            threading.Thread(target=proc.wait, daemon=True).start()
        except Exception as e:
            return "Gagal start proses: %s" % e
        entry = {
            "id": entry_id, "name": name, "command": redact_log(command),
            "pid": proc.pid, "pidStartTime": _pid_start_time(proc.pid),
            "port": port, "cwd": run.workspace, "logPath": log_path,
            "startedAt": int(time.time()), "status": "jalan"}
        processes.append(entry)
        save_processes(processes)
        record_edit(run, "proses:" + name, kind="terminal")
        emit({"type": "tool", "text": "Proses %s pid %s" % (name, proc.pid)})
        log_event("proses", "start %s pid=%s port=%s" % (name, proc.pid, port))
        url = (" Buka http://127.0.0.1:%d di browser HP sesudah curl "
               "membuktikan marker-nya." % port) if port else ""
        return ("Proses %s jalan detached (id %s, pid %s, log %s).%s "
                "Verifikasi sekarang dengan curl/cek log; berhenti lewat "
                "process action=stop name=%s." % (
                    name, entry_id, proc.pid, log_path, url, name))
    return "Action process tidak dikenal: " + action


# Skills as procedural memory, todo, checkpoints, session search, and
# context compression: the rest of the Hermes mapping that fits a
# phone. Skills are SKILL.md recipes the agent writes after complex
# work; memory is two small bounded files; both are frozen into the
# system context per session so prompt caching is not broken by every
# small change mid-conversation.
MEMORY_MD_LIMIT = 2200
USER_MD_LIMIT = 1375
_SKILL_LOCK = threading.Lock()
_TODO_LOCK = threading.Lock()
_FROZEN_CONTEXT = {}
_FROZEN_LOCK = threading.Lock()


def _read_bounded(path, limit):
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            return f.read()[:limit]
    except Exception:
        return ""


def _append_bounded(path, text, limit, header):
    text = redact_log(str(text or "").strip())[:1000]
    if not text:
        return "Teks kosong tidak disimpan."
    ensure_memory_files()
    current = _read_bounded(path, limit * 2) or header
    addition = "\n- " + text.replace("\n", " ") + "\n"
    combined = current.rstrip() + "\n" + addition
    trimmed = False
    while len(combined) > limit:
        lines = combined.splitlines(True)
        # Drop the oldest bullet, never the header.
        index = next((i for i, line in enumerate(lines)
                      if line.startswith("- ")), None)
        if index is None:
            return "Memory penuh dan tidak bisa dipadatkan otomatis."
        del lines[index]
        combined = "".join(lines)
        trimmed = True
    _write_if_changed(path, combined)
    return "Tersimpan di %s (%d/%d karakter%s)." % (
        path, len(combined), limit,
        ", catatan tertua dipadatkan" if trimmed else "")


def memory_files_context():
    ensure_memory_files()
    memory = _read_bounded(MEMORY_MD_PATH, MEMORY_MD_LIMIT).strip()
    user = _read_bounded(USER_MD_PATH, USER_MD_LIMIT).strip()
    parts = []
    if memory:
        parts.append("MEMORY.md:\n" + memory)
    if user:
        parts.append("USER.md:\n" + user)
    return ("\n\nMemory terbatas (beku untuk sesi ini; baca versi "
            "terbaru lewat tool memory action=read_files):\n"
            + "\n\n".join(parts)) if parts else ""


def _skill_slug(name):
    slug = re.sub(r"[^a-z0-9_.-]+", "-", str(name or "").strip().lower())
    return slug.strip(".-")[:64]


def _skill_meta_path(slug):
    return os.path.join(SKILLS_DIR, slug, ".meta.json")


def _load_skill_meta(slug):
    try:
        with open(_skill_meta_path(slug), encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _save_skill_meta(slug, meta):
    path = _skill_meta_path(slug)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(meta, f, ensure_ascii=False, indent=2)
    os.replace(tmp, path)


def list_skills():
    ensure_agent_files()
    skills = []
    try:
        names = sorted(os.listdir(SKILLS_DIR))
    except Exception:
        names = []
    for slug in names:
        if slug.startswith("."):
            continue
        path = os.path.join(SKILLS_DIR, slug, "SKILL.md")
        if not os.path.isfile(path):
            continue
        text = _read_bounded(path, 4000)
        description = ""
        match = re.search(r"^description:\s*(.+)$", text, re.M)
        if match:
            description = match.group(1).strip().strip("\"'")
        meta = _load_skill_meta(slug)
        last_used = int(meta.get("lastUsedAt") or os.path.getmtime(path))
        age_days = max(0, int((time.time() - last_used) // 86400))
        skills.append({
            "name": slug, "description": description, "path": path,
            "lastUsedAt": last_used, "ageDays": age_days,
            "stale": age_days >= 14,
            "source": meta.get("source"),
            "sha256": meta.get("sha256")})
    return skills


def skills_index_context():
    skills = list_skills()
    if not skills:
        return ""
    lines = ["- %s: %s (%s)" % (s["name"], s["description"] or "tanpa deskripsi",
                                s["path"]) for s in skills[:40]]
    return ("\n\nSkill prosedural tersimpan (indeks beku untuk sesi ini; "
            "baca SKILL.md lewat tool skill sebelum memakai resepnya):\n"
            + "\n".join(lines))[:3500]


def _normalize_skill_url(url):
    """GitHub blob URL -> raw URL; anything else returned unchanged."""
    url = str(url or "").strip()
    if "/blob/" not in url:
        return url
    prefix, rest = url.split("/blob/", 1)
    parts = prefix.rstrip("/").split("/")
    if (len(parts) >= 5 and parts[2] == "github.com"
            and parts[0] in ("https:", "http:")):
        # https://github.com/owner/repo -> raw.githubusercontent.com
        return "https://raw.githubusercontent.com/%s/%s/%s" % (
            parts[3], parts[4], rest)
    return prefix + "/raw/" + rest


def _skill_url_allowed(url):
    """Public https URLs, or loopback http only when explicitly testing."""
    parsed = urlparse(str(url or ""))
    if parsed.scheme not in ("https", "http"):
        return False
    host = (parsed.hostname or "").lower()
    if not host:
        return False
    if parsed.scheme == "http":
        if host in ("localhost", "127.0.0.1", "::1"):
            return os.environ.get("FIRE_AGENT_ALLOW_LOCAL_FETCH") == "1"
        return False
    if host == "metadata.google.internal":
        return False
    try:
        ip = ipaddress.ip_address(host.strip("[]"))
        return not (ip.is_private or ip.is_loopback or ip.is_link_local
                    or ip.is_reserved or ip.is_multicast)
    except ValueError:
        return True


def _fetch_skill_text(url, limit=200000, timeout=20):
    request = Request(url, headers={
        "User-Agent": "Fire-Agent/0.5",
        "Accept": "text/markdown, text/plain, */*"})
    with urlopen(request, timeout=timeout) as response:
        data = response.read(limit + 1)
    if len(data) > limit:
        return None
    return data.decode("utf-8", errors="replace")


def run_skill(args, run=None, emit=lambda e: None):
    action = str(args.get("action", "list")).lower()
    if action == "import":
        url = _normalize_skill_url(args.get("url"))
        if not _skill_url_allowed(url):
            return ("Impor skill butuh URL https (GitHub raw, atau situs "
                    "publik). Lokal/domain pribadi tidak diizinkan.")
        name = _skill_slug(args.get("name") or "")
        try:
            text = _fetch_skill_text(url)
        except Exception as exc:
            return "Gagal membuka URL: %s" % redact_log(str(exc))[:200]
        if text is None:
            return "Skill terlalu besar (maksimal 200 KB)."
        match = re.match(r"^---\r?\n(.*?)\r?\n---\r?\n?(.*)$", text, re.S)
        if not match:
            return ("Bukan SKILL.md: butuh frontmatter "
                    "--- name/description ---.")
        meta = {}
        for line in match.group(1).splitlines():
            if ":" in line:
                key, value = line.split(":", 1)
                meta[key.strip()] = value.strip().strip("\"'")
        slug = name or _skill_slug(meta.get("name"))
        description = meta.get("description", "")
        if not slug:
            return "SKILL.md perlu name."
        if not description:
            return "SKILL.md perlu description."
        body = match.group(2).strip()
        if not body:
            return "SKILL.md kosong."
        folder = os.path.join(SKILLS_DIR, slug)
        if os.path.exists(folder):
            return ("Skill sudah ada: %s. Pilih name lain atau arsipkan "
                    "dulu." % slug)
        refusal = ask_approval(
            run, emit, "Impor skill dari %s sebagai %s: %s\n\n%s"
            % (url, slug, description[:200], body[:400]))
        if refusal:
            return refusal
        with _SKILL_LOCK:
            os.makedirs(folder, exist_ok=True)
            body_md = ("---\nname: %s\ndescription: %s\n---\n\n%s\n"
                       % (slug, description, body))
            _write_if_changed(os.path.join(folder, "SKILL.md"), body_md)
            _save_skill_meta(slug, {
                "createdAt": int(time.time()),
                "lastUsedAt": 0,
                "source": url,
                "sha256": hashlib.sha256(text.encode("utf-8")).hexdigest()})
        return json.dumps({
            "imported": slug,
            "path": os.path.join(folder, "SKILL.md"),
            "source": url}, ensure_ascii=False)
    if action == "list":
        return json.dumps(list_skills(), ensure_ascii=False, indent=2)
    if action == "curator":
        archived, stale = [], []
        for skill in list_skills():
            if skill["ageDays"] >= 30:
                source = os.path.join(SKILLS_DIR, skill["name"])
                archive_dir = os.path.join(SKILLS_DIR, ".archive")
                os.makedirs(archive_dir, exist_ok=True)
                target = os.path.join(
                    archive_dir, "%s-%d" % (skill["name"], int(time.time())))
                shutil.move(source, target)
                archived.append(skill["name"])
            elif skill["stale"]:
                stale.append(skill["name"])
        return json.dumps({"archived": archived, "stale": stale},
                          ensure_ascii=False)
    slug = _skill_slug(args.get("name"))
    if not slug:
        return "Skill perlu name yang valid."
    folder = os.path.join(SKILLS_DIR, slug)
    path = os.path.join(folder, "SKILL.md")
    if action == "read":
        if not os.path.isfile(path):
            return "Skill tidak ditemukan: " + slug
        meta = _load_skill_meta(slug)
        meta["lastUsedAt"] = int(time.time())
        _save_skill_meta(slug, meta)
        return _read_bounded(path, 20000)
    if action == "write":
        description = redact_log(str(args.get("description") or ""))[:300]
        content = redact_log(str(args.get("content") or ""))[:20000]
        if not description or not content.strip():
            return "Skill write perlu description dan content."
        with _SKILL_LOCK:
            os.makedirs(folder, exist_ok=True)
            body = ("---\nname: %s\ndescription: %s\n---\n\n%s\n"
                    % (slug, description, content.strip()))
            _write_if_changed(path, body)
            meta = _load_skill_meta(slug)
            meta.setdefault("createdAt", int(time.time()))
            meta["lastUsedAt"] = int(time.time())
            _save_skill_meta(slug, meta)
        log_event("skill", "skill tersimpan: " + slug)
        return ("Skill %s tersimpan di %s. Indeksnya masuk konteks "
                "sesi berikutnya." % (slug, path))
    if action == "archive":
        if not os.path.isdir(folder):
            return "Skill tidak ditemukan: " + slug
        archive_dir = os.path.join(SKILLS_DIR, ".archive")
        os.makedirs(archive_dir, exist_ok=True)
        target = os.path.join(archive_dir,
                              "%s-%d" % (slug, int(time.time())))
        shutil.move(folder, target)
        return "Skill %s diarsipkan ke %s." % (slug, target)
    return "Action skill tidak dikenal: " + action


def load_todos():
    try:
        with open(TODO_PATH, encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, list):
            return [t for t in data if isinstance(t, dict)]
    except Exception:
        pass
    return []


def save_todos(todos):
    with _TODO_LOCK:
        os.makedirs(os.path.dirname(TODO_PATH) or ".", exist_ok=True)
        tmp = TODO_PATH + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(todos[-100:], f, ensure_ascii=False, indent=2)
        os.replace(tmp, TODO_PATH)
    return todos


def todo_context():
    open_items = [t for t in load_todos() if t.get("status") != "done"]
    if not open_items:
        return ""
    lines = ["- [%s] %s (%s)" % (t.get("status", "pending"),
                                 t.get("text", ""), t.get("id", ""))
             for t in open_items[:30]]
    return "\n\nTodo terbuka (beku untuk sesi ini):\n" + "\n".join(lines)


def run_todo(args):
    action = str(args.get("action", "list")).lower()
    todos = load_todos()
    if action == "list":
        return json.dumps(todos, ensure_ascii=False, indent=2)
    if action == "add":
        text = redact_log(str(args.get("text") or "").strip())[:500]
        if not text:
            return "Todo perlu text."
        item = {"id": uuid.uuid4().hex[:8], "text": text,
                "status": "pending", "createdAt": int(time.time()),
                "updatedAt": int(time.time())}
        todos.append(item)
        save_todos(todos)
        return "Todo tersimpan: %s (%s)" % (text, item["id"])
    if action == "clear":
        save_todos([])
        return "Todo dibersihkan."
    item_id = str(args.get("id") or "")
    item = next((t for t in todos if t.get("id") == item_id), None)
    if item is None:
        return "Todo tidak ditemukan: " + item_id
    if action == "delete":
        save_todos([t for t in todos if t.get("id") != item_id])
        return "Todo dihapus: " + item_id
    if action in ("update", "complete"):
        status = "done" if action == "complete" else str(
            args.get("status") or item.get("status", "pending")).lower()
        if status not in ("pending", "in_progress", "done"):
            return "Status todo harus pending, in_progress, atau done."
        item["status"] = status
        if args.get("text"):
            item["text"] = redact_log(str(args["text"]))[:500]
        item["updatedAt"] = int(time.time())
        save_todos(todos)
        return "Todo %s sekarang %s: %s" % (item_id, status, item["text"])
    return "Action todo tidak dikenal: " + action


def make_checkpoint(run, resolved):
    """Snapshot a file before the agent's first edit in this run, so a
    bad edit can be undone. Bounded: 1 MB per file, 50 checkpoints."""
    if resolved in run.checkpointed:
        return ""
    run.checkpointed.add(resolved)
    try:
        os.makedirs(CHECKPOINT_DIR, exist_ok=True)
        stamp = "%d-%s" % (int(time.time()),
                           hashlib.sha256(resolved.encode()).hexdigest()[:10])
        folder = os.path.join(CHECKPOINT_DIR, stamp)
        os.makedirs(folder, exist_ok=True)
        existed = os.path.isfile(resolved)
        if existed and os.path.getsize(resolved) <= 1024 * 1024:
            shutil.copyfile(resolved, os.path.join(folder, "file"))
        elif existed:
            existed = "too-large"
        meta = {"id": stamp, "path": resolved, "existed": existed,
                "time": int(time.time()), "sessionId": run.session_id}
        with open(os.path.join(folder, "meta.json"), "w",
                  encoding="utf-8") as f:
            json.dump(meta, f, ensure_ascii=False, indent=2)
        folders = sorted(
            (os.path.join(CHECKPOINT_DIR, name)
             for name in os.listdir(CHECKPOINT_DIR)
             if os.path.isdir(os.path.join(CHECKPOINT_DIR, name))),
            key=os.path.getmtime)
        for old in folders[:-50]:
            shutil.rmtree(old, ignore_errors=True)
        return stamp
    except Exception as e:
        log_event("checkpoint", "gagal membuat checkpoint %s: %s"
                  % (resolved, e))
        return ""


def list_checkpoints():
    checkpoints = []
    try:
        names = sorted(os.listdir(CHECKPOINT_DIR), reverse=True)
    except Exception:
        names = []
    for name in names[:50]:
        try:
            with open(os.path.join(CHECKPOINT_DIR, name, "meta.json"),
                      encoding="utf-8") as f:
                checkpoints.append(json.load(f))
        except Exception:
            continue
    return checkpoints


def run_checkpoint(args, run, emit):
    action = str(args.get("action", "list")).lower()
    if action == "list":
        return json.dumps(list_checkpoints(), ensure_ascii=False, indent=2)
    if action != "restore":
        return "Action checkpoint tidak dikenal: " + action
    checkpoint_id = re.sub(r"[^A-Za-z0-9_.-]+", "",
                           str(args.get("id") or ""))
    folder = os.path.join(CHECKPOINT_DIR, checkpoint_id)
    try:
        with open(os.path.join(folder, "meta.json"), encoding="utf-8") as f:
            meta = json.load(f)
    except Exception:
        return "Checkpoint tidak ditemukan: " + checkpoint_id
    path = str(meta.get("path") or "")
    policy = path_policy(path, write=True, workspace=run.workspace)
    if policy == "deny":
        return "Checkpoint menunjuk jalur terlindungi; restore ditolak."
    if policy == "approval":
        effect = ("menimpa file yang ada" if meta.get("existed") is True
                  else "menghapus file yang ada sekarang")
        refusal = ask_approval(
            run, emit,
            "Restore checkpoint %s ke %s: akan %s."
            % (checkpoint_id, path, effect),
            action_key_value="file-write:%s" % os.path.dirname(
                _resolved(path, run.workspace)))
        if refusal:
            return refusal
    try:
        if meta.get("existed") is True:
            os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
            _restore_tmp = path + ".tmp." + uuid.uuid4().hex[:8]
            shutil.copyfile(os.path.join(folder, "file"), _restore_tmp)
            os.replace(_restore_tmp, path)
        elif meta.get("existed") is False:
            if os.path.isfile(path):
                os.remove(path)
        else:
            return "Checkpoint file terlalu besar; tidak ada salinan."
    except Exception as e:
        return "Gagal restore checkpoint: %s" % e
    record_edit(run, path)
    return ("Checkpoint %s dipulihkan ke %s. Verifikasi isinya sebelum "
            "bilang selesai." % (checkpoint_id, path))


def _session_text(record):
    parts = []
    for message in record.get("messages") or []:
        if isinstance(message, dict):
            parts.append(str(message.get("content")
                             or message.get("text") or ""))
    parts.append(str(record.get("finalText") or ""))
    return "\n".join(parts)


def run_session_search(args):
    """Full-text search over saved sessions with SQLite FTS5, rebuilt
    from the session files on each search (bounded, no stale index)."""
    query = str(args.get("query") or "").strip()
    tokens = re.findall(r"[A-Za-z0-9_]+", query.lower())
    if not tokens:
        return "session_search perlu query."
    limit = _clamp_int(args.get("limit"), 10, 1, 30)
    records = []
    try:
        names = sorted(os.listdir(SESSION_DIR),
                       key=lambda n: os.path.getmtime(
                           os.path.join(SESSION_DIR, n)), reverse=True)
    except Exception:
        names = []
    for name in names[:200]:
        if not name.endswith(".json") or name == "current.json":
            continue
        try:
            with open(os.path.join(SESSION_DIR, name),
                      encoding="utf-8") as f:
                record = json.load(f)
        except Exception:
            continue
        records.append((str(record.get("id") or name[:-5]),
                        int(record.get("updatedAt") or 0),
                        _session_text(record)[:50000]))
    hits = []
    try:
        db = sqlite3.connect(":memory:")
        db.execute("CREATE VIRTUAL TABLE sessions USING fts5(id, body)")
        db.executemany("INSERT INTO sessions(id, body) VALUES (?, ?)",
                       [(sid, body) for sid, _t, body in records])
        match = " OR ".join('"%s"' % token for token in tokens[:10])
        rows = db.execute(
            "SELECT id, snippet(sessions, 1, '[', ']', '…', 24) "
            "FROM sessions WHERE sessions MATCH ? ORDER BY rank LIMIT ?",
            (match, limit)).fetchall()
        times = {sid: updated for sid, updated, _b in records}
        hits = [{"id": sid, "updatedAt": times.get(sid, 0),
                 "snippet": redact_log(snippet)[:600]}
                for sid, snippet in rows]
        db.close()
    except Exception:
        for sid, updated, body in records:
            low = body.lower()
            if any(token in low for token in tokens):
                index = min((low.find(t) for t in tokens if t in low),
                            default=0)
                hits.append({"id": sid, "updatedAt": updated,
                             "snippet": redact_log(
                                 body[max(0, index - 120):index + 240])})
            if len(hits) >= limit:
                break
    return json.dumps({"query": query, "hits": hits},
                      ensure_ascii=False, indent=2)


# Compression: fire_engine.context.


def frozen_system_context(session_id, system):
    """System prompt + memory + skills index + todo, frozen per
    session (Hermes prompt-cache rule). A changed app system prompt
    (new version) recomputes; small memory edits mid-session do not
    break the cache and are read back through their tools."""
    digest = hashlib.sha256((system or "").encode()).hexdigest()
    key = _safe_session_id(session_id) if session_id else ""
    if key:
        with _FROZEN_LOCK:
            cached = _FROZEN_CONTEXT.get(key)
            if cached and cached[0] == digest:
                return cached[1]
    content = ((system or "") + memory_context() + memory_files_context()
               + skills_index_context() + todo_context())
    if key:
        with _FROZEN_LOCK:
            _FROZEN_CONTEXT[key] = (digest, content)
            while len(_FROZEN_CONTEXT) > 20:
                _FROZEN_CONTEXT.pop(next(iter(_FROZEN_CONTEXT)))
    return content


# Tool schemas: fire_engine.tools_schema (gating in build_tools below).


def build_tools(config, settings=None):
    """Toolset gating (Hermes check_fn pattern): a tool the phone
    cannot currently serve is not sent to the model at all, saving
    tokens and false attempts. android_ui needs the accessibility
    service the user enables; plugins follow their config switch."""
    settings = settings or {}
    tools = []
    for tool in TOOLS:
        name = tool["function"]["name"]
        if name == "android_ui" and settings.get("androidUiEnabled") is not True:
            continue
        tools.append(tool)
    tools.extend(mcp_tool_schemas(settings or {}))
    return tools + plugin_tools(config)


class Run:
    """One chat run: stop flag plus approval waits, keyed by request id."""

    def __init__(self, approval_timeout=None, config=None, settings=None,
                 session_id="", request_id=""):
        self.stopped = threading.Event()
        self.config = config or CONFIG
        self.approval_timeout = approval_timeout if approval_timeout is not None \
            else self.config["timeouts"]["approval_seconds"]
        self.settings = settings or {}
        self.session_id = session_id
        self.request_id = request_id
        self.workspace = self.config.get("working_directory", WORKSPACE)
        self.events = []
        self.used_tools = False
        self.approvals = {}  # approval id -> [Event, decision]
        self.android_ui = {}  # request id -> [Event, result]
        self.process = None  # tool subprocess currently running, if any
        self.routes = []  # provider routes for a delegated subagent
        # Verification ledger (Hermes verification_stop pattern): edits
        # recorded here must gain fresh evidence before a final answer.
        self.edited_targets = {}
        self.verification_evidence = []
        self.verify_followups = 0
        self.checkpointed = set()

    def stop(self):
        """Stop means stop: flag the loop, wake approval waits, and kill
        the tool process group instead of letting it run to its timeout
        while the next run starts in the same workspace (audit high 5)."""
        self.stopped.set()
        for slot in list(self.approvals.values()):
            slot[0].set()
        for slot in list(self.android_ui.values()):
            slot[0].set()
        proc = self.process
        if proc is not None and proc.poll() is None:
            try:
                os.killpg(os.getpgid(proc.pid), signal.SIGTERM)
            except Exception:
                try:
                    proc.terminate()
                except Exception:
                    pass

    def begin_approval(self, approval_id, description="",
                       action_key_value="", expires_at=0):
        self.approvals[approval_id] = [threading.Event(), False, "once"]
        # Registry the app can poll (POST /approvals): the approval
        # dialog must not depend on one SSE event reaching the UI.
        # On the phone the card was reported missing while the run
        # waited, with no way to tell whether the event was lost,
        # the app was still on the old version, or the tool was
        # never called. Polling closes the lost-event hole.
        with _PENDING_LOCK:
            PENDING_APPROVALS[approval_id] = {
                "requestId": self.request_id, "id": approval_id,
                "command": description, "since": int(time.time()),
                "actionKey": action_key_value,
                "contentHash": content_hash(description),
                "expiresAt": int(expires_at or 0),
                "scopes": ["once", "always", "session_total"]}

    def wait_approval(self, approval_id):
        """Returns (approved, timed_out). Unknown ids count as timed out."""
        slot = self.approvals.get(approval_id)
        if slot is None:
            return False, True
        decided = slot[0].wait(timeout=self.approval_timeout)
        self.approvals.pop(approval_id, None)
        with _PENDING_LOCK:
            PENDING_APPROVALS.pop(approval_id, None)
        if not decided:
            return False, True
        return slot[1], False

    def decide(self, approval_id, approved, scope="once", reason=""):
        slot = self.approvals.get(approval_id)
        if slot:
            slot[1] = bool(approved)
            slot[2] = scope if scope in (
                "once", "always", "session_total") else "once"
            self._last_approval_scope = slot[2]
            self._last_approval_reason = str(reason or "").strip()[:2000]
            # Leave the pending registry at once, so an app poll in
            # the gap before wait_approval wakes cannot resurrect a
            # dialog the user just answered.
            with _PENDING_LOCK:
                PENDING_APPROVALS.pop(approval_id, None)
            slot[0].set()
            return True
        return False


RUNS = {}
BACKGROUND = {}
# session_total grants live only in engine memory, keyed by chat
# session id: they end when the session changes or the engine
# restarts, never persist to settings.
SESSION_TOTAL_GRANTS = set()
PENDING_APPROVALS = {}
_PENDING_LOCK = threading.Lock()


def pending_approvals():
    with _PENDING_LOCK:
        return sorted(PENDING_APPROVALS.values(),
                      key=lambda p: p["since"])


# Fragment merging: fire_engine.stream_parser.


def _compact_tools(tools, messages):
    """Shrink tool schemas when the request is large.

    Phone evidence: Groq 413, request 11527 tokens over a 7000 TPM
    limit. Tool descriptions dominate; trimming them to the first
    sentence keeps names/parameters intact for small-limit models.
    """
    import copy as _copy
    size = len(json.dumps(messages, ensure_ascii=False, default=str))
    size += len(json.dumps(tools, ensure_ascii=False, default=str))
    if size <= 24000:
        return tools
    compact = _copy.deepcopy(tools)
    for tool in compact:
        fn = tool.get("function") or {}
        desc = fn.get("description") or ""
        if len(desc) > 120:
            fn["description"] = desc[:120].rsplit(" ", 1)[0]
        for prop in ((fn.get("parameters") or {}).get("properties")
                     or {}).values():
            if isinstance(prop, dict) and len(
                    prop.get("description") or "") > 60:
                prop["description"] = prop["description"][:60]
    return compact


def stream_completion(route, messages, emit, tools=None, tool_choice=None):
    """One provider call, streaming. Returns (text, tool_calls)."""
    provider, model, key = route["provider"], route["model"], route.get("key", "")
    info = PROVIDERS.get(provider)
    if not info or not info["base"]:
        raise GatewayError(
            "Antigravity memakai login akun Google lewat Terminal (agy); "
            "gateway belum bisa memakai tokennya. Pilih Groq, OpenRouter, atau OpenCode.")
    caps = model_capabilities(provider, model)
    send_tools = tools if tools is not None else TOOLS
    prepared = prepare_messages(messages, provider, model)
    if not caps["tools"]:
        # Chat-only model: never send tool definitions (Groq
        # qwen3.8-27b answered 400 tool calling not supported).
        # Chat keeps working and the limit is stated honestly.
        send_tools = []
        prepared = prepared + [{"role": "system", "content":
            "Model ini tidak mendukung tool. Jawab sebagai obrolan "
            "saja, jujur bahwa kamu tidak bisa menjalankan perintah "
            "atau mengubah file dengan model ini, dan sarankan model "
            "berdukungan tool untuk tugas itu."}]
    payload = {"model": model, "messages": prepared, "stream": True}
    if send_tools:
        payload["tools"] = _compact_tools(send_tools, prepared)
    if tool_choice and send_tools:
        payload["tool_choice"] = tool_choice
    text_parts = []
    tool_calls = {}
    finish_reason = ""
    plain_body = []
    try:
        response = http_json(info["base"] + "/chat/completions",
                             key, payload)
    except GatewayError as e:
        if e.status in (413, 429):
            record_model_usage(provider, model, limited=True)
        raise
    with response as r:
        record_model_usage(provider, model,
                           getattr(r, "headers", None))
        for raw in r:
            line = raw.decode("utf-8", "replace").strip()
            if not line:
                continue
            if not line.startswith("data:"):
                # Some providers answer plain JSON despite stream=true;
                # keep it instead of discarding the whole answer.
                plain_body.append(line)
                continue
            data = line[5:].strip()
            if data == "[DONE]":
                break
            try:
                chunk = json.loads(data)
            except ValueError:
                continue
            choices = chunk.get("choices") or []
            if not choices:
                continue
            choice = choices[0] or {}
            if choice.get("finish_reason"):
                finish_reason = str(choice["finish_reason"])
            for part in (choice.get("delta") or {},
                         choice.get("message") or {}):
                if not isinstance(part, dict):
                    continue
                content = part.get("content")
                if isinstance(content, list):
                    content = "".join(
                        str(c.get("text", "")) for c in content
                        if isinstance(c, dict))
                if content and not text_parts:
                    text_parts.append(str(content))
                    emit({"type": "delta", "text": str(content)})
                elif content and part is (choice.get("delta") or {}):
                    text_parts.append(str(content))
                    emit({"type": "delta", "text": str(content)})
                for i, tc in enumerate(part.get("tool_calls") or []):
                    _merge_tool_call(tool_calls, tc, i)
                if isinstance(part.get("function_call"), dict):
                    _merge_tool_call(
                        tool_calls,
                        {"function": part["function_call"]}, 0)
    if plain_body and not text_parts and not tool_calls:
        try:
            chunk = json.loads("".join(plain_body))
            choice = (chunk.get("choices") or [{}])[0] or {}
            message = choice.get("message") or choice.get("delta") or {}
            if message.get("content"):
                text_parts.append(str(message["content"]))
                emit({"type": "delta", "text": str(message["content"])})
            for i, tc in enumerate(message.get("tool_calls") or []):
                _merge_tool_call(tool_calls, tc, i)
            if isinstance(message.get("function_call"), dict):
                _merge_tool_call(tool_calls,
                                 {"function": message["function_call"]}, 0)
            finish_reason = str(choice.get("finish_reason") or finish_reason)
        except ValueError:
            pass
    calls = [tool_calls[k] for k in sorted(tool_calls) if tool_calls[k]["name"]]
    # Diagnosis on the phone: agent.log must show whether the model
    # actually emitted tool calls or only narrated.
    log_event("provider", "%s/%s finish=%s tool_calls=%d teks=%d%s" % (
        provider, model, finish_reason or "-", len(calls),
        len("".join(text_parts)),
        " tool_choice=" + tool_choice if tool_choice else ""))
    return "".join(text_parts), calls


def gateway_chat(routes, messages, emit, transport=stream_completion,
                 tools=None, tool_choice=None):
    """Try routes in order; fall back on rate limit / server / network errors.

    Fallback only before the first delta: once partial text has reached
    the user, a fallback route restarting from zero would glue a second
    answer onto the first (audit high 6)."""
    last = None
    for i, route in enumerate(routes):
        emitted = []

        def tracking_emit(event, emitted=emitted):
            if event.get("type") == "delta" and event.get("text"):
                emitted.append(event["text"])
            emit(event)

        try:
            # Older/test transports take fewer arguments; decide by
            # signature up front so their errors still flow through
            # the fallback logic below instead of bypassing it.
            import inspect
            arity = len(inspect.signature(transport).parameters)
            if arity >= 5:
                result = transport(route, messages, tracking_emit,
                                   tools, tool_choice)
            elif arity == 4:
                result = transport(route, messages, tracking_emit,
                                   tools)
            else:
                result = transport(route, messages, tracking_emit)
            if route.get("auto"):
                old = _auto_lock()
                _save_auto_lock(route["provider"], route["model"])
                if old.get("model") != route["model"]:
                    emit({"type": "note", "text":
                          "Model terkunci: %s" % route["model"]})
            return result
        except GatewayError as e:
            last = e
            retryable = e.status in (0, 400, 401, 402, 403, 404, 408, 413, 429) or e.status >= 500
            if e.status == 413 and not emitted:
                # Request too large for the model limit: retry once
                # on the same route with compressed messages and
                # compact tool schemas; then a clear message.
                smaller = compress_messages(messages, max_chars=16000)
                try:
                    import inspect as _ins
                    if len(_ins.signature(transport).parameters) >= 5:
                        result = transport(route, smaller, tracking_emit,
                                           tools, None)
                    else:
                        result = transport(route, smaller, tracking_emit)
                    if route.get("auto"):
                        old = _auto_lock()
                        _save_auto_lock(route["provider"],
                                        route["model"])
                        if old.get("model") != route["model"]:
                            emit({"type": "note", "text":
                                  "Model terkunci: %s"
                                  % route["model"]})
                    return result
                except GatewayError as e2:
                    if e2.status == 413:
                        raise GatewayError(
                            "Permintaan masih melebihi batas token "
                            "model ini sesudah diringkas. Pilih model "
                            "berbatas lebih besar atau mulai obrolan "
                            "baru yang lebih pendek.", 413)
                    raise
            if emitted:
                raise GatewayError(
                    "Provider gagal di tengah jawaban (%s). Jawaban sebagian "
                    "di atas tidak diulang dari cadangan supaya tidak dobel; "
                    "kirim ulang pesan untuk mencoba lagi." % e, e.status)
            if not retryable or i == len(routes) - 1:
                raise
            nxt = routes[i + 1]
            emit({"type": "note", "text":
                  f"{PROVIDERS[route['provider']]['label']} gagal ({e}). "
                  f"Pindah ke cadangan {PROVIDERS[nxt['provider']]['label']} · {nxt['model']}."})
            emit({"type": "note", "text":
                  "Model aktif: %s" % nxt["model"]})
    raise last or GatewayError("Tidak ada rute provider.")


def ask_approval(run, emit, description, log_description=None,
                 action_key_value=None):
    """Approval card round-trip with the 3-tier permission model.

    Contract with the UI (Anggota 2 card):
    - Event/pending entry: {type:"approval", id, command (full,
      never truncated), actionKey, contentHash, expiresAt,
      scopes:["once","always","session_total"]}.
    - Decision POST /approve: {requestId, approvalId, approved,
      scope, contentHash, expiresAt, signature} where signature is
      the Keystore signature over approval_message_v2(...).
    - "once" approves only this action. "always" remembers the
      actionKey permanently in settings permissionGrants (sent to
      the app as a settings_change). "session_total" allows every
      later action without a card for this chat session only; it
      lives in engine memory keyed by session id and ends when the
      session changes or the engine restarts.
    - "Same action" is the actionKey (see permissions.action_key).
    Returns None when approved, else refusal text for the model."""
    key = action_key_value or action_key(description)
    grants = (run.settings or {}).get("permissionGrants") or []
    if key in grants or (run.session_id
                         and run.session_id in SESSION_TOTAL_GRANTS):
        log_approval("diizinkan izin tersimpan: " + key)
        return None
    approval_id = uuid.uuid4().hex
    expires_at = int(time.time()) + int(run.approval_timeout or 120)
    log_approval("diminta: " + (log_description or description))
    run.begin_approval(approval_id, description, key, expires_at)
    emit({"type": "approval", "id": approval_id, "command": description,
          "actionKey": key, "contentHash": content_hash(description),
          "expiresAt": expires_at,
          "scopes": ["once", "always", "session_total"]})
    approved, timed_out = run.wait_approval(approval_id)
    scope = "once"
    # wait_approval popped the slot; scope was stashed by decide().
    scope = getattr(run, "_last_approval_scope", "once")
    if approved and not run.stopped.is_set():
        if scope == "always" and key not in grants:
            emit({"type": "settings_change", "key": "permissionGrants",
                  "value": list(grants) + [key]})
            run.settings = dict(run.settings or {})
            run.settings["permissionGrants"] = list(grants) + [key]
        elif scope == "session_total" and run.session_id:
            SESSION_TOTAL_GRANTS.add(run.session_id)
        log_approval("disetujui pengguna (%s)" % scope)
        emit({"type": "note", "text": "Disetujui pengguna."})
        return None
    if timed_out and not run.stopped.is_set():
        log_approval("waktu habis; tidak dijalankan")
        emit({"type": "note",
              "text": "Waktu persetujuan habis; tidak dijalankan."})
        return ("Waktu persetujuan habis; tidak dijalankan. "
                "Tanyakan pengguna lagi bila ini masih perlu.")
    reason = getattr(run, "_last_approval_reason", "")
    log_approval("ditolak atau dihentikan")
    if reason:
        return ("Pengguna menolak dengan alasan: %s. Jangan jalankan "
                "tindakan itu; sesuaikan rencana dengan alasan "
                "pengguna dan jelaskan pilihan lain." % reason)
    return "Pengguna menolak. Jangan jalankan; jelaskan pilihan lain."


_TOOL_ENV_ALLOW = (
    "PATH", "HOME", "USER", "LOGNAME", "SHELL", "LANG", "LC_ALL",
    "TERM", "TZ", "TMPDIR", "PWD", "ANDROID_ROOT", "ANDROID_DATA",
    "EXTERNAL_STORAGE", "JAVA_HOME", "PYTHONPATH", "NODE_PATH",
    "SSL_CERT_FILE", "SSL_CERT_DIR", "REQUESTS_CA_BUNDLE",
    "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY",
    "http_proxy", "https_proxy", "no_proxy")


def build_tool_env(run, env_extra=None):
    # Allowlist, not denylist (audit A27): only named, non-secret
    # variables ride into tool/plugin processes.
    env = {k: os.environ[k] for k in _TOOL_ENV_ALLOW
           if k in os.environ}
    env.update({
        "FIRE_AGENT_MODE": run.config.get("mode", "chat"),
        "FIRE_AGENT_HOME": FIRE_HOME,
        "FIRE_AGENT_WORKSPACE": run.workspace,
        "FIRE_AGENT_WORKING_DIRECTORY": run.workspace,
        "FIRE_AGENT_CONFIG": CONFIG_PATH,
        "FIRE_AGENT_SESSION_DIR": SESSION_DIR,
        "FIRE_AGENT_PLUGINS_DIR": PLUGINS_DIR,
        "FIRE_AGENT_SKILLS_DIR": SKILLS_DIR,
        "FIRE_AGENT_MEMORY_MD": MEMORY_MD_PATH,
        "FIRE_AGENT_USER_MD": USER_MD_PATH,
        "FIRE_AGENT_PROCESSES": PROCESSES_PATH,
        "FIRE_AGENT_TODO": TODO_PATH,
        "FIRE_AGENT_CACHE": CACHE_PATH,
        "FIRE_AGENT_LOG": LOG_PATH,
        "FIRE_AGENT_VERSION": VERSION,
        "FIRE_AGENT_VERSION_FILE": VERSION_FILE,
        "FIRE_AGENT_TOOL_TIMEOUT":
            str(run.config["timeouts"]["tool_seconds"]),
        "FIRE_AGENT_APPROVAL_TIMEOUT":
            str(run.config["timeouts"]["approval_seconds"]),
        "FIRE_AGENT_PROVIDER_TIMEOUT":
            str(run.config["timeouts"]["provider_seconds"]),
        "FIRE_AGENT_MAX_STEPS": str(run.config["agent"]["max_steps"]),
        "FIRE_AGENT_CACHE_ENABLED":
            str(run.config["cache"]["enabled"]).lower(),
        "FIRE_AGENT_CACHE_TTL":
            str(run.config["cache"]["ttl_seconds"]),
        "FIRE_AGENT_MEMORY": MEMORY_PATH,
        "FIRE_AGENT_SCHEDULES": SCHEDULES_PATH,
        "FIRE_AGENT_PHONE_STATUS": PHONE_STATUS_PATH,
        "FIRE_AGENT_ALLOWED_DOMAINS": ",".join(
            str(d) for d in
            (run.settings or {}).get("allowedDomains") or []),
    })
    if env_extra:
        for name, value in env_extra.items():
            if name.startswith("FIRE_AGENT_"):
                env[name] = value
    return env


def run_subprocess_result(argv, run, input_text=None, env_extra=None):
    """Returns (text, returncode). The verification ledger needs the
    real exit code: a test command that printed nicely but failed is
    not evidence."""
    proc = None
    timeout = run.config["timeouts"]["tool_seconds"]
    try:
        os.makedirs(run.workspace, exist_ok=True)
        if run.stopped.is_set():
            return "Dihentikan pengguna.", None
        proc = subprocess.Popen(
            argv, cwd=run.workspace, env=build_tool_env(run, env_extra),
            stdin=(subprocess.PIPE if input_text is not None
                   else subprocess.DEVNULL),
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, start_new_session=True)
        run.process = proc
        try:
            out, _ = proc.communicate(input=input_text, timeout=timeout)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
            except Exception:
                proc.kill()
            try:
                proc.communicate(timeout=5)
            except Exception:
                for stream in (proc.stdout, proc.stdin):
                    try:
                        if stream:
                            stream.close()
                    except Exception:
                        pass
            return ("Perintah melewati batas %d detik dan dihentikan."
                    % timeout, None)
        if run.stopped.is_set():
            return "Dihentikan pengguna.", proc.returncode
        body = ((out or "").strip())[-7800:]
        return ((body + "\n" if body else "")
                + "[kode keluar: %s]" % proc.returncode,
                proc.returncode)
    except Exception as e:
        return f"Gagal menjalankan: {e}", None
    finally:
        if run.process is proc:
            run.process = None


def run_subprocess(argv, run, input_text=None, env_extra=None):
    return run_subprocess_result(argv, run, input_text, env_extra)[0]


# Setting aliases: fire_engine.permissions.


def run_app_settings(args, run, emit):
    action = str(args.get("action", "get")).lower()
    if action == "list_keys":
        return json.dumps({"writableKeys": list(SETTING_KEYS),
                           "note": "API key/token/password tidak bisa dibaca "
                                   "atau diubah dari sini."},
                          ensure_ascii=False)
    if action == "get":
        snapshot = sanitize_settings(run.settings or {})
        snapshot["effectiveConfig"] = run.config
        snapshot["paths"] = {
            "config": CONFIG_PATH, "configJson": FIRE_HOME + "/config.json",
            "sessionDir": SESSION_DIR, "pluginsDir": PLUGINS_DIR,
            "cache": CACHE_PATH, "heartbeat": HEARTBEAT_PATH,
            "log": LOG_PATH, "releaseNotes": RELEASE_NOTES_PATH,
            "versionFile": VERSION_FILE, "workspace": run.workspace,
            "memory": MEMORY_PATH, "schedules": SCHEDULES_PATH,
            "phoneStatus": PHONE_STATUS_PATH,
            "skillsDir": SKILLS_DIR, "memoryMd": MEMORY_MD_PATH,
            "userMd": USER_MD_PATH, "processes": PROCESSES_PATH,
            "todo": TODO_PATH, "checkpoints": CHECKPOINT_DIR,
            "screenshots": WORKSPACE + "/screenshots",
            "phone": PHONE}
        snapshot["memory"] = load_memory()
        snapshot["schedules"] = load_schedules()
        snapshot["skills"] = list_skills()
        snapshot["todos"] = load_todos()
        snapshot["processes"] = refresh_processes()
        try:
            with open(PHONE_STATUS_PATH, encoding="utf-8") as f:
                snapshot["phoneStatus"] = json.load(f)
        except Exception:
            snapshot["phoneStatus"] = {"available": False}
        snapshot["plugins"] = [
            {"name": p["name"], "file": p["file"], "sha256": p["sha256"]}
            for p in list_plugins()]
        snapshot["pluginCatalog"] = plugin_catalog_list()
        snapshot["androidUi"] = {
            "actions": list(ANDROID_UI_ACTIONS),
            "note": "Perlu layanan aksesibilitas Fire Agent UI "
                    "dinyalakan pengguna; tiap aksi selain status "
                    "meminta kartu persetujuan."}
        snapshot["secrets"] = ("API key tersimpan terenkripsi di Android "
                               "Keystore; yang terlihat hanya hasKey. Token "
                               "jembatan dan kunci persetujuan tidak dibuka.")
        return json.dumps(snapshot, ensure_ascii=False, indent=2)[:12000]
    if action == "set":
        key, value = normalize_setting(args.get("key", ""), args.get("value"))
        # Log every attempt, valid or not: when a card is reported
        # missing, agent.log must show whether this tool was called
        # at all and with which key.
        log_event("pengaturan", "app_settings set %s = %s" % (
            key, json.dumps(value, ensure_ascii=False)[:200]))
        if key not in SETTING_KEYS:
            log_event("pengaturan",
                      "app_settings set ditolak, kunci tidak dikenal: %s" % key)
            return ("Pengaturan %r tidak bisa diubah dari agent. Kunci yang "
                    "boleh: %s. API key hanya diisi pengguna di Pengaturan."
                    % (key, ", ".join(SETTING_KEYS)))
        shown = json.dumps(value, ensure_ascii=False)
        emit({"type": "tool", "text": "Ubah pengaturan %s = %s" % (key, shown)})
        refusal = ask_approval(
            run, emit, "Ubah pengaturan aplikasi: %s = %s" % (key, shown))
        if refusal:
            return refusal
        emit({"type": "settings_change", "key": key, "value": value})
        log_event("pengaturan", "agent mengubah %s (disetujui pengguna)" % key)
        return ("Disetujui pengguna dan dikirim ke aplikasi untuk "
                "diterapkan: %s = %s. Berlaku penuh pada chat berikutnya."
                % (key, shown))
    return "Action tidak dikenal: " + action


def run_plugin(stem, args, run, emit):
    plugin = next((p for p in list_plugins() if p["name"] == stem), None)
    if plugin is None:
        return "Plugin tidak ditemukan: " + stem
    raw_input = args.get("input", "")
    if not isinstance(raw_input, str):
        raw_input = json.dumps(raw_input, ensure_ascii=False)
    emit({"type": "tool", "text": "Plugin %s (%s)" % (stem, plugin["file"])})
    allowed = (run.settings or {}).get("pluginAllowHashes") or []
    if plugin["sha256"] not in allowed:
        refusal = ask_approval(
            run, emit,
            "Jalankan plugin %s (%s, sha256 %s) dengan input: %s"
            % (stem, plugin["file"], plugin["sha256"], raw_input))
        if refusal:
            return refusal
    argv = (["python3", plugin["path"], raw_input]
            if plugin["file"].endswith(".py")
            else ["/bin/sh", plugin["path"], raw_input])
    return run_subprocess(argv, run, input_text=raw_input,
                          env_extra={"FIRE_AGENT_PLUGIN": stem})



# Tool/argument spellings other agents and models habitually emit.
# On the phone a write_file call with file_path instead of path used
# to resolve to the workspace directory and fail, after which the
# model narrated success. Normalizing here makes the intended call
# succeed; approvals and path policy still apply unchanged.
# Normalization: fire_engine.tool_calls.



def _run_tool_inner(name, args, run, emit):
    run.used_tools = True
    run.events.append("%s %s" % (name, args.get("command")
                                 or args.get("path") or args.get("key") or ""))
    log_event("tool", "%s %s" % (name, args.get("command")
                                 or args.get("path")
                                 or ("%s %s" % (args.get("action", ""),
                                                args.get("key", "")))
                                 .strip()))
    if name == "app_settings":
        return run_app_settings(args, run, emit)
    if name == "memory":
        emit({"type": "tool", "text": "Memory " + str(args.get("action", "get"))})
        return run_memory(args)
    if name == "schedule":
        emit({"type": "tool",
              "text": "Jadwal " + str(args.get("action", "list"))})
        return run_schedule(args, run, emit)
    if name == "phone_status":
        emit({"type": "tool", "text": "Cek status HP"})
        return run_phone_status()
    if name == "skill":
        emit({"type": "tool", "text": "Skill " + str(args.get("action", "list"))})
        return run_skill(args, run, emit)
    if name == "todo":
        emit({"type": "tool", "text": "Todo " + str(args.get("action", "list"))})
        return run_todo(args)
    if name == "checkpoint":
        return run_checkpoint(args, run, emit)
    if name == "session_search":
        emit({"type": "tool", "text": "Cari sesi: " + str(args.get("query", ""))})
        return run_session_search(args)
    if name == "process":
        return run_process(args, run, emit)
    if name == "notify":
        return run_notify(args, emit)
    if name == "plugin_catalog":
        return run_plugin_catalog(args, run, emit)
    if name == "android_ui":
        return run_android_ui(args, run, emit)
    if name.startswith("plugin_"):
        return run_plugin(name[len("plugin_"):], args, run, emit)
    if name.startswith("mcp__"):
        emit({"type": "tool", "text": "MCP " + name[:160]})
        refusal = ask_approval(run, emit, "MCP: " + name)
        if refusal:
            return refusal
        return mcp_call(name, args, run.settings)
    if name == "delegate_task":
        emit({"type": "tool",
              "text": "Subagent: " + str(args.get("prompt", ""))[:120]})
        return run_delegate(args, run, emit)
    if name == "web_search":
        emit({"type": "tool",
              "text": "Cari: " + str(args.get("query", ""))[:120]})
        return web_search(args.get("query"), args.get("limit") or 8)
    if name == "web_extract":
        emit({"type": "tool",
              "text": "Buka: " + str(args.get("url", ""))[:200]})
        return web_extract(args.get("url"), args.get("maxChars") or 20000)
    if name == "terminal":
        command = args.get("command", "")
        if "AGENTS.md" in command and re.search(
                r"\b(rm|unlink|shred)\b|find\b[^|;&]*-delete", command):
            return ("AGENTS.md tidak bisa dihapus; hanya "
                    "baca/tulis/update isinya.")
        emit({"type": "tool", "text": "$ " + command})
        permission = command_permission(command, run.settings)
        strict = classify_command(command, run.workspace)
        if permission == "deny" or strict == "deny":
            log_event("izin", "perintah ditolak kebijakan ketat: " + command)
            return ("Perintah ini ditolak kebijakan terminal ketat/"
                    "daftar larangan pengguna dan tidak dijalankan. "
                    "Membaca kunci privat dan menulis path terlindungi "
                    "selalu ditolak.")
        if (strict == "ask" or is_dangerous(command)) \
                and permission != "allow":
            refusal = ask_approval(run, emit, command)
            if refusal:
                return refusal
        mutates = command_mutates(command)
        if mutates:
            record_edit(run, "terminal: " + command[:160], kind="terminal")
        result, returncode = run_subprocess_result(
            ["/bin/sh", "-lc", command], run)
        kind = command_verification_kind(command)
        # A curl that returns the framework default page proves the
        # opposite of done, however clean its exit code is.
        default_page = "Let's get started" in result
        if returncode == 0 and kind == "functional" and not default_page:
            record_verification(run, command[:200], functional=True)
        elif returncode == 0 and kind == "reread" and not mutates:
            # Re-reading through terminal clears documents; code still
            # needs a functional check, so only clear non-code here.
            for target in list(run.edited_targets):
                if not run.edited_targets[target].get("code"):
                    record_verification(
                        run, "baca ulang lewat terminal",
                        reread_path=target)
        return result
    if name == "read_file":
        path = args.get("path", "")
        emit({"type": "tool", "text": "Baca " + path})
        policy = path_policy(path, write=False, workspace=run.workspace)
        if policy == "deny":
            return ("Jalur terlindungi; membaca file ini ditolak. "
                    "Jelaskan ke pengguna bila file ini memang perlu.")
        if policy == "approval":
            refusal = ask_approval(run, emit, "Baca file di luar workspace: " + path)
            if refusal:
                return refusal
        try:
            with open(_resolved(path, run.workspace), encoding="utf-8", errors="replace") as f:
                content = f.read()[-12000:]
            record_verification(run, "baca ulang " + path,
                                reread_path=path)
            return content
        except Exception as e:
            return f"Gagal membaca: {e}"
    if name == "write_file":
        path = args.get("path", "")
        content = args.get("content", "")
        emit({"type": "tool", "text": "Tulis " + path})
        if len(content) > 1000000:
            return "Isi file melewati batas 1 MB; tulis bertahap atau lewat terminal."
        policy = path_policy(path, write=True, workspace=run.workspace)
        if policy == "deny":
            return ("Jalur terlindungi; menulis file ini ditolak, termasuk "
                    "kode mesin dan file startup shell. Pengguna bisa "
                    "mengubahnya sendiri lewat Terminal.")
        if policy == "approval":
            refusal = ask_approval(
                run, emit,
                "Tulis file di luar workspace: %s (%d karakter, "
                "sha256 %s)\n\n%s"
                % (path, len(content), content_hash(content), content),
                action_key_value="file-write:%s" % os.path.dirname(
                    _resolved(path, run.workspace)))
            if refusal:
                return refusal
        resolved = _resolved(path, run.workspace)
        make_checkpoint(run, resolved)
        try:
            os.makedirs(os.path.dirname(resolved) or ".", exist_ok=True)
            _atomic_write_text(resolved, content)
            record_edit(run, resolved)
            return ("Tertulis: " + resolved + ". Verifikasi wajib: baca "
                    "ulang file ini dan jalankan uji/build/curl yang "
                    "membuktikan hasilnya sebelum bilang selesai; mesin "
                    "menahan jawaban akhir tanpa bukti itu.")
        except Exception as e:
            return f"Gagal menulis: {e}"
    if name == "edit_file":
        path = args.get("path", "")
        emit({"type": "tool", "text": "Edit " + path})
        policy = path_policy(path, write=True, workspace=run.workspace)
        if policy == "deny":
            return ("Jalur terlindungi; mengedit file ini ditolak, "
                    "termasuk kode mesin dan file startup shell.")
        if policy == "approval":
            refusal = ask_approval(
                run, emit, "Edit file di luar workspace: " + path)
            if refusal:
                return refusal
        resolved = _resolved(path, run.workspace)
        try:
            with open(resolved, encoding="utf-8", errors="replace") as f:
                content = f.read()
        except Exception as e:
            return f"Gagal membaca untuk edit: {e}"
        old_text, new_text = str(args.get("old_text", "")), \
            str(args.get("new_text", ""))
        count = content.count(old_text)
        if count == 0:
            return ("old_text tidak ditemukan persis di %s; baca ulang "
                    "file ini lalu edit dengan teks yang benar-benar "
                    "ada. File tidak diubah." % resolved)
        if count > 1 and not args.get("replace_all"):
            return ("old_text muncul %d kali di %s; beri konteks yang "
                    "lebih panjang atau replace_all=true. File tidak "
                    "diubah." % (count, resolved))
        make_checkpoint(run, resolved)
        try:
            _atomic_write_text(resolved, content.replace(
                old_text, new_text,
                -1 if args.get("replace_all") else 1))
        except Exception as e:
            return f"Gagal mengedit: {e}"
        record_edit(run, resolved)
        return ("Teredit: %s (%d penggantian). Verifikasi wajib: baca "
                "ulang dan jalankan uji/build/curl yang membuktikan "
                "hasilnya sebelum bilang selesai."
                % (resolved, count if args.get("replace_all") else 1))
    if name == "list_files":
        path = args.get("path") or run.workspace
        emit({"type": "tool", "text": "Daftar " + str(path)})
        policy = path_policy(path, write=False, workspace=run.workspace)
        if policy == "deny":
            return "Jalur terlindungi; daftar file ini ditolak."
        if policy == "approval":
            refusal = ask_approval(
                run, emit, "Daftar file di luar workspace: " + str(path))
            if refusal:
                return refusal
        resolved = _resolved(path, run.workspace)
        if os.path.isfile(resolved):
            return "%s\t%d byte" % (resolved, os.path.getsize(resolved))
        if not os.path.isdir(resolved):
            return "Tidak ada folder/file: " + resolved
        lines, seen = [], 0
        skip = {".git", "node_modules", "vendor", "__pycache__"}
        for root, dirs, files in os.walk(resolved):
            dirs[:] = sorted(d for d in dirs if d not in skip)
            depth = root[len(resolved):].count(os.sep)
            if not args.get("recursive") and depth > 0:
                dirs[:] = []
                continue
            if depth > 4:
                dirs[:] = []
                continue
            for entry in sorted(dirs):
                lines.append(os.path.join(root, entry) + "/")
            for entry in sorted(files):
                full = os.path.join(root, entry)
                try:
                    size = os.path.getsize(full)
                except OSError:
                    size = 0
                lines.append("%s\t%d byte" % (full, size))
                seen += 1
                if seen >= 300:
                    lines.append("… (dipotong, 300 file pertama)")
                    return "\n".join(lines) or "(folder kosong)"
            if not args.get("recursive"):
                break
        return "\n".join(lines) or "(folder kosong)"
    if name == "search_files":
        query = str(args.get("query", ""))
        path = args.get("path") or run.workspace
        emit({"type": "tool", "text": "Cari %s di %s" % (query, path)})
        policy = path_policy(path, write=False, workspace=run.workspace)
        if policy == "deny":
            return "Jalur terlindungi; pencarian ini ditolak."
        if policy == "approval":
            refusal = ask_approval(
                run, emit, "Cari file di luar workspace: " + str(path))
            if refusal:
                return refusal
        resolved = _resolved(path, run.workspace)
        skip = {".git", "node_modules", "vendor", "__pycache__"}
        hits, scanned = [], 0
        candidates = [resolved] if os.path.isfile(resolved) else []
        if os.path.isdir(resolved):
            for root, dirs, files in os.walk(resolved):
                dirs[:] = [d for d in dirs if d not in skip]
                candidates += [os.path.join(root, f) for f in files]
        for full in candidates:
            if scanned >= 2000 or len(hits) >= 100:
                break
            try:
                if os.path.getsize(full) > 1024 * 1024:
                    continue
                with open(full, encoding="utf-8", errors="strict") as f:
                    scanned += 1
                    for number, line in enumerate(f, 1):
                        if query in line:
                            hits.append("%s:%d: %s" % (
                                full, number, line.strip()[:200]))
                            if len(hits) >= 100:
                                break
            except (OSError, UnicodeDecodeError):
                continue
        return ("\n".join(hits) if hits else
                "Tidak ditemukan %r di %s (%d file teks diperiksa)."
                % (query, resolved, scanned))
    if name == "delete_file" and os.path.basename(
            str(args.get("path") or "")) == "AGENTS.md":
        return "AGENTS.md tidak bisa dihapus; hanya baca/tulis/update."
    if name == "delete_file":
        path = args.get("path", "")
        emit({"type": "tool", "text": "Hapus " + path})
        policy = path_policy(path, write=True, workspace=run.workspace)
        if policy == "deny":
            return "Jalur terlindungi; menghapus file ini ditolak."
        resolved = _resolved(path, run.workspace)
        if os.path.isdir(resolved):
            return ("delete_file hanya untuk satu file, bukan folder: "
                    + resolved + ". Untuk folder pakai terminal; "
                    "perintah merusak akan meminta kartu persetujuan.")
        if not os.path.exists(resolved):
            return "File tidak ada, tidak ada yang dihapus: " + resolved
        refusal = ask_approval(run, emit, "Hapus file: " + resolved)
        if refusal:
            return refusal
        make_checkpoint(run, resolved)
        try:
            os.remove(resolved)
        except Exception as e:
            return f"Gagal menghapus: {e}"
        # The engine itself just proved the file is gone; that is the
        # verification for this target, without clearing other edits.
        run.edited_targets.pop(resolved, None)
        return "Terhapus: " + resolved + " (snapshot checkpoint tersimpan)."
    return "Tool tidak dikenal: " + name



def _tool_summary(name, args):
    args = args or {}
    if name == "terminal":
        return "$ " + str(args.get("command", ""))[:300]
    if name == "write_file":
        return "%s (%d karakter)" % (
            args.get("path", ""), len(str(args.get("content", ""))))
    if name in ("read_file", "edit_file", "delete_file",
                "list_files"):
        return str(args.get("path", ""))
    if name == "search_files":
        return "%s di %s" % (args.get("query", ""), args.get("path", ""))
    if name == "app_settings":
        return "%s %s" % (args.get("action", ""), args.get("key", ""))
    if name == "android_ui":
        # Never show typed text or screen content in the card.
        return str(args.get("action", ""))
    if name.startswith("plugin_"):
        return str(args.get("input", ""))[:200]
    parts = []
    for key in ("action", "name", "id", "query", "url", "text", "title",
                "command", "port"):
        if args.get(key) not in (None, ""):
            parts.append("%s=%s" % (key, str(args[key])[:160]))
    return redact_log(" ".join(parts))[:300]


def run_tool(name, args, run, emit):
    """Visible tool calls: every call emits a structured start/result
    pair the app renders as a card in chat and persists in the
    session, so the user can see exactly which tools really ran —
    the inside agent once claimed file edits that never happened,
    with nothing visible to check against."""
    name, args, arg_error = normalize_tool_call(name, args)
    call_id = uuid.uuid4().hex[:12]
    summary = redact_log(_tool_summary(name, args))
    emit({"type": "tool_call", "id": call_id, "name": name,
          "summary": summary})
    started = time.time()
    try:
        result = arg_error or _run_tool_inner(name, args, run, emit)
    except Exception as e:
        result = "Gagal menjalankan tool %s: %s" % (name, e)
    text = str(result or "")
    _exit = re.search(r"\[kode keluar: (-?\d+)\]\s*$", text)
    failed = bool(_exit and _exit.group(1) != "0") or text.startswith((
        "Gagal", "Pengguna menolak", "Waktu persetujuan habis",
        "Tool tidak dikenal", "Perintah ini ada di daftar larangan",
        "Jalur terlindungi", "Argumen wajib", "Argumen tool",
        "old_text", "File tidak ada", "Tidak ada folder"))
    emit({"type": "tool_result", "id": call_id, "name": name,
          "ok": not failed,
          "durationMs": int((time.time() - started) * 1000),
          "result": redact_log(text)[:600]})
    return result

# No-tool action guard (Hermes kanban_stop pattern): some models
# narrate the next step, claim the work done, and stop with no tool
# calls at all. On the phone that read as "the agent cannot read,
# create, delete, edit, or run anything". A plain-text reply is not
# a terminal state for an action request: the engine buffers the
# claim, injects a bounded synthetic nudge, and forces a real tool
# call on the retry instead of exiting cleanly.
# Guards/parser: fire_engine.tool_calls.



# ------------------------------------------- automatic memory review
# Hermes pattern, adapted for a phone: after a finished turn a small
# background review decides what is worth keeping, instead of relying
# on the model remembering to call the memory tool mid-chat (it often
# did not, so MEMORY.md/USER.md stayed empty templates). The review
# is one bounded provider call with no tools, runs in a daemon thread
# after the answer is already saved, and never blocks or alters the
# reply. Prompt categories follow Hermes' memory guidance: who the
# user is and how they like to work goes to USER.md; environment,
# project, convention, and lesson facts go to MEMORY.md; the current
# task/step goes to memory.json. Transient detail, secrets, and
# unverified assistant claims are never saved.
_MEMORY_REVIEW_LOCK = threading.Lock()
# Prompt/parsing: fire_engine.memory_review (applying entries stays here).


def apply_memory_review(data):
    """Write reviewed entries, deduplicated against what is already
    stored. Returns how many entries were actually saved."""
    ensure_memory_files()
    saved = 0
    for key, path, limit, header, cap in (
            ("memory", MEMORY_MD_PATH, MEMORY_MD_LIMIT, "# Memory\n", 3),
            ("user", USER_MD_PATH, USER_MD_LIMIT, "# User\n", 2)):
        existing = _read_bounded(path, limit * 2).lower()
        entries = data.get(key) or []
        if isinstance(entries, str):
            entries = [entries]
        for entry in entries[:cap]:
            text = _clean_memory_entry(entry)
            if not text or text.lower() in existing:
                continue
            result = _append_bounded(path, text, limit, header)
            if result.startswith("Tersimpan"):
                saved += 1
                existing += "\n" + text.lower()
                if key == "memory":
                    memory = load_memory()
                    notes = memory.setdefault("notes", [])
                    if text.lower() not in json.dumps(
                            notes, ensure_ascii=False).lower():
                        notes.append({"time": int(time.time()),
                                      "text": text})
                        save_memory(memory)
    task = _clean_memory_entry(data.get("task"))
    step = _clean_memory_entry(data.get("step"))
    if task or step:
        memory = load_memory()
        if task and task != memory.get("currentTask"):
            memory["currentTask"] = task
            saved += 1
        if step and step != memory.get("step"):
            memory["step"] = step
            saved += 1
        save_memory(memory)
    return saved


def run_memory_review(routes, messages, final_text, used_tools,
                      chat_fn=None):
    """One bounded review call; returns entries saved (0 on any
    failure, which is logged, never raised into the chat)."""
    if not routes or not memory_review_worth(messages, final_text,
                                              used_tools):
        return 0
    ensure_memory_files()
    tool_evidence = []
    for message in messages or []:
        if message.get("role") == "tool":
            tool_evidence.append(
                redact_log(str(message.get("content") or ""))[:600])
    transcript = (
        "Existing MEMORY.md:\n"
        + _read_bounded(MEMORY_MD_PATH, MEMORY_MD_LIMIT)
        + "\n\nExisting USER.md:\n"
        + _read_bounded(USER_MD_PATH, USER_MD_LIMIT)
        + "\n\nUser said:\n" + _last_user_text(messages)[:2000]
        + "\n\nTool results this turn (verified evidence):\n"
        + ("\n---\n".join(tool_evidence[-6:]) or "(none)")
        + "\n\nAssistant final answer:\n"
        + redact_log(final_text or "")[:3000])
    review_messages = [
        {"role": "system", "content": _MEMORY_REVIEW_PROMPT},
        {"role": "user", "content": transcript}]
    try:
        text, _calls = (chat_fn or gateway_chat)(
            routes, review_messages, lambda event: None, tools=[])
    except Exception as e:
        log_event("memory", "review otomatis gagal: %s" % str(e)[:200])
        return 0
    saved = apply_memory_review(_parse_memory_review(text))
    log_event("memory", "review otomatis selesai, %d entri tersimpan"
              % saved)
    return saved


def schedule_memory_review(routes, messages, final_text, used_tools,
                           config, settings=None):
    """Fire-and-forget background review (Hermes). Serialized so two
    turns cannot race the same memory files; a review already running
    makes later ones queue briefly, never block the chat."""
    if settings is not None and settings.get("autoMemory") is False:
        return None
    if not (config or {}).get("memory", {}).get("auto_review", True):
        return None
    snapshot = [dict(m) for m in (messages or [])]

    def work():
        with _MEMORY_REVIEW_LOCK:
            run_memory_review(routes, snapshot, final_text, used_tools)

    thread = threading.Thread(target=work, daemon=True,
                              name="memory-review")
    thread.start()
    return thread



def auto_vision_context(routes, messages, emit):
    """Describe uploaded images with a vision model when the main
    model is text-only. Free-first list order, model announced."""
    if not routes or is_vision_model(routes[0]["provider"],
                                     routes[0]["model"]):
        return ""
    vision_route = None
    for route in routes:
        if is_vision_model(route["provider"], route["model"]):
            vision_route = route
            break
    if vision_route is None:
        for route in routes:
            try:
                options = list_model_options(route["provider"],
                                             route.get("key", ""))
            except Exception:
                continue
            for option in options:
                if option["capabilities"]["vision"]:
                    vision_route = {"provider": route["provider"],
                                    "model": option["id"],
                                    "key": route.get("key", "")}
                    break
            if vision_route:
                break
    if vision_route is None:
        emit({"type": "note", "text":
              "Model utama teks saja dan tidak ada model vision "
              "dari provider terhubung, jadi gambar tidak bisa "
              "dilihat. Hubungkan provider dengan model vision "
              "atau pilih model vision."})
        return ""
    users = [m for m in messages if m.get("role") == "user"]
    ask = [{"role": "user", "content":
            "Deskripsikan gambar terlampir secara rinci dan faktual "
            "dalam bahasa Indonesia.\n"
            + str(users[-1].get("content", ""))}] if users else []
    try:
        text, _ = stream_completion(vision_route, ask,
                                    lambda event: None, tools=[])
    except Exception as e:
        emit({"type": "note", "text":
              "Vision otomatis gagal (%s); gambar belum terlihat." % e})
        return ""
    emit({"type": "note", "text":
          "Gambar dideskripsikan otomatis oleh %s · %s untuk model "
          "utama." % (PROVIDERS[vision_route["provider"]]["label"],
                      vision_route["model"])})
    return ("[Deskripsi gambar dari model vision %s]\n%s"
            % (vision_route["model"], text.strip()))


def _auto_lock_path():
    home = os.environ.get("FIRE_AGENT_HOME", FIRE_HOME)
    return os.path.join(home, "auto-model-lock.json")


def _auto_lock():
    try:
        with open(_auto_lock_path(), encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def _save_auto_lock(provider, model):
    try:
        path = _auto_lock_path()
        os.makedirs(os.path.dirname(path), exist_ok=True)
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"provider": provider, "model": model}, f)
        os.replace(tmp, path)
    except Exception:
        pass


def expand_auto_routes(routes, emit, auto_model=False,
                       needs_tools=True):
    """Auto mode contract for UI (Anggota 2): picker entry Otomatis
    sends route {provider: <connected>, model: "auto", key}.
    Engine expands to capable models free-first; limit/failure
    falls through to the next, switches announced, work continues
    in the same step loop without restarting."""
    expanded = []
    for index, route in enumerate(routes):
        # The app sends autoModel in settings and keeps the chosen
        # model in the route; honour both that and model "auto".
        if route.get("model") != "auto" and not (
                auto_model and index == 0):
            expanded.append(route)
            continue
        try:
            options = list_model_options(route["provider"],
                                         route.get("key", ""))
        except Exception:
            options = []
        picked = [o for o in options if o["capabilities"]["chat"]
                  and (o["capabilities"]["tools"] or not needs_tools)
                  and (o.get("usage") or {}).get("state") != "limited"]
        lock = _auto_lock()
        picked.sort(key=lambda o: 0 if (
            lock.get("provider") == route["provider"]
            and lock.get("model") == o["id"]) else 1)
        if not picked:
            # Model list failed: fall back to the chosen model
            # honestly instead of sending a bare "auto" route.
            chosen = route.get("chosenModel") or ""
            if chosen:
                emit({"type": "note", "text":
                      "Daftar model gagal diambil; memakai model "
                      "pilihan %s." % chosen})
                emit({"type": "note", "text":
                      "Model aktif: %s" % chosen})
                expanded.append({"provider": route["provider"],
                                 "model": chosen, "auto": True,
                                 "key": route.get("key", "")})
            else:
                emit({"type": "note", "text":
                      "Daftar model gagal diambil dan belum ada "
                      "model pilihan; pilih model manual dulu."})
            continue
        emit({"type": "note", "text":
              "Model aktif: %s" % picked[0]["id"]})
        for option in picked:
            expanded.append({"provider": route["provider"],
                             "model": option["id"], "auto": True,
                             "key": route.get("key", "")})
    # Locked model first across all providers, until it fails/limits
    # or is filtered out because this request needs tools.
    lock = _auto_lock()
    expanded.sort(key=lambda r: 0 if (
        r.get("auto") and lock.get("provider") == r.get("provider")
        and lock.get("model") == r.get("model")) else 1)
    return expanded


def clean_user_answer(text):
    """Strip internal machine records a model may echo verbatim:
    [Mesin:...]/[Catatan mesin:...] markers, D|/S| tool-record
    lines, and raw settings JSON. Ordinary prose is untouched."""
    lines = []
    for line in str(text or "").splitlines():
        stripped = line.strip()
        if re.match(r"\[(Mesin:|Catatan mesin:)", stripped):
            continue
        if re.match(r"^[DS]\|", stripped):
            continue
        if re.match(r"^[\u2713x]\s+app_settings\b", stripped):
            continue
        if "konfigurasi sistem" in stripped.lower():
            continue
        lines.append(line)
    text = "\n".join(lines)
    # Remove balanced JSON objects that are clearly settings dumps.
    out, i = [], 0
    while i < len(text):
        if text[i] == "{":
            depth, j, in_str = 0, i, False
            while j < len(text):
                ch = text[j]
                if in_str:
                    if ch == "\\":
                        j += 1
                    elif ch == '"':
                        in_str = False
                elif ch == '"':
                    in_str = True
                elif ch == "{":
                    depth += 1
                elif ch == "}":
                    depth -= 1
                    if depth == 0:
                        break
                j += 1
            chunk = text[i:j + 1]
            if depth == 0 and re.search(
                    r'"(app_settings|providers|needsKey|hasKey)"', chunk):
                i = j + 1
                continue
        out.append(text[i]); i += 1
    return re.sub(r"\n{3,}", "\n\n", "".join(out)).strip()


def agent_loop(request, run, emit):
    """One chat/background run. Returns the final answer text."""
    ensure_agent_files()
    config = reload_config("chat")
    run.config = config
    run.settings = sanitize_settings(request.get("settings") or {})
    run.session_id = request.get("sessionId") or run.session_id
    run.request_id = request.get("requestId") or run.request_id
    run.approval_timeout = config["timeouts"]["approval_seconds"]
    # Mode from app settings wins for this run; config/env set the default.
    if run.settings.get("backgroundMode") is True:
        config = dict(config, mode="background")
        run.config = config
    run.workspace = _valid_workdir(
        run.settings.get("workingDirectory") or config["working_directory"])
    # Repair config.yaml/config.json from the snapshot the app sent, so
    # they exist even if the app-side sync failed before this chat.
    sync_config_mirror(run.settings, config)
    write_heartbeat(len(RUNS))
    routes = expand_auto_routes(
        request.get("routes") or [], emit,
        auto_model=run.settings.get("autoModel") is True,
        needs_tools=request_needs_tools(request.get("messages") or []))
    if not routes:
        raise GatewayError("Belum ada provider dan model. Atur di Pengaturan dulu.")
    run.routes = routes
    log_event("chat", "mulai mode=%s: %s" % (config["mode"], ", ".join(
        "%s/%s" % (r.get("provider", "?"), r.get("model", "?")) for r in routes)))
    history = request.get("messages") or []
    if not history and run.session_id:
        saved = load_session(run.session_id)
        if saved and saved.get("messages"):
            history = saved["messages"]
            emit({"type": "note",
                  "text": "Sesi dipulihkan dari %s/%s.json."
                          % (SESSION_DIR, _safe_session_id(run.session_id))})
    messages = [{"role": "system",
                 "content": frozen_system_context(
                     run.session_id, request.get("system", ""))}]
    messages += history
    messages = compress_messages(messages)
    save_session(run, request, "berjalan")
    needs_tools = request_needs_tools(messages)
    # A cached text answer must never stand in for an action: the
    # phone saw fabricated 'selesai' answers replayed with no tool
    # ever running. Action requests always reach the model/tools.
    has_image = any(image_attachment_paths(m.get("content", ""))
                    for m in messages if m.get("role") == "user"
                    and isinstance(m.get("content"), str))
    cached = None if needs_tools or has_image else cache_lookup(
        routes, messages, config)
    if cached:
        emit({"type": "note",
              "text": "Jawaban dari cache lokal (pertanyaan dan model sama)."})
        cached = clean_user_answer(cached)
        emit({"type": "delta", "text": cached})
        save_session(run, request, "selesai-cache", cached)
        return cached
    if has_image:
        vision_context = auto_vision_context(routes, messages, emit)
        if vision_context:
            messages.append({"role": "user",
                             "content": vision_context})
    tools = build_tools(config, run.settings)
    if not needs_tools:
        # Greetings and ordinary chat with no file/system relation
        # are answered directly: no terminal, no tool definitions
        # sent at all, so the model cannot open one out of habit.
        tools = []
        messages.append({"role": "system", "content":
            "Pesan terakhir adalah sapaan atau obrolan biasa tanpa "
            "hubungan file/sistem. Jawab langsung dan singkat, "
            "jangan membuka terminal atau memakai tool."})
    tool_names = {t["function"]["name"] for t in tools}
    action_attempts = 0
    tool_choice_next = None
    final_text = ""
    for _ in range(config["agent"]["max_steps"]):
        if run.stopped.is_set():
            emit({"type": "note", "text": "Dihentikan pengguna."})
            save_session(run, request, "dihentikan", final_text)
            return clean_user_answer(final_text)
        # Verify-on-stop (Hermes): while edits lack fresh evidence,
        # buffer this step's deltas. If the model tries to finish,
        # its unverified claim never reaches the user; the engine
        # injects one bounded follow-up demanding real proof instead.
        buffered = []
        if pending_verification(run) or (
                needs_tools and not run.used_tools):
            def step_emit(event, buffered=buffered):
                if event.get("type") == "delta":
                    buffered.append(event)
                else:
                    emit(event)
        else:
            step_emit = emit
        try:
            text, calls = gateway_chat(
                routes, messages, step_emit, tools=tools,
                tool_choice=tool_choice_next)
        except TypeError:
            text, calls = gateway_chat(routes, messages, step_emit,
                                       tools=tools)
        except GatewayError as e:
            if tool_choice_next and e.status == 400:
                # Provider rejects tool_choice=required; retry the
                # same step without it, the nudge text still applies.
                log_event("provider",
                          "tool_choice ditolak provider, ulangi tanpa: "
                          + str(e)[:200])
                text, calls = gateway_chat(routes, messages, step_emit,
                                           tools=tools)
            else:
                raise
        tool_choice_next = None
        if not calls and text:
            text_calls, cleaned = parse_text_tool_calls(text, tool_names)
            if text_calls:
                log_event("tool", "tool call teks diparsing: "
                          + ", ".join(c["name"] for c in text_calls))
                calls, text = text_calls, cleaned
                buffered = []
                if text:
                    emit({"type": "delta", "text": text})
        if calls:
            for event in buffered:
                emit(event)
        final_text = text or final_text
        if not calls:
            if needs_tools and not run.used_tools \
                    and action_attempts < 2 \
                    and not run.stopped.is_set():
                action_attempts += 1
                emit({"type": "note", "text":
                      "Mesin menahan jawaban: permintaan ini butuh "
                      "aksi, tetapi model belum memanggil tool. "
                      "Meminta model menjalankan tool sungguhan."})
                log_event("tool", "jawaban tanpa tool ditahan "
                          "(percobaan %d): %s"
                          % (action_attempts, (text or "")[:200]))
                messages.append({"role": "assistant",
                                 "content": text or ""})
                messages.append({"role": "user", "content":
                    "[Mesin: kamu belum memanggil tool apa pun pada "
                    "giliran ini, jadi belum ada file yang dibaca/"
                    "dibuat/diedit/dihapus dan belum ada perintah "
                    "yang dijalankan. Menulis perintah atau kode di "
                    "chat tidak menjalankannya. Sekarang panggil "
                    "tool yang tepat (terminal, read_file, "
                    "write_file, edit_file, list_files, "
                    "search_files, delete_file, atau tool lain yang "
                    "sesuai) dan kerjakan tugasnya sungguhan. Jangan "
                    "bertanya 'setuju saya jalankan?' di teks: "
                    "perintah berbahaya otomatis memunculkan kartu "
                    "persetujuan. Jangan mengklaim selesai sebelum "
                    "hasil tool kembali.]"})
                tool_choice_next = "required"
                continue
            if needs_tools and not run.used_tools \
                    and (answer_claims_done(text)
                         or not (text or "").strip()):
                for event in buffered:
                    emit(event)
                buffered = []
                warning = ("\n\nCatatan mesin: tidak ada tool yang "
                           "dijalankan pada giliran ini, jadi klaim "
                           "di atas belum terbukti. Minta lagi dengan "
                           "perintah yang jelas, atau cek Pengaturan "
                           "> Agent & konfigurasi > Uji tool file & "
                           "terminal.")
                emit({"type": "delta", "text": warning})
                text = (text or "") + warning
                final_text = text
                save_session(run, request, "tanpa-tool", text)
                return text
            pending = pending_verification(run)
            if pending and run.verify_followups < 2 \
                    and not run.stopped.is_set():
                run.verify_followups += 1
                emit({"type": "note", "text":
                      "Mesin menahan jawaban akhir: edit belum "
                      "terverifikasi (" + ", ".join(pending[:5]) + ")."})
                log_event("verifikasi",
                          "jawaban akhir ditahan, belum ada bukti: "
                          + ", ".join(pending[:5]))
                messages.append({"role": "assistant",
                                 "content": text or ""})
                messages.append({"role": "user", "content":
                    "[Verifikasi wajib dari mesin] Kamu mengubah: "
                    + ", ".join(pending[:10])
                    + ". Belum ada bukti segar sesudah edit itu, jadi "
                    "kamu belum boleh bilang selesai. Sekarang baca "
                    "ulang file yang diubah, lalu jalankan uji/build/"
                    "lint atau curl ke server lokal dan pastikan "
                    "marker unik hasilmu muncul (bukan halaman default "
                    "framework). Laporkan output aslinya sebagai bukti. "
                    "Kalau verifikasi gagal, perbaiki dan ulangi; kalau "
                    "tidak bisa, bilang belum selesai beserta alasannya."})
                continue
            if pending:
                for event in buffered:
                    emit(event)
                warning = ("\n\nBelum diverifikasi: edit berikut belum "
                           "punya bukti uji sesudah diubah: "
                           + ", ".join(pending[:10]) + ".")
                emit({"type": "delta", "text": warning})
                text = (text or "") + warning
                final_text = text
            else:
                for event in buffered:
                    emit(event)
            log_event("chat", "selesai")
            text = clean_user_answer(text)
            final_text = text
            if not run.used_tools and not needs_tools:
                cache_store(routes, messages, text, config)
            save_session(run, request, "selesai", text)
            schedule_memory_review(routes, messages, text,
                                   run.used_tools, config, run.settings)
            return text
        messages.append({"role": "assistant", "content": text or None,
                         "tool_calls": [{"id": c["id"] or uuid.uuid4().hex,
                                         "type": "function",
                                         "function": {"name": c["name"],
                                                      "arguments": c["arguments"]}}
                                        for c in calls]})
        for c in calls:
            if run.stopped.is_set():
                emit({"type": "note", "text": "Dihentikan pengguna."})
                save_session(run, request, "dihentikan", final_text)
                return clean_user_answer(final_text)
            try:
                args = json.loads(c["arguments"] or "{}")
            except ValueError:
                args = {}
            result = run_tool(c["name"], args, run, emit)
            messages.append({"role": "tool",
                             "tool_call_id": c["id"] or "",
                             "content": result})
    emit({"type": "note", "text": "Batas langkah agent tercapai."})
    pending = pending_verification(run)
    if pending:
        final_text = (final_text or "") + (
            "\n\nBelum diverifikasi: " + ", ".join(pending[:10]) + ".")
    save_session(run, request, "batas-langkah", final_text)
    schedule_memory_review(routes, messages, final_text,
                           run.used_tools, config, run.settings)
    return clean_user_answer(final_text)

SUBAGENT_SYSTEM = ("Kamu subagent Fire Agent. Kerjakan tugas ini dengan tool "
 "yang tersedia, jangan bertanya dalam teks, dan laporkan hasil serta "
 "bukti singkat. Kamu tidak melihat percakapan induk dan tidak boleh "
 "memanggil delegate_task.")
SUBAGENT_TOOL_NAMES = frozenset({
    "read_file", "write_file", "edit_file", "list_files", "search_files",
    "delete_file", "web_search", "web_extract", "terminal", "todo",
})


def run_delegate(args, run, emit):
    """Run an isolated subagent (Hermes delegate_task pattern): fresh
    context, a tool subset, its own step limit, and the parent's stop
    flag and approval cards. Returns the subagent's final text."""
    prompt = str(args.get("prompt") or "").strip()
    if not prompt:
        return "Prompt delegasi kosong."
    try:
        max_steps = max(1, min(12, int(args.get("maxSteps") or 8)))
    except (TypeError, ValueError):
        max_steps = 8
    wanted = args.get("tools")
    if isinstance(wanted, str):
        wanted = [part.strip() for part in wanted.split(",") if part.strip()]
    allowed = SUBAGENT_TOOL_NAMES
    if isinstance(wanted, list) and wanted:
        allowed = allowed.intersection(str(name) for name in wanted)
    available = {t["function"]["name"]: t
                 for t in build_tools(run.config, run.settings)}
    tools = [available[name] for name in sorted(allowed)
             if name in available]
    if not tools:
        return "Subagent tidak punya tool yang boleh dipakai."
    child = Run(config=run.config, settings=run.settings,
                session_id="", request_id=run.request_id + "-sub")
    child.workspace = run.workspace
    child.stopped = run.stopped
    child.routes = run.routes

    def child_emit(event):
        kind = event.get("type")
        if kind == "approval":
            emit(event)
        elif kind == "note":
            emit({"type": "note",
                  "text": "[subagent] " + str(event.get("text", ""))[:300]})

    messages = [{"role": "system", "content": SUBAGENT_SYSTEM},
                {"role": "user", "content": prompt}]
    final_text = ""
    steps = 0
    for steps in range(1, max_steps + 1):
        if run.stopped.is_set():
            return "Delegasi dihentikan oleh pengguna."
        try:
            text, calls = gateway_chat(run.routes, messages, child_emit,
                                       tools=tools)
        except GatewayError as exc:
            return ("Subagent gagal: %s" % exc)
        if not calls:
            final_text = text or ""
            break
        messages.append({"role": "assistant", "content": text or None,
                         "tool_calls": [
                             {"id": c["id"] or uuid.uuid4().hex,
                              "type": "function",
                              "function": {"name": c["name"],
                                          "arguments": c["arguments"]}}
                             for c in calls]})
        for call in calls:
            try:
                tool_args = json.loads(call["arguments"] or "{}")
            except ValueError:
                tool_args = {}
            result = run_tool(call["name"], tool_args, child, child_emit)
            messages.append({"role": "tool",
                             "tool_call_id": call["id"] or "",
                             "content": str(result)})
    else:
        return ("Subagent mencapai batas %d langkah tanpa jawaban final. "
                % max_steps)
    if not final_text.strip():
        final_text = "(subagent tidak memberi jawaban)"
    log_event("delegate", "%s langkah, %d karakter" % (steps, len(final_text)))
    return "Subagent selesai dalam %d langkah.\n\n%s" % (steps, final_text)


def run_tool_test(workspace=None):
    """Deterministic file/terminal proof without the model, for the
    Settings test button: write, read, edit, list, search, terminal,
    delete on a scratch file in the workspace. This separates
    "engine tools broken" from "model never called a tool", which
    chat claims alone cannot distinguish. Delete approval is decided
    here because the user pressing the test button is the consent;
    the scratch file is ours and a checkpoint snapshot is kept."""
    workspace = workspace or WORKSPACE
    os.makedirs(workspace, exist_ok=True)
    run = Run(request_id="uji-tool")
    run.workspace = workspace
    target = os.path.join(workspace, ".fire-agent-tool-test.txt")
    marker = "uji-tool-" + uuid.uuid4().hex[:8]
    steps = []

    def emit(event):
        if event.get("type") == "approval":
            run.decide(event["id"], True)

    def step(name, args, expect):
        result = str(run_tool(name, args, run, emit))
        ok = expect in result
        steps.append({"name": name, "ok": ok,
                      "detail": redact_log(result)[:300]})
        return result

    step("write_file", {"path": target,
                        "content": marker + "\nbaris uji\n"}, "Tertulis")
    step("read_file", {"path": target}, marker)
    step("edit_file", {"path": target, "old_text": "baris uji",
                       "new_text": "baris teredit"}, "Teredit")
    step("list_files", {"path": workspace}, ".fire-agent-tool-test.txt")
    step("search_files", {"query": marker, "path": workspace},
         ".fire-agent-tool-test.txt")
    step("terminal", {"command": "echo " + marker}, marker)
    step("delete_file", {"path": target}, "Terhapus")
    if os.path.exists(target):
        steps.append({"name": "delete_check", "ok": False,
                      "detail": "file uji masih ada sesudah delete"})
    log_event("uji-tool", " ".join(
        "%s=%s" % (s["name"], "ok" if s["ok"] else "GAGAL")
        for s in steps))
    return {"ok": all(s["ok"] for s in steps), "steps": steps,
            "workspace": workspace, "version": VERSION}



class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def authorized(self):
        # Fail closed: an engine started without its stdin token serves
        # nobody, instead of serving the agent's own terminal.
        return bool(TOKEN) and self.headers.get("X-Sandalwood-Token") == TOKEN

    def body(self):
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        return json.loads(raw.decode() or "{}")

    def send_json(self, obj, status=200):
        data = json.dumps(obj).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/health":
            self.send_json({"ok": True, "version": VERSION,
                            "providers": list(PROVIDERS),
                            "uptimeSeconds": int(time.time() - STARTED_AT),
                            "activeRuns": len(RUNS),
                            "logPath": LOG_PATH,
                            "workspace": CONFIG["working_directory"],
                            "mode": CONFIG["mode"],
                            "configPath": CONFIG_PATH,
                            "sessionDir": SESSION_DIR,
                            "pluginsDir": PLUGINS_DIR,
                            "plugins": [p["name"] for p in list_plugins()],
                            "cacheEnabled": CONFIG["cache"]["enabled"],
                            "timeouts": CONFIG["timeouts"]})
        else:
            self.send_json({"error": "tidak ditemukan"}, 404)

    def do_POST(self):
        if not self.authorized():
            self.send_json({"error": "token salah"}, 401)
            return
        try:
            request = self.body()
        except Exception:
            self.send_json({"error": "JSON tidak valid"}, 400)
            return
        if self.path == "/models":
            try:
                self.send_json({"models": list_model_options(
                    request.get("provider", ""), request.get("key", ""))})
            except GatewayError as e:
                self.send_json({"error": str(e)}, 502)
            return
        if self.path == "/approve":
            # The bridge token alone never approves anything: it is only
            # transport hygiene. The decision itself must carry a valid
            # Android Keystore signature over this exact request, which
            # nothing inside Ubuntu can forge (audit critical 1).
            request_id = request.get("requestId", "")
            approval_id = request.get("approvalId", "")
            # UI contract (Anggota 2): decision reject|once|always|
            # session_total, signed over fire-approve-v2 message.
            decision = request.get("decision")
            if decision not in ("reject", "once", "always",
                                "session_total", "tell"):
                # Older body shape fallback, scope once only.
                decision = ("once" if request.get("approved")
                            else "reject")
            reason = str(request.get("reason") or "").strip()
            if decision == "tell" and not reason:
                self.send_json({"ok": False,
                                "error": "tell wajib berisi alasan"}, 400)
                return
            approved = decision not in ("reject", "tell")
            scope = decision if approved else "once"
            with _PENDING_LOCK:
                pending = dict(PENDING_APPROVALS.get(approval_id) or {})
            # Engine-side binding (audit A36): the approval id only
            # ever maps to the exact card content issued, and an
            # expired card cannot be decided.
            if (not pending
                    or time.time() > int(pending.get("expiresAt") or 0)):
                self.send_json({"ok": False,
                                "error": "persetujuan kedaluwarsa atau tidak dikenal"}, 403)
                return
            signed = verify_approval_signature(
                approval_decision_message(
                    request_id, approval_id, decision,
                    reason if decision == "tell" else ""),
                request.get("signature", ""))
            if not signed:
                self.send_json({"ok": False, "error": "tanda tangan tidak valid"}, 403)
                return
            run = RUNS.get(request_id)
            ok = bool(run and run.decide(
                approval_id, approved, scope,
                reason if decision == "tell" else ""))
            self.send_json({"ok": ok})
            return
        if self.path == "/approvals":
            # Poll fallback for the approval dialog: signed decisions
            # still only arrive through /approve.
            self.send_json({"ok": True, "pending": pending_approvals()})
            return
        if self.path == "/plugin-catalog":
            # The user tapping Pasang/Hapus in Pengaturan is the
            # consent; the agent's plugin_catalog tool goes through
            # the approval card instead. Same bundled catalog either
            # way, never arbitrary code from a URL.
            action = str(request.get("action", "list")).lower()
            if action == "list":
                self.send_json({"ok": True,
                                "catalog": plugin_catalog_list()})
            elif action == "install":
                result = install_catalog_plugin(request.get("name", ""))
                self.send_json(result, 200 if result["ok"] else 400)
            elif action == "remove":
                result = remove_catalog_plugin(request.get("name", ""))
                self.send_json(result, 200 if result["ok"] else 400)
            else:
                self.send_json({"ok": False,
                                "error": "action tidak dikenal"}, 400)
            return
        if self.path == "/android-ui-pending":
            # Poll fallback so background runs (no SSE listener) can
            # still hand an approved screen action to the app.
            pending = [{k: v for k, v in r.items()
                        if not k.startswith("_")}
                       for r in pending_android_ui()]
            self.send_json({"ok": True, "pending": pending})
            return
        if self.path == "/android-ui-result":
            ok = complete_android_ui(request.get("id", ""),
                                     request.get("result", ""))
            self.send_json({"ok": ok})
            return
        if self.path == "/tool-test":
            self.send_json(run_tool_test(
                _valid_workdir(request.get("workingDirectory")
                               or CONFIG["working_directory"])))
            return
        if self.path == "/approval-test":
            # Deterministic approval proof without the model: the
            # app's test button creates a real pending approval, the
            # poll shows the global dialog, and only the signed
            # /approve decision clears it. This separates "dialog
            # broken" from "model never called the tool", which the
            # app_settings test alone could not distinguish.
            request_id = "uji-" + uuid.uuid4().hex
            run = Run(request_id=request_id)
            RUNS[request_id] = run

            def work():
                try:
                    refusal = ask_approval(
                        run, lambda e: None,
                        "Uji kartu persetujuan: tidak ada yang dijalankan, "
                        "ini hanya membuktikan dialog persetujuan muncul "
                        "dan keputusanmu sampai ke mesin.")
                    log_event("persetujuan", "uji kartu selesai: %s"
                              % ("ditolak/waktu habis" if refusal
                                 else "disetujui pengguna"))
                finally:
                    RUNS.pop(request_id, None)

            threading.Thread(target=work, daemon=True).start()
            self.send_json({"ok": True, "requestId": request_id})
            return
        if self.path == "/stop":
            run = RUNS.get(request.get("requestId", ""))
            if run:
                log_event("chat", "dihentikan pengguna")
                run.stop()
            self.send_json({"ok": bool(run)})
            return
        if self.path == "/reload-config":
            config = reload_config("api")
            self.send_json({"ok": True, "mode": config["mode"],
                            "timeouts": config["timeouts"],
                            "cacheEnabled": config["cache"]["enabled"]})
            return
        if self.path == "/session":
            saved = load_session(request.get("sessionId", ""))
            if saved is None:
                self.send_json({"ok": False, "error": "sesi tidak ditemukan"}, 404)
            else:
                self.send_json({"ok": True, "session": saved})
            return
        if self.path == "/background":
            # Dual mode: start the run in a thread and answer at once.
            # Events land in the session record and the log; dangerous
            # commands still wait for the signed approval card and time
            # out safely when nobody answers.
            request_id = request.get("requestId") or uuid.uuid4().hex
            request["requestId"] = request_id
            run = Run(session_id=request.get("sessionId", ""),
                      request_id=request_id)
            RUNS[request_id] = run
            BACKGROUND[request_id] = {"status": "berjalan", "text": ""}

            def work():
                try:
                    text = agent_loop(request, run, lambda e: None)
                    BACKGROUND[request_id] = {
                        "status": "dihentikan" if run.stopped.is_set()
                        else "selesai", "text": text or ""}
                except Exception as e:
                    BACKGROUND[request_id] = {"status": "gagal",
                                              "text": str(e)}
                    save_session(run, request, "gagal", str(e))
                finally:
                    RUNS.pop(request_id, None)

            threading.Thread(target=work, daemon=True).start()
            self.send_json({"ok": True, "requestId": request_id,
                            "sessionId": request.get("sessionId", "")})
            return
        if self.path == "/background/status":
            state = BACKGROUND.get(request.get("requestId", ""))
            if state is None:
                self.send_json({"ok": False, "error": "tugas tidak ditemukan"}, 404)
            else:
                self.send_json({"ok": True, **state})
            return
        if self.path == "/chat":
            request_id = request.get("requestId") or uuid.uuid4().hex
            request["requestId"] = request_id
            run = Run(session_id=request.get("sessionId", ""),
                      request_id=request_id)
            RUNS[request_id] = run
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            # No Content-Length is known for a stream, so the connection
            # itself must end the response. Without this, HTTP/1.1
            # keep-alive leaves the app reading forever after "done"
            # and the stop button never turns back into send.
            self.send_header("Connection", "close")
            self.close_connection = True
            self.end_headers()

            def emit(event):
                try:
                    self.wfile.write(("data: " + json.dumps(event) + "\n\n").encode())
                    self.wfile.flush()
                except Exception:
                    run.stopped.set()

            try:
                agent_loop(request, run, emit)
                emit({"type": "done"})
            except GatewayError as e:
                log_event("chat-error", str(e))
                save_session(run, request, "gagal", str(e))
                emit({"type": "error", "text": str(e)})
            except Exception as e:
                log_event("mesin-error", str(e))
                save_session(run, request, "gagal", str(e))
                emit({"type": "error", "text": f"Mesin error: {e}"})
            finally:
                RUNS.pop(request_id, None)
            return
        self.send_json({"error": "tidak ditemukan"}, 404)


if __name__ == "__main__":
    os.makedirs(WORKSPACE, exist_ok=True)
    ensure_agent_files()
    reload_config("start")

    def _heartbeat_loop():
        while True:
            time.sleep(10)
            write_heartbeat(len(RUNS))

    threading.Thread(target=_heartbeat_loop, daemon=True).start()
    try:
        signal.signal(signal.SIGUSR1, _sigusr1)
    except Exception:
        pass
    if not sys.stdin.isatty():
        # First stdin line from the Android app is the bridge token.
        # It is consumed here and never stored in the environment, so
        # /proc/<pid>/environ holds nothing worth stealing.
        TOKEN = sys.stdin.readline().strip()
    log_event("mesin", "jalan versi %s di 127.0.0.1:%d" % (VERSION, PORT))
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
