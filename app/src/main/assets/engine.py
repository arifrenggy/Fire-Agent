#!/usr/bin/env python3
"""Fire Engine: one Python process inside Ubuntu.

Agent core pathways (chat loop, tools, approval, stop, sessions are driven
by the Android UI) with a provider gateway module in the same process:
provider routing, model listing, and fallback on rate limits, ported in
spirit from 9Router's gateway logic (MIT, decolua/9router) and the agent
loop shape of Hermes (MIT, Nous Research). No second gateway process and
no web dashboard. Standard library only, so install stays small.
"""
import base64
import hashlib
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
import urllib.error
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VERSION = "0.4.2"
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
_SECRET_PATTERNS = [
    (re.compile(r"(?i)(authorization\s*[:=]\s*bearer\s+)[^\s'\"]+"), r"\1[disembunyikan]"),
    (re.compile(r"(?i)\b(api[_-]?key|access[_-]?token|bridge[_-]?token|password|passwd|secret)\b(\s*[:=]\s*)[^\s'\"]+"), r"\1\2[disembunyikan]"),
    (re.compile(r"\b(sk-[A-Za-z0-9_-]{12,}|sk-or-[A-Za-z0-9_-]{12,}|gsk_[A-Za-z0-9_-]{12,})\b"), "[disembunyikan]"),
]


def redact_log(text):
    value = str(text or "")
    for pattern, replacement in _SECRET_PATTERNS:
        value = pattern.sub(replacement, value)
    return value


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
    "cache": {"enabled": True, "ttl_seconds": 3600, "max_entries": 100},
    "plugins": {"enabled": True},
    "memory": {"auto_review": True},
}
_CONFIG_LOCK = threading.Lock()


def _yaml_scalar(text):
    value = text.strip()
    if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
        return value[1:-1]
    if value.startswith("[") and value.endswith("]"):
        inner = value[1:-1].strip()
        return [_yaml_scalar(v) for v in inner.split(",")] if inner else []
    low = value.lower()
    if low in ("true", "yes", "on"):
        return True
    if low in ("false", "no", "off"):
        return False
    try:
        return int(value)
    except ValueError:
        pass
    try:
        return float(value)
    except ValueError:
        return value


def parse_simple_yaml(text):
    """Parse the config subset; unknown shapes are ignored, not fatal."""
    root = {}
    section = None
    list_key = None
    for raw in str(text or "").splitlines():
        line = raw.split(" #", 1)[0].rstrip()
        if not line.strip() or line.strip().startswith("#"):
            continue
        indent = len(line) - len(line.lstrip(" "))
        stripped = line.strip()
        if stripped.startswith("- ") or stripped == "-":
            if section is not None and list_key:
                target = root.setdefault(section, {})
                if not isinstance(target.get(list_key), list):
                    target[list_key] = []
                target[list_key].append(_yaml_scalar(stripped[1:].strip()))
            continue
        if ":" not in stripped:
            continue
        key, _, value = stripped.partition(":")
        key = key.strip()
        value = value.strip()
        if indent == 0:
            if value == "":
                section = key
                root.setdefault(section, {})
                list_key = None
            else:
                root[key] = _yaml_scalar(value)
                section = None
                list_key = key if isinstance(root[key], list) else None
        elif section is not None:
            target = root.setdefault(section, {})
            if value == "":
                target[key] = []
                list_key = key
            else:
                target[key] = _yaml_scalar(value)
                list_key = key if isinstance(target[key], list) else None
    return root


def _deep_merge(base, overlay):
    out = dict(base)
    for key, value in (overlay or {}).items():
        if isinstance(value, dict) and isinstance(out.get(key), dict):
            out[key] = _deep_merge(out[key], value)
        else:
            out[key] = value
    return out


def _clamp_int(value, default, low, high):
    try:
        return max(low, min(high, int(value)))
    except Exception:
        return default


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



def _b64url_decode(text):
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


# ECDSA P-256 verification, pure stdlib. Android signs approvals with
# SHA256withECDSA in the Keystore; the signature arrives as raw r||s.
_P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
_A = _P - 3
_B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
_G = (0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
      0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5)
_N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551


def _ec_add(p1, p2):
    if p1 is None:
        return p2
    if p2 is None:
        return p1
    x1, y1 = p1
    x2, y2 = p2
    if x1 == x2 and (y1 + y2) % _P == 0:
        return None
    if p1 == p2:
        slope = (3 * x1 * x1 + _A) * pow(2 * y1, -1, _P) % _P
    else:
        slope = (y2 - y1) * pow(x2 - x1, -1, _P) % _P
    x3 = (slope * slope - x1 - x2) % _P
    return x3, (slope * (x1 - x3) - y1) % _P


def _ec_mul(k, point):
    result = None
    addend = point
    while k:
        if k & 1:
            result = _ec_add(result, addend)
        addend = _ec_add(addend, addend)
        k >>= 1
    return result


def verify_approval_signature(message, signature_b64, pubkey_b64=None):
    """True only for a valid Keystore signature over the exact message.

    Fail closed: no public key configured, malformed input, or a point
    not on the curve all count as not approved."""
    try:
        pub = _b64url_decode(pubkey_b64 if pubkey_b64 is not None
                             else APPROVAL_PUBKEY)
        sig = _b64url_decode(signature_b64 or "")
        if len(pub) != 64 or len(sig) != 64:
            return False
        q = (int.from_bytes(pub[:32], "big"), int.from_bytes(pub[32:], "big"))
        if (q[1] * q[1] - (q[0] ** 3 + _A * q[0] + _B)) % _P != 0:
            return False
        r = int.from_bytes(sig[:32], "big")
        s = int.from_bytes(sig[32:], "big")
        if not (1 <= r < _N and 1 <= s < _N):
            return False
        z = int.from_bytes(hashlib.sha256(message.encode()).digest(), "big")
        w = pow(s, -1, _N)
        point = _ec_add(_ec_mul(z * w % _N, _G), _ec_mul(r * w % _N, q))
        return point is not None and point[0] % _N == r
    except Exception:
        return False


def approval_message(request_id, approval_id, approved):
    return "fire-approve-v1\n%s\n%s\n%s" % (
        request_id, approval_id, "1" if approved else "0")

PROVIDERS = {
    "groq": {"label": "Groq", "base": "https://api.groq.com/openai/v1"},
    "openrouter": {"label": "OpenRouter", "base": "https://openrouter.ai/api/v1"},
    "opencode": {"label": "OpenCode", "base": "https://opencode.ai/zen/v1"},
    # Antigravity uses a Google account login (agy), not an API key that a
    # gateway can reuse. It stays a terminal login for now; the gateway
    # reports that honestly instead of pretending to route it.
    "antigravity": {"label": "Antigravity", "base": None},
}

DANGEROUS = [
    # rm recursive/force in any spelling: -rf, -r -f, --recursive --force
    r"\brm\b[^|;&]*(\s-[a-z]*[rf][a-z]*\b|\s--(recursive|force)\b)",
    r"\bfind\b[^|;&]*\s-(delete|exec\s+rm)\b",
    r"\b(mkfs|fdisk|shred)\b|\bdd\s+if=",
    r"\b(chmod|chown)\b[^|;&]*(\s-[a-z]*R|\s--recursive\b)",
    r"\b(apt|apt-get|dpkg)\s+(remove|purge)\b",
    r"\b(pkill|killall)\b",
    r"\bkill\s+(-9\s+)?-?\d",
    r"\b(curl|wget)\b.*\|\s*(ba)?sh\b",
    r"(>|>>|\btee\b|\bcp\b|\bmv\b|\binstall\b)[^|;&]*/(etc|usr|bin|sbin|root/sandalwood|root/\.hermes|root/\.fire-agent)/",
    r"\b(shutdown|reboot|poweroff)\b",
    r"\b(truncate)\b[^|;&]*\s-s\s*0",
    # Scripted deletion / process control that skips the rm spelling.
    r"\b(python3?|node|perl|ruby)\b.*\b(rmtree|os\.remove|os\.unlink|fs\.rm|unlinkSync|killpg|os\.kill)\b",
    r"/proc/\d+/(environ|mem|fd)\b",
    r"\b(base64|xxd)\b[^|;&]*\|\s*(ba)?sh\b",
]
DANGEROUS_RE = [re.compile(p) for p in DANGEROUS]


def is_dangerous(command):
    return any(p.search(command or "") for p in DANGEROUS_RE)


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


class GatewayError(Exception):
    def __init__(self, message, status=0):
        super().__init__(message)
        self.status = status


def http_json(url, key, payload=None, timeout=None):
    if timeout is None:
        timeout = CONFIG["timeouts"]["provider_seconds"]
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data else "GET")
    req.add_header("Content-Type", "application/json")
    if key:
        req.add_header("Authorization", "Bearer " + key)
    if "opencode.ai" in url:
        # OpenCode Zen free models are gated on the client user agent.
        req.add_header("User-Agent", "opencode/1.17.0")
    try:
        return urllib.request.urlopen(req, timeout=timeout)
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "replace")[:500]
        raise GatewayError(f"HTTP {e.code}: {body}", e.code)
    except Exception as e:
        raise GatewayError(str(e), 0)


def list_models(provider, key):
    info = PROVIDERS.get(provider)
    if not info or not info["base"]:
        raise GatewayError("Provider ini tidak memakai API key gateway.")
    with http_json(info["base"] + "/models", key, timeout=30) as r:
        data = json.loads(r.read().decode())
    return sorted({m.get("id", "") for m in data.get("data", []) if m.get("id")})


# ------------------------------------------------------- app settings
# The agent may read every app setting and change the writable ones, but
# secrets are never part of it: API keys stay encrypted in Android
# Keystore, the bridge token stays on stdin, and the approval private key
# never enters Ubuntu. A change needs the same signed approval card as a
# dangerous command; the Android app then applies and validates it.
SETTING_KEYS = (
    "provider", "model", "fallbackProvider", "fallbackModel",
    "backgroundMode", "workingDirectory",
    "toolTimeoutSeconds", "approvalTimeoutSeconds",
    "providerTimeoutSeconds", "maxSteps",
    "cacheEnabled", "cacheTtlSeconds",
    "allowCommands", "denyCommands", "pluginAllowHashes", "allowedDomains",
)
SECRET_SETTING_WORDS = ("apikey", "api_key", "token", "password",
                        "secret", "keystore", "bridge")


def sanitize_settings(value):
    """Drop anything secret-shaped from a settings snapshot, recursively.
    hasKey booleans survive: knowing a key exists is not the key."""
    if isinstance(value, dict):
        out = {}
        for key, item in value.items():
            low = str(key).lower().replace("-", "_")
            if low != "haskey" and any(w in low for w in SECRET_SETTING_WORDS):
                continue
            if low == "key":
                continue
            out[key] = sanitize_settings(item)
        return out
    if isinstance(value, list):
        return [sanitize_settings(v) for v in value]
    return value


def command_permission(command, settings):
    """Granular command permission from app settings (authoritative).

    Returns 'deny' (blocked outright), 'allow' (user allowlisted it, so
    no approval card), or 'ask' (normal dangerous-command gate). Deny
    always wins over allow. Patterns are regexes the user wrote in
    Pengaturan; invalid ones are ignored, never treated as allow."""
    settings = settings or {}
    for pattern in settings.get("denyCommands") or []:
        try:
            if re.search(str(pattern), command or ""):
                return "deny"
        except re.error:
            continue
    for pattern in settings.get("allowCommands") or []:
        try:
            if re.search(str(pattern), command or ""):
                return "allow"
        except re.error:
            continue
    if network_domain_allowed(command, settings):
        return "allow"
    return "ask"


# Permanent per-domain network permission (user-written in Pengaturan,
# or proposed by the agent through the signed app_settings card). A
# fetch/upload command whose every URL host is on the list skips the
# approval card, including curl|sh from that exact domain — that is
# what "permanent for this domain" means, and the user chose it.
# Anything destructive beyond the fetch itself still needs the card.
_URL_HOST_RE = re.compile(
    r"(?:https?|ftp)://(?:[^/@\s'\"]+@)?([A-Za-z0-9.-]+)", re.I)
_SCP_HOST_RE = re.compile(r"\bgit@([A-Za-z0-9.-]+):")
_NETWORK_CMD_RE = re.compile(
    r"\b(curl|wget)\b|\bgit\s+(clone|pull|fetch|push)\b"
    r"|\bpip3?\s+install\b", re.I)
_PIPE_SHELL_RE = re.compile(r"\|\s*(ba)?sh\b")


def extract_hosts(command):
    hosts = [h.lower().rstrip(".") for h in _URL_HOST_RE.findall(command or "")]
    hosts += [h.lower().rstrip(".") for h in _SCP_HOST_RE.findall(command or "")]
    return hosts


def domain_matches(host, pattern):
    pattern = str(pattern or "").strip().lower().rstrip(".")
    if not pattern or not host:
        return False
    if pattern.startswith("*."):
        return host.endswith(pattern[1:]) and host != pattern[2:]
    return host == pattern


def network_domain_allowed(command, settings):
    allowed = (settings or {}).get("allowedDomains") or []
    if not allowed or not _NETWORK_CMD_RE.search(command or ""):
        return False
    hosts = extract_hosts(command)
    if not hosts:
        return False
    if not all(any(domain_matches(h, p) for p in allowed) for h in hosts):
        return False
    # Destructive parts beyond fetching from the allowed domain
    # (rm -rf, mkfs, writing system paths, ...) still need the card.
    rest = _PIPE_SHELL_RE.sub("", command or "")
    return not is_dangerous(rest)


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
def _catalog_source(body):
    return body.strip() + "\n"


PLUGIN_CATALOG = {
    "halo": {
        "file": "halo.py",
        "description": "Menyapa nama dari input JSON (contoh plugin).",
        "source": _catalog_source("""
# Contoh plugin Python: menyapa nama dari input JSON.
import json
import sys

raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
try:
    data = json.loads(raw)
except Exception:
    data = {"input": raw}
nama = data.get("nama") or data.get("name") or "Arif"
print(json.dumps({
    "ok": True,
    "pesan": "Halo, %s! Plugin contoh Fire Agent jalan." % nama,
    "input": data,
}, ensure_ascii=False))
"""),
    },
    "waktu": {
        "file": "waktu.sh",
        "description": "Waktu Ubuntu dan folder kerja sekarang.",
        "source": _catalog_source("""
# Contoh plugin shell: melaporkan waktu dan folder kerja Ubuntu.
printf '{"ok":true,"waktu":"%s","folder":"%s"}\n' "$(date -Is)" "$PWD"
"""),
    },
    "teks": {
        "file": "teks.py",
        "description": "Hitung kata/karakter/baris dan buat slug dari teks.",
        "source": _catalog_source("""
# Plugin teks: hitung kata, karakter, baris; buat slug.
import json
import re
import sys

raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
try:
    data = json.loads(raw)
    teks = str(data.get("teks") or data.get("text") or "")
except Exception:
    teks = raw
slug = re.sub(r"[^a-z0-9]+", "-", teks.lower()).strip("-")[:80]
print(json.dumps({
    "ok": True, "kata": len(teks.split()), "karakter": len(teks),
    "baris": teks.count(chr(10)) + (1 if teks else 0), "slug": slug,
}, ensure_ascii=False))
"""),
    },
    "json_rapi": {
        "file": "json_rapi.py",
        "description": "Periksa JSON, rapikan atau padatkan, daftar kuncinya.",
        "source": _catalog_source("""
# Plugin JSON: periksa, rapikan/padatkan, daftar kunci tingkat atas.
import json
import sys

raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
try:
    data = json.loads(raw)
    isi = data.get("json", data) if isinstance(data, dict) else data
    if isinstance(isi, str):
        isi = json.loads(isi)
    padat = bool(data.get("padat")) if isinstance(data, dict) else False
    hasil = (json.dumps(isi, ensure_ascii=False, separators=(",", ":"))
             if padat else json.dumps(isi, ensure_ascii=False, indent=2))
    print(json.dumps({
        "ok": True, "valid": True,
        "kunci": sorted(isi) if isinstance(isi, dict) else [],
        "hasil": hasil[:8000],
    }, ensure_ascii=False))
except Exception as e:
    print(json.dumps({"ok": False, "valid": False, "error": str(e)},
                     ensure_ascii=False))
"""),
    },
    "hitung": {
        "file": "hitung.py",
        "description": "Hitung ekspresi aritmetika aman (+ - * / % ** kurung).",
        "source": _catalog_source("""
# Plugin hitung: aritmetika aman lewat AST, tanpa eval bebas.
import ast
import json
import operator
import sys

OPS = {ast.Add: operator.add, ast.Sub: operator.sub,
       ast.Mult: operator.mul, ast.Div: operator.truediv,
       ast.FloorDiv: operator.floordiv, ast.Mod: operator.mod,
       ast.Pow: operator.pow, ast.USub: operator.neg,
       ast.UAdd: operator.pos}

def nilai(node):
    if isinstance(node, ast.Expression):
        return nilai(node.body)
    if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)):
        return node.value
    if isinstance(node, ast.BinOp) and type(node.op) in OPS:
        if isinstance(node.op, ast.Pow) and abs(nilai(node.right)) > 1000:
            raise ValueError("pangkat terlalu besar")
        return OPS[type(node.op)](nilai(node.left), nilai(node.right))
    if isinstance(node, ast.UnaryOp) and type(node.op) in OPS:
        return OPS[type(node.op)](nilai(node.operand))
    raise ValueError("ekspresi tidak diizinkan")

raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
try:
    data = json.loads(raw)
    ekspresi = str(data.get("ekspresi") or data.get("expression") or "")
except Exception:
    ekspresi = raw
try:
    hasil = nilai(ast.parse(ekspresi, mode="eval"))
    print(json.dumps({"ok": True, "ekspresi": ekspresi, "hasil": hasil},
                     ensure_ascii=False))
except Exception as e:
    print(json.dumps({"ok": False, "ekspresi": ekspresi,
                      "error": str(e)}, ensure_ascii=False))
"""),
    },
    "file_ringkas": {
        "file": "file_ringkas.py",
        "description": "Ringkasan file workspace: jumlah, total ukuran, terbesar.",
        "source": _catalog_source("""
# Plugin file: ringkasan isi /root/workspace (hanya baca).
import json
import os
import sys

raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
try:
    data = json.loads(raw)
except Exception:
    data = {}
akar = os.path.realpath(str(data.get("folder") or "/root/workspace"))
if not (akar == "/root/workspace" or akar.startswith("/root/workspace/")):
    print(json.dumps({"ok": False,
                      "error": "folder harus di dalam /root/workspace"},
                     ensure_ascii=False))
    raise SystemExit
berkas = []
for dirpath, dirnames, filenames in os.walk(akar):
    dirnames[:] = [d for d in dirnames if not os.path.islink(
        os.path.join(dirpath, d))]
    for nama in filenames:
        jalur = os.path.join(dirpath, nama)
        if os.path.islink(jalur):
            continue
        try:
            berkas.append((os.path.getsize(jalur),
                           os.path.relpath(jalur, akar)))
        except OSError:
            pass
berkas.sort(reverse=True)
print(json.dumps({
    "ok": True, "folder": akar, "jumlahFile": len(berkas),
    "totalBytes": sum(b[0] for b in berkas),
    "terbesar": [{"file": b[1], "bytes": b[0]} for b in berkas[:10]],
}, ensure_ascii=False))
"""),
    },
}


def catalog_entry(name):
    entry = PLUGIN_CATALOG.get(str(name or "").strip().lower())
    if entry is None:
        return None
    digest = hashlib.sha256(entry["source"].encode()).hexdigest()
    return dict(entry, name=str(name).strip().lower(), sha256=digest)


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
            "installed": current is not None,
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


def cache_lookup(routes, messages, config):
    cache = config.get("cache", {})
    if not cache.get("enabled") or cache.get("ttl_seconds", 0) <= 0:
        return None
    if any(m.get("role") == "tool" for m in messages):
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
                request.get("messages") or [])),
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
_MEMORY_LOCK = threading.Lock()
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
        tmp = MEMORY_PATH + ".tmp"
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
    except Exception:
        pass
    return []


def save_schedules(schedules):
    with _SCHEDULE_LOCK:
        os.makedirs(os.path.dirname(SCHEDULES_PATH) or ".", exist_ok=True)
        tmp = SCHEDULES_PATH + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(schedules, f, ensure_ascii=False, indent=2)
        os.replace(tmp, SCHEDULES_PATH)
    return schedules


def schedule_next_run(schedule, after=None):
    """Next epoch run time for an interval or daily schedule."""
    after = int(after if after is not None else time.time())
    daily = str(schedule.get("dailyTime", "") or "")
    match = re.match(r"^([01]\d|2[0-3]):([0-5]\d)$", daily)
    if match:
        local = time.localtime(after)
        candidate = time.mktime((
            local.tm_year, local.tm_mon, local.tm_mday,
            int(match.group(1)), int(match.group(2)), 0,
            0, 0, -1))
        if candidate <= after:
            candidate += 86400
        return int(candidate)
    interval = _clamp_int(schedule.get("intervalMinutes"), 60, 5, 10080)
    return after + interval * 60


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
        if daily and not re.match(r"^([01]\d|2[0-3]):([0-5]\d)$", daily):
            return "dailyTime harus format HH:MM, contoh 08:00."
        if not daily:
            try:
                interval = int(interval)
            except Exception:
                return ("Jadwal perlu intervalMinutes (5-10080) atau "
                        "dailyTime HH:MM.")
            if not 5 <= interval <= 10080:
                return "intervalMinutes harus 5-10080."
        if len(schedules) >= 20:
            return "Maksimal 20 jadwal; hapus yang tidak dipakai dulu."
        when = ("tiap hari %s" % daily) if daily else (
            "tiap %d menit" % interval)
        refusal = ask_approval(
            run, emit, "Buat jadwal berulang %s: %s — %s"
            % (when, title, prompt[:200]))
        if refusal:
            return refusal
        schedule = {
            "id": uuid.uuid4().hex[:12], "title": title, "prompt": prompt,
            "intervalMinutes": None if daily else interval,
            "dailyTime": daily or None, "enabled": True,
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
ANDROID_UI_ACTIONS = ("status", "screenshot", "tree", "tap_text",
                      "tap", "swipe", "type_text", "global", "open_app")
ANDROID_UI_GLOBALS = ("back", "home", "recents", "notifications",
                      "quick_settings")
PENDING_ANDROID_UI = {}
_ANDROID_UI_LOCK = threading.Lock()


def _ui_coord(value, name):
    try:
        number = float(value)
    except Exception:
        return None, "%s harus angka 0-1000 (koordinat relatif layar)." % name
    if not 0 <= number <= 1000:
        return None, "%s harus 0-1000 (koordinat relatif layar)." % name
    return number, None


def validate_android_ui(args):
    """Normalize one android_ui request or explain why it is invalid.
    Returns (clean_args, approval_text, log_text); clean_args is None
    when invalid and approval_text holds the refusal for the model."""
    action = str(args.get("action", "status")).lower()
    if action not in ANDROID_UI_ACTIONS:
        return None, ("Action android_ui tidak dikenal: %s. Pilihan: %s"
                      % (action, ", ".join(ANDROID_UI_ACTIONS))), ""
    clean = {"action": action}
    delay = _clamp_int(args.get("delaySeconds"), 0, 0, 10)
    if delay:
        clean["delaySeconds"] = delay
    delay_text = (" sesudah jeda %d detik (beri waktu pindah aplikasi)"
                  % delay) if delay else ""
    if action == "status":
        return clean, "", ""
    if action == "screenshot":
        text = ("Ambil screenshot layar HP sekarang%s dan simpan ke "
                "/root/workspace/screenshots/." % delay_text)
        return clean, text, "screenshot layar HP"
    if action == "tree":
        text = ("Baca teks dan tombol yang tampil di layar HP "
                "sekarang%s (kolom password disembunyikan)."
                % delay_text)
        return clean, text, "baca isi layar HP"
    if action == "tap_text":
        target = str(args.get("text", "")).strip()[:200]
        if not target:
            return None, "tap_text perlu text tombol/label yang diketuk.", ""
        clean["text"] = target
        return clean, ("Ketuk elemen layar berlabel %r%s."
                       % (target, delay_text)), "ketuk elemen layar"
    if action in ("tap", "swipe"):
        keys = (("x", "y") if action == "tap"
                else ("x1", "y1", "x2", "y2"))
        for key in keys:
            value, error = _ui_coord(args.get(key), key)
            if error:
                return None, error, ""
            clean[key] = value
        if action == "tap":
            return clean, ("Ketuk layar di titik relatif (%g, %g) dari "
                           "1000x1000%s."
                           % (clean["x"], clean["y"], delay_text)), \
                "ketuk layar"
        clean["durationMs"] = _clamp_int(args.get("durationMs"), 300,
                                         50, 3000)
        return clean, ("Geser layar dari (%g, %g) ke (%g, %g)%s."
                       % (clean["x1"], clean["y1"], clean["x2"],
                          clean["y2"], delay_text)), "geser layar"
    if action == "type_text":
        text = str(args.get("text", ""))
        if not text:
            return None, "type_text perlu text yang diketik.", ""
        if len(text) > 2000:
            return None, "type_text maksimal 2000 karakter sekali jalan.", ""
        clean["text"] = text
        clean["replace"] = bool(args.get("replace"))
        shown = text if len(text) <= 300 else text[:300] + "…"
        return clean, ("Ketik teks ini ke kolom yang sedang fokus%s: %r"
                       % (" (mengganti isi lama)" if clean["replace"]
                          else "", shown)), \
            "ketik teks %d karakter ke layar" % len(text)
    if action == "global":
        target = str(args.get("target", "")).lower()
        if target not in ANDROID_UI_GLOBALS:
            return None, ("global perlu target salah satu: %s"
                          % ", ".join(ANDROID_UI_GLOBALS)), ""
        clean["target"] = target
        labels = {"back": "Kembali (Back)", "home": "Home",
                  "recents": "aplikasi terakhir (Recents)",
                  "notifications": "panel notifikasi",
                  "quick_settings": "panel pengaturan cepat"}
        return clean, ("Tekan tombol sistem %s%s."
                       % (labels[target], delay_text)), \
            "tombol sistem " + target
    if action == "open_app":
        package = str(args.get("package", "")).strip()
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+",
                            package):
            return None, ("open_app perlu package aplikasi yang valid, "
                          "contoh com.whatsapp."), ""
        clean["package"] = package
        return clean, ("Buka aplikasi %s di HP%s."
                       % (package, delay_text)), "buka aplikasi " + package
    return None, "Action android_ui tidak dikenal: " + action, ""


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
_CODE_EXTS = {
    ".php", ".py", ".js", ".jsx", ".ts", ".tsx", ".kt", ".kts", ".java",
    ".html", ".htm", ".css", ".scss", ".json", ".yaml", ".yml", ".toml",
    ".sh", ".xml", ".sql", ".vue", ".rb", ".go", ".rs", ".c", ".cpp",
}
_MUTATING_RE = [re.compile(p, re.I) for p in (
    r"(^|[;&|]\s*)(cp|mv|install|mkdir|touch|ln)\b",
    r"\b(sed\s+-i|perl\s+-[a-z]*pi|tee\b)",
    r"(?<![0-9<>])>>?\s*[^&\s]",
    r"\b(composer\s+(create-project|require|install|update)"
    r"|npm\s+(install|ci|create)|yarn\s+add|pnpm\s+(add|install)"
    r"|pip3?\s+install|apt(-get)?\s+install"
    r"|php\s+artisan\s+(make:|migrate|db:seed)"
    r"|git\s+(apply|checkout|clone|pull|merge|rebase|commit)"
    r"|laravel\s+new)\b",
    r"\b(python3?|node)\b.*\b(open\([^)]*['\"][wa]|writeFile|write_text)\b",
)]
_FUNCTIONAL_VERIFY_RE = [re.compile(p, re.I) for p in (
    r"\b(pytest|unittest|phpunit|jest|vitest|mocha)\b",
    r"\b(gradle|gradlew|mvn|make|cargo|go)\b[^;&|]*\b(test|build|check|lint)\b",
    r"\bnpm\s+(test|run\s+(test|build|lint|check))\b",
    r"\bphp\s+artisan\s+(--version|route:list|test)\b",
    r"\bphp\s+-l\b",
    r"\bpython3?\s+-m\s+(py_compile|unittest|pytest)\b",
    r"\bnode\s+--check\b",
    r"\bcomposer\s+(validate|test)\b",
    r"\bcurl\b[^;&|]*https?://(127\.0\.0\.1|localhost)",
    r"\b(php|python3?|node|ruby)\s+(-v|--version|version)\b",
    r"\b(composer|npm|git)\s+--version\b",
)]
_REREAD_VERIFY_RE = [re.compile(p, re.I) for p in (
    r"(^|[;&|]\s*)(cat|head|tail|grep|rg|ls|stat|sha256sum|md5sum|wc)\b",
    r"\bgit\s+(diff|status)\b",
)]


def _is_code_target(target):
    return os.path.splitext(str(target).split(" ")[0])[1].lower() in _CODE_EXTS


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


def command_mutates(command):
    return any(p.search(command or "") for p in _MUTATING_RE)


def command_verification_kind(command):
    if any(p.search(command or "") for p in _FUNCTIONAL_VERIFY_RE):
        return "functional"
    if any(p.search(command or "") for p in _REREAD_VERIFY_RE):
        return "reread"
    return ""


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
                with open(entry.get("logPath", ""), encoding="utf-8",
                          errors="replace") as f:
                    return f.read()[-8000:] or "(log kosong)"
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
        if permission == "deny":
            return ("Perintah ini ada di daftar larangan pengguna dan "
                    "tidak dijalankan.")
        if is_dangerous(command) and permission != "allow":
            refusal = ask_approval(run, emit, command)
            if refusal:
                return refusal
        os.makedirs(PROCESS_LOG_DIR, exist_ok=True)
        os.makedirs(run.workspace, exist_ok=True)
        entry_id = uuid.uuid4().hex[:12]
        log_path = os.path.join(PROCESS_LOG_DIR, name + ".log")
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
            "stale": age_days >= 14})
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


def run_skill(args):
    action = str(args.get("action", "list")).lower()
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
    if path_policy(path, write=True, workspace=run.workspace) == "deny":
        return "Checkpoint menunjuk jalur terlindungi; restore ditolak."
    # No extra approval card here (Arif: next features should not
    # focus on permissions); protected paths above still refuse.
    try:
        if meta.get("existed") is True:
            os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
            shutil.copyfile(os.path.join(folder, "file"), path)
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


def compress_messages(messages, max_chars=70000):
    """Deterministic context compression: older turns become a bounded
    extractive summary, the newest turns stay verbatim. No extra model
    call, so it costs no quota on the phone."""
    def size(items):
        return sum(len(json.dumps(item, ensure_ascii=False, default=str))
                   for item in items)
    if size(messages) <= max_chars or len(messages) <= 14:
        return messages
    system = messages[:1] if messages and \
        messages[0].get("role") == "system" else []
    rest = messages[len(system):]
    tail = rest[-12:]
    while tail and tail[0].get("role") == "tool":
        tail = tail[1:]
    older = rest[:len(rest) - len(tail)]
    lines = []
    for message in older:
        content = message.get("content") or ""
        if not isinstance(content, str):
            content = json.dumps(content, ensure_ascii=False, default=str)
        content = redact_log(content).replace("\n", " ").strip()
        if content:
            lines.append("- %s: %s" % (message.get("role", "?"),
                                       content[:240]))
    summary = ("[Ringkasan konteks terkompresi oleh mesin; %d pesan lama "
               "dipadatkan, pesan terbaru tetap utuh]\n%s"
               % (len(older), "\n".join(lines)[:6000]))
    compressed_tail = []
    for message in tail:
        item = dict(message)
        if isinstance(item.get("content"), str) \
                and len(item["content"]) > 8000:
            item["content"] = item["content"][:8000] + "\n…[dipotong mesin]"
        compressed_tail.append(item)
    return system + [{"role": "user", "content": summary}] + compressed_tail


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
                        "description+content, archive removes it from "
                        "the index, curator archives skills unused "
                        "for 30 days and reports stale ones."),
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string",
                       "enum": ["list", "read", "write", "archive",
                                "curator"]},
            "name": {"type": "string"},
            "description": {"type": "string"},
            "content": {"type": "string"}},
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

    def begin_approval(self, approval_id, description=""):
        self.approvals[approval_id] = [threading.Event(), False]
        # Registry the app can poll (POST /approvals): the approval
        # dialog must not depend on one SSE event reaching the UI.
        # On the phone the card was reported missing while the run
        # waited, with no way to tell whether the event was lost,
        # the app was still on the old version, or the tool was
        # never called. Polling closes the lost-event hole.
        with _PENDING_LOCK:
            PENDING_APPROVALS[approval_id] = {
                "requestId": self.request_id, "id": approval_id,
                "command": description, "since": int(time.time())}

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

    def decide(self, approval_id, approved):
        slot = self.approvals.get(approval_id)
        if slot:
            slot[1] = bool(approved)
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
PENDING_APPROVALS = {}
_PENDING_LOCK = threading.Lock()


def pending_approvals():
    with _PENDING_LOCK:
        return sorted(PENDING_APPROVALS.values(),
                      key=lambda p: p["since"])


def _merge_tool_call(tool_calls, tc, index_hint=0):
    """Merge one streamed tool-call fragment into the slot table.

    Providers disagree on shape: delta.tool_calls fragments, a whole
    message.tool_calls in the final chunk, legacy function_call, and
    arguments as a dict instead of a JSON string all occur in the
    wild. Dropping any of them looks exactly like "the agent never
    runs commands" on the phone, so every shape lands here."""
    if not isinstance(tc, dict):
        return
    fn = tc.get("function") if isinstance(tc.get("function"), dict) else tc
    index = tc.get("index", index_hint)
    if not isinstance(index, int):
        index = index_hint
    slot = tool_calls.setdefault(index, {"id": "", "name": "",
                                         "arguments": ""})
    if tc.get("id"):
        slot["id"] = str(tc["id"])
    name = fn.get("name") or ""
    if name:
        # A whole-message call repeats the full name; fragments append.
        if slot["name"] and name.startswith(slot["name"]):
            slot["name"] = name
        elif name not in slot["name"]:
            slot["name"] += name
    arguments = fn.get("arguments")
    if arguments is None:
        arguments = fn.get("parameters")
    if isinstance(arguments, (dict, list)):
        slot["arguments"] = json.dumps(arguments, ensure_ascii=False)
    elif arguments:
        text = str(arguments)
        if slot["arguments"] and text.startswith(slot["arguments"]):
            slot["arguments"] = text
        else:
            slot["arguments"] += text


def stream_completion(route, messages, emit, tools=None, tool_choice=None):
    """One provider call, streaming. Returns (text, tool_calls)."""
    provider, model, key = route["provider"], route["model"], route.get("key", "")
    info = PROVIDERS.get(provider)
    if not info or not info["base"]:
        raise GatewayError(
            "Antigravity memakai login akun Google lewat Terminal (agy); "
            "gateway belum bisa memakai tokennya. Pilih Groq, OpenRouter, atau OpenCode.")
    payload = {"model": model, "messages": messages,
               "tools": tools if tools is not None else TOOLS, "stream": True}
    if tool_choice:
        payload["tool_choice"] = tool_choice
    text_parts = []
    tool_calls = {}
    finish_reason = ""
    plain_body = []
    with http_json(info["base"] + "/chat/completions", key, payload) as r:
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
                return transport(route, messages, tracking_emit, tools,
                                 tool_choice)
            if arity == 4:
                return transport(route, messages, tracking_emit, tools)
            return transport(route, messages, tracking_emit)
        except GatewayError as e:
            last = e
            retryable = e.status in (0, 408, 429) or e.status >= 500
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
    raise last or GatewayError("Tidak ada rute provider.")


def ask_approval(run, emit, description, log_description=None):
    """Approval card round-trip. Returns None when approved, else the
    tool result text explaining the refusal to the model. The card
    shows `description` in full; the log gets `log_description` when
    the full text must not be persisted (typed text, screen content)."""
    approval_id = uuid.uuid4().hex
    log_approval("diminta: " + (log_description or description))
    run.begin_approval(approval_id, description)
    emit({"type": "approval", "id": approval_id, "command": description})
    approved, timed_out = run.wait_approval(approval_id)
    if approved and not run.stopped.is_set():
        log_approval("disetujui pengguna")
        emit({"type": "note", "text": "Disetujui pengguna."})
        return None
    if timed_out and not run.stopped.is_set():
        log_approval("waktu habis; tidak dijalankan")
        emit({"type": "note",
              "text": "Waktu persetujuan habis; tidak dijalankan."})
        return ("Waktu persetujuan habis; tidak dijalankan. "
                "Tanyakan pengguna lagi bila ini masih perlu.")
    log_approval("ditolak atau dihentikan")
    return "Pengguna menolak. Jangan jalankan; jelaskan pilihan lain."


def build_tool_env(run, env_extra=None):
    env = dict(os.environ)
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
    # Nothing secret rides into tool/plugin processes.
    for name in list(env):
        if any(w in name.upper() for w in
               ("TOKEN", "API_KEY", "PASSWORD", "SECRET")):
            env.pop(name, None)
    if env_extra:
        env.update(env_extra)
    return env


def run_subprocess_result(argv, run, input_text=None, env_extra=None):
    """Returns (text, returncode). The verification ledger needs the
    real exit code: a test command that printed nicely but failed is
    not evidence."""
    proc = None
    timeout = run.config["timeouts"]["tool_seconds"]
    try:
        os.makedirs(run.workspace, exist_ok=True)
        proc = subprocess.Popen(
            argv, cwd=run.workspace, env=build_tool_env(run, env_extra),
            stdin=subprocess.PIPE if input_text is not None else None,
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
            proc.communicate()
            return ("Perintah melewati batas %d detik dan dihentikan."
                    % timeout, None)
        if run.stopped.is_set():
            return "Dihentikan pengguna.", proc.returncode
        return (((out or "").strip()
                 or f"(selesai, kode keluar {proc.returncode})")[-8000:],
                proc.returncode)
    except Exception as e:
        return f"Gagal menjalankan: {e}", None
    finally:
        if run.process is proc:
            run.process = None


def run_subprocess(argv, run, input_text=None, env_extra=None):
    return run_subprocess_result(argv, run, input_text, env_extra)[0]


SETTING_ALIASES = {
    "mode": "backgroundMode",
    "background": "backgroundMode",
    "working_directory": "workingDirectory",
    "workdir": "workingDirectory",
    "timeout": "toolTimeoutSeconds",
    "toolTimeout": "toolTimeoutSeconds",
    "tool_timeout": "toolTimeoutSeconds",
    "approvalTimeout": "approvalTimeoutSeconds",
    "providerTimeout": "providerTimeoutSeconds",
    "max_steps": "maxSteps",
    "cache": "cacheEnabled",
    "cacheTtl": "cacheTtlSeconds",
    "fallback_provider": "fallbackProvider",
    "fallback_model": "fallbackModel",
    "background_mode": "backgroundMode",
    "tool_timeout_seconds": "toolTimeoutSeconds",
    "approval_timeout_seconds": "approvalTimeoutSeconds",
    "provider_timeout_seconds": "providerTimeoutSeconds",
    "maxStepsLimit": "maxSteps",
    "cache_enabled": "cacheEnabled",
    "cache_ttl_seconds": "cacheTtlSeconds",
    "cache_ttl": "cacheTtlSeconds",
    "cacheTTLSeconds": "cacheTtlSeconds",
    "ttl_seconds": "cacheTtlSeconds",
    "allow_commands": "allowCommands",
    "deny_commands": "denyCommands",
    "plugin_allow_hashes": "pluginAllowHashes",
    "allowed_domains": "allowedDomains",
    "domains": "allowedDomains",
    "domainAllowlist": "allowedDomains",
}


def normalize_setting(key, value):
    """Map the names an agent naturally tries onto the real writable
    keys. Returns (key, value); unknown keys pass through so the error
    message can list the real ones."""
    key = SETTING_ALIASES.get(str(key or ""), str(key or ""))
    if key == "backgroundMode" and isinstance(value, str):
        low = value.strip().lower()
        if low in ("background", "latar belakang", "latar"):
            value = True
        elif low in ("chat", "foreground", "depan"):
            value = False
    return key, value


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
        shown = json.dumps(value, ensure_ascii=False)[:300]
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
            "Jalankan plugin %s (%s, sha256 %s…) dengan input: %s"
            % (stem, plugin["file"], plugin["sha256"][:12],
               raw_input[:200]))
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
TOOL_NAME_ALIASES = {
    "bash": "terminal", "shell": "terminal", "run_command": "terminal",
    "execute_command": "terminal", "exec": "terminal",
    "run_shell": "terminal", "command": "terminal",
    "read": "read_file", "cat_file": "read_file", "open_file": "read_file",
    "write": "write_file", "create_file": "write_file",
    "save_file": "write_file",
    "edit": "edit_file", "patch": "edit_file", "patch_file": "edit_file",
    "replace_in_file": "edit_file",
    "delete": "delete_file", "remove_file": "delete_file",
    "rm_file": "delete_file", "unlink": "delete_file",
    "list": "list_files", "ls": "list_files", "list_dir": "list_files",
    "list_directory": "list_files",
    "search": "search_files", "grep": "search_files",
    "search_file": "search_files", "find_files": "search_files",
}
TOOL_REQUIRED = {
    "terminal": ("command",), "read_file": ("path",),
    "write_file": ("path", "content"), "edit_file": ("path", "old_text",
                                                     "new_text"),
    "delete_file": ("path",), "search_files": ("query",),
    "session_search": ("query",), "notify": ("text",),
}


def normalize_tool_call(name, args):
    """Canonical (name, args) or an explicit retryable error string
    as the second element's marker: returns (name, args, error)."""
    name = TOOL_NAME_ALIASES.get(str(name or "").strip(),
                                str(name or "").strip())
    if isinstance(args, str):
        try:
            args = json.loads(args or "{}")
        except ValueError:
            return name, {}, ("Argumen tool %s bukan JSON objek yang "
                              "valid; panggil ulang tool ini dengan "
                              "argumen JSON yang benar." % name)
    if not isinstance(args, dict):
        return name, {}, ("Argumen tool %s wajib objek JSON; panggil "
                          "ulang dengan argumen yang benar." % name)
    # Aliases are context-aware: "text" is write_file content but
    # notify/todo text in its own right, "target" is an android_ui
    # enum, and stealing either broke those tools.
    file_tools = {"read_file", "write_file", "edit_file",
                  "delete_file", "list_files", "search_files"}
    normalized = {}
    for key, value in args.items():
        canonical = key
        if key in ("file_path", "filepath", "filename", "file",
                   "directory", "dir", "folder") and name in file_tools:
            canonical = "path"
        elif key == "target" and name in file_tools:
            canonical = "path"
        elif key in ("text", "data", "body") and name == "write_file":
            canonical = "content"
        elif key in ("cmd", "shell_command", "script") and \
                name in ("terminal", "process"):
            canonical = "command"
        elif key in ("old", "old_string", "search_text", "pattern",
                     "keyword") and name == "edit_file":
            canonical = "old_text"
        elif key in ("new", "new_string", "replacement") and \
                name == "edit_file":
            canonical = "new_text"
        elif key in ("pattern", "keyword") and \
                name in ("search_files", "session_search"):
            canonical = "query"
        if canonical not in normalized:
            normalized[canonical] = value
    if name == "terminal" and isinstance(normalized.get("command"), list):
        normalized["command"] = " ".join(
            str(part) for part in normalized["command"])
    for required in TOOL_REQUIRED.get(name, ()):
        value = normalized.get(required)
        if value is None or (isinstance(value, str) and not value.strip()
                             and required != "content"):
            return name, normalized, (
                "Argumen wajib '%s' untuk tool %s belum diisi; "
                "panggil ulang tool ini sekarang dengan argumen "
                "lengkap. Jangan mengklaim pekerjaan selesai tanpa "
                "hasil tool." % (required, name))
    return name, normalized, ""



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
        return run_skill(args)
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
    if name == "terminal":
        command = args.get("command", "")
        emit({"type": "tool", "text": "$ " + command})
        permission = command_permission(command, run.settings)
        if permission == "deny":
            log_event("izin", "perintah ditolak daftar larangan: " + command)
            return ("Perintah ini ada di daftar larangan pengguna "
                    "(Pengaturan > Agent & konfigurasi) dan tidak dijalankan.")
        if is_dangerous(command) and permission != "allow":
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
                run, emit, "Tulis file di luar workspace: %s (%d karakter)"
                % (path, len(content)))
            if refusal:
                return refusal
        resolved = _resolved(path, run.workspace)
        make_checkpoint(run, resolved)
        try:
            os.makedirs(os.path.dirname(resolved) or ".", exist_ok=True)
            with open(resolved, "w", encoding="utf-8") as f:
                f.write(content)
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
            with open(resolved, "w", encoding="utf-8") as f:
                f.write(content.replace(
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
    for key in ("action", "name", "id", "query", "text", "title", "command",
                "port"):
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
    result = arg_error or _run_tool_inner(name, args, run, emit)
    text = str(result or "")
    failed = text.startswith((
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
_ACTION_RE = re.compile(
    r"\b(buat(kan)?|bikin(kan)?|create|edit|ubah(kan)?|ganti(kan)?|"
    r"hapus(kan)?|delete|remove|tulis(kan)?|write|jalankan|run|"
    r"install|pasang(kan)?|download|unduh|cek|periksa|check|baca|"
    r"read|tampilkan|list|serve|perbaiki|fix|tambah(kan)?|add|"
    r"rename|pindah(kan)?|salin|copy|build|uji|test|restart|"
    r"hentikan|stop|mulai|start|deploy|upload|unggah|kirim(kan)?|"
    r"buatkan|kerjakan|lakukan|eksekusi|execute)\b", re.IGNORECASE)
_CLAIM_RE = re.compile(
    r"(selesai|sudah\s+(dibuat|ditulis|diedit|dihapus|diinstall|"
    r"terinstall|dijalankan|jadi|aktif|berhasil|terverifikasi)|"
    r"sudah\s+saya\s+(buat|edit|hapus|jalankan|install|tulis|"
    r"perbaiki)|berhasil\s+(dibuat|ditulis|diedit|dihapus|"
    r"diinstall|dijalankan)|proyek\s+(sudah\s+)?jadi|"
    r"landing\s+page[^.]*aktif|terverifikasi|"
    r"file[^.]*sudah\s+(ada|jadi|tertulis))", re.IGNORECASE)


def request_needs_tools(messages):
    """True when the last user turn asks for an action on the phone,
    as opposed to a pure question the model can answer from text."""
    for message in reversed(messages or []):
        if message.get("role") != "user":
            continue
        content = str(message.get("content") or "")
        if content.startswith("[Verifikasi wajib") or \
                content.startswith("[Mesin:"):
            continue
        return bool(_ACTION_RE.search(content))
    return False


def answer_claims_done(text):
    return bool(_CLAIM_RE.search(text or ""))


def parse_text_tool_calls(text, valid_names):
    """Tool calls some models emit as text instead of the API field
    (<tool_call>{...}</tool_call>, Qwen-style function tags, DeepSeek
    DSML invokes). Only names in the real tool list are returned, and
    they run through the same run_tool path with the same approvals,
    so a textual call gains no extra power."""
    calls, cleaned = [], text or ""
    patterns = [
        re.compile(r"<tool_call>\s*(\{.*?\})\s*</tool_call>",
                   re.DOTALL),
        re.compile(r"```(?:tool_call|tool|function_call)\s*\n"
                   r"(\{.*?\})\s*```", re.DOTALL),
    ]
    for pattern in patterns:
        for match in pattern.finditer(cleaned):
            try:
                data = json.loads(match.group(1))
            except ValueError:
                continue
            name = TOOL_NAME_ALIASES.get(
                str(data.get("name") or ""), str(data.get("name") or ""))
            if name not in valid_names:
                continue
            arguments = data.get("arguments", data.get("parameters", {}))
            if not isinstance(arguments, str):
                arguments = json.dumps(arguments, ensure_ascii=False)
            calls.append({"id": uuid.uuid4().hex, "name": name,
                          "arguments": arguments})
        if calls:
            cleaned = pattern.sub("", cleaned).strip()
            return calls, cleaned
    # Qwen-style: <tool_call><function=terminal><parameter=command>ls
    qwen = re.compile(
        r"<tool_call>\s*<function=([\w-]+)>(.*?)</function>\s*"
        r"</tool_call>", re.DOTALL)
    for match in qwen.finditer(cleaned):
        name = TOOL_NAME_ALIASES.get(match.group(1), match.group(1))
        if name not in valid_names:
            continue
        arguments = {}
        for param in re.finditer(
                r"<parameter=([\w-]+)>(.*?)</parameter>",
                match.group(2), re.DOTALL):
            arguments[param.group(1)] = param.group(2).strip()
        calls.append({"id": uuid.uuid4().hex, "name": name,
                      "arguments": json.dumps(arguments,
                                              ensure_ascii=False)})
    if calls:
        return calls, qwen.sub("", cleaned).strip()
    # DeepSeek DSML invokes.
    dsml = re.compile(
        r"<[^>]*DSML[^>]*invoke\s+name=\"([\w-]+)\"[^>]*>(.*?)"
        r"</[^>]*DSML[^>]*invoke>", re.DOTALL)
    for match in dsml.finditer(cleaned):
        name = TOOL_NAME_ALIASES.get(match.group(1), match.group(1))
        if name not in valid_names:
            continue
        arguments = {}
        for param in re.finditer(
                r"<[^>]*DSML[^>]*parameter\s+name=\"([\w-]+)\""
                r"[^>]*>(.*?)</[^>]*DSML[^>]*parameter>",
                match.group(2), re.DOTALL):
            arguments[param.group(1)] = param.group(2).strip()
        calls.append({"id": uuid.uuid4().hex, "name": name,
                      "arguments": json.dumps(arguments,
                                              ensure_ascii=False)})
    if calls:
        return calls, dsml.sub("", cleaned).strip()
    return [], cleaned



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
_MEMORY_REVIEW_PROMPT = """You are the memory reviewer for Fire Agent, an agent living in Ubuntu on the user's Android phone. A chat turn just finished. Decide what, if anything, is worth remembering across sessions.

Save only durable facts:
- "user": who the user is, their preferences, working style, standing rules they stated. Goes to USER.md.
- "memory": environment/project facts, conventions, verified outcomes, lessons from mistakes. Goes to MEMORY.md.
- "task"/"step": the ongoing task and where it stands, only if work is clearly in progress.

Never save: secrets, API keys, passwords, tokens; one-off or transient detail; greetings; anything already in the existing memory below; and never an assistant claim that no tool result in the turn verified. Prefer saving nothing over saving noise. Each entry is one short factual sentence in the user's language, no bullet marker.

Reply with ONLY a JSON object, no prose:
{"memory": [], "user": [], "task": "", "step": ""}
"""
_TRIVIAL_RE = re.compile(
    r"^\s*(halo+|hai+|hi+|hello+|hei+|pagi|siang|sore|malam|"
    r"makasih|terima kasih|thanks|ok+e?|siap|ya+|iya+|lanjut|"
    r"sudah\??|belum|test|tes|ping)[\s!.?]*$", re.IGNORECASE)
_REMEMBER_RE = re.compile(
    r"\b(ingat|catat|remember|jangan lupa|simpan ke memory|"
    r"mulai sekarang|selalu|jangan pernah)\b", re.IGNORECASE)


def _last_user_text(messages):
    for message in reversed(messages or []):
        if message.get("role") != "user":
            continue
        content = str(message.get("content") or "")
        if content.startswith(("[Verifikasi wajib", "[Mesin:")):
            continue
        return content
    return ""


def memory_review_worth(messages, final_text, used_tools):
    """Cheap gate so trivial turns cost no extra provider call."""
    user = _last_user_text(messages).strip()
    if not user or not (final_text or "").strip():
        return False
    if _REMEMBER_RE.search(user):
        return True
    if _TRIVIAL_RE.match(user) and not used_tools:
        return False
    return used_tools or len(user) >= 40


def _parse_memory_review(text):
    raw = str(text or "").strip()
    start, end = raw.find("{"), raw.rfind("}")
    if start < 0 or end <= start:
        return {}
    try:
        data = json.loads(raw[start:end + 1])
    except ValueError:
        return {}
    return data if isinstance(data, dict) else {}


def _clean_memory_entry(value):
    text = redact_log(str(value or "")).replace("\n", " ").strip()
    text = re.sub(r"^[-*]\s*", "", text)[:220].strip()
    if len(text) < 8 or "[disembunyikan]" in text:
        return ""
    return text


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
    routes = request.get("routes") or []
    if not routes:
        raise GatewayError("Belum ada provider dan model. Atur di Pengaturan dulu.")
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
    cached = None if needs_tools else cache_lookup(routes, messages, config)
    if cached:
        emit({"type": "note",
              "text": "Jawaban dari cache lokal (pertanyaan dan model sama)."})
        emit({"type": "delta", "text": cached})
        save_session(run, request, "selesai-cache", cached)
        return cached
    tools = build_tools(config, run.settings)
    tool_names = {t["function"]["name"] for t in tools}
    action_attempts = 0
    tool_choice_next = None
    final_text = ""
    for _ in range(config["agent"]["max_steps"]):
        if run.stopped.is_set():
            emit({"type": "note", "text": "Dihentikan pengguna."})
            save_session(run, request, "dihentikan", final_text)
            return final_text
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
                return final_text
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
    return final_text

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
                self.send_json({"models": list_models(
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
            approved = bool(request.get("approved"))
            signed = verify_approval_signature(
                approval_message(request_id, approval_id, approved),
                request.get("signature", ""))
            if not signed:
                self.send_json({"ok": False, "error": "tanda tangan tidak valid"}, 403)
                return
            run = RUNS.get(request_id)
            ok = bool(run and run.decide(approval_id, approved))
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
