"""Dangerous-command, settings, and domain permission policy (pure).

Authoritative allow/deny/domain lists arrive in app settings; this
module only evaluates them and never widens its own permissions.
"""
import re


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
    r"\b(python3?|node|perl|ruby)\b.*\.(pem|key)\b",
    r"\b(unlink|rmdir)\b",
    r"\b(base64|xxd)\b[^|;&]*\|\s*(ba)?sh\b",
]
DANGEROUS_RE = [re.compile(p) for p in DANGEROUS]


def is_dangerous(command):
    return any(p.search(command or "") for p in DANGEROUS_RE)

SETTING_KEYS = (
    "provider", "model", "fallbackProvider", "fallbackModel",
    "backgroundMode", "workingDirectory",
    "toolTimeoutSeconds", "approvalTimeoutSeconds",
    "providerTimeoutSeconds", "maxSteps",
    "cacheEnabled", "cacheTtlSeconds",
    "allowCommands", "denyCommands", "pluginAllowHashes", "allowedDomains",
)
# permissionGrants is deliberately not agent-writable: only the user
# choosing "Selalu" on the signed approval card creates a grant.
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
            # Full-command match only: an allowlist pattern must
            # cover the whole command, never a prefix of a compound
            # command (audit A4).
            if re.fullmatch(str(pattern), (command or "").strip()):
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
    # Domain permission covers one simple fetch only. Compound
    # operators, redirects, output options, uploads, local file
    # reads, and download execution all cancel it (audit A3); the
    # 3-tier grant model is the way to remember those actions.
    cmd = command or ""
    if re.search(r"[;|&]|>>?|\$\(|`", cmd):
        return False
    if UPLOAD_RE.search(cmd) or DOWNLOAD_EXEC_RE.search(cmd):
        return False
    if re.search(r"\b(curl|wget)\b[^|;&]*(\s-o\b|\s-O\b|"
                 r"\s--output\b|\s@)", cmd):
        return False
    if PRIVATE_KEY_RE.search(cmd) or PROTECTED_TOUCH_RE.search(cmd):
        return False
    return not is_dangerous(cmd)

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


# --- Stage 1 strict terminal policy + 3-tier permission grants ---
# Decisions (Arif, audit 0.4.8): strict terminal, card required for
# writing/deleting outside the workspace, uploading, and running
# downloads; reading private keys is refused outright. Permission
# tiers replace domain/allowlist widening: "once" (this action only),
# "always" (same action remembered permanently), "session_total"
# (everything allowed without a card for this chat session only).
#
# "Same action" is the action_key: for network commands the host and
# kind (net:<host>:fetch|upload|exec), for other commands the head
# command and subcommand (cmd:<head>:<sub>), for file actions the
# kind and target directory (file-write:<dir>). Callers may pass an
# explicit action_key; otherwise it is derived from the command.
import hashlib
import os
import shlex

PRIVATE_KEY_RE = re.compile(
    r"(\.ssh/id_[A-Za-z0-9_.-]+|\.ssh/authorized_keys|"
    r"\bid_(rsa|ed25519|ecdsa|dsa)\b|[A-Za-z0-9_./~-]+\.(pem|key)\b|"
    r"BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY)", re.I)
PROTECTED_TOUCH_RE = re.compile(
    r"(~/\.bashrc|~/\.bash_profile|~/\.profile|~/\.ssh\b|"
    r"/root/\.bashrc|/root/\.bash_profile|/root/\.profile|/root/\.ssh\b|"
    r"/root/sandalwood\b|/root/\.hermes\b|/root/\.fire-agent\b|"
    r"/(etc|usr|bin|sbin|boot)/)", re.I)
UPLOAD_RE = re.compile(
    r"\b(curl|wget)\b[^|;&]*(\s-F\b|\s--form\b|\s-T\b|\s--upload-file\b|"
    r"\s-d\s*@|\s--data(-binary|-raw)?\s*@|\s-X\s*(POST|PUT|PATCH)\b)|"
    r"\b(scp|rsync|sftp)\b|\bssh\s+\S+@", re.I)
DOWNLOAD_EXEC_RE = re.compile(
    r"\b(curl|wget)\b.*\|\s*(ba)?sh\b|\b(curl|wget)\b.*\|\s*"
    r"(python3?|node|perl|ruby|php)\b|"
    r"\b(base64|xxd)\b[^|;&]*\|\s*(ba)?sh\b", re.I)
WRITE_CMD_RE = re.compile(
    r"(>>?|\btee\b|\brm\b|\bmv\b|\bcp\b|\binstall\b|\btouch\b|\bmkdir\b|"
    r"\b(curl|wget)\b[^|;&]*(\s-o\b|\s-O\b|\s--output\b)|"
    r"\btruncate\b|\bdd\b|\bchmod\b|\bchown\b|\bfind\b[^|;&]*"
    r"\s-(delete|exec|execdir)\b)", re.I)
READ_CMD_RE = re.compile(
    r"\b(cat|head|tail|less|more|cp|scp|base64|xxd|openssl)\b", re.I)


def _tokens(command):
    try:
        return shlex.split(command or "")
    except ValueError:
        return (command or "").split()


def _path_tokens(command):
    out = []
    for tok in _tokens(command):
        tok = tok.strip("'\";|&()<>")
        if tok.startswith(("~", "/", "./", "../")) or "/" in tok:
            out.append(tok)
    for m in re.finditer(r"(?:>>?|\s)(~[/\w.-]*|/[\w./-]+)", command or ""):
        out.append(m.group(1))
    return out


def _expand_home(path):
    if path == "~":
        return "/root"
    if path.startswith("~/"):
        return "/root/" + path[2:]
    return path


def classify_command(command, workspace="/root/workspace"):
    """'deny' (refused outright), 'ask' (approval card required), or
    'allow' (ordinary command). Strict by decision: writing/deleting
    outside the workspace, touching protected paths, uploading, and
    running downloads always ask; reading private keys is denied."""
    cmd = command or ""
    if PRIVATE_KEY_RE.search(cmd) and READ_CMD_RE.search(cmd):
        return "deny"
    if PROTECTED_TOUCH_RE.search(cmd):
        # Writing protected paths is denied like file tools; merely
        # mentioning one in a read also asks, never silently allows.
        if WRITE_CMD_RE.search(cmd):
            return "deny"
        return "ask"
    if re.search(r"\b(cp|mv)\b[^|;&]*/dev/null\b", cmd):
        return "ask"
    if UPLOAD_RE.search(cmd) or DOWNLOAD_EXEC_RE.search(cmd):
        return "ask"
    if is_dangerous(cmd):
        return "ask"
    if WRITE_CMD_RE.search(cmd):
        ws = os.path.realpath(workspace or "/root/workspace")
        for raw in _path_tokens(cmd):
            path = os.path.realpath(os.path.join(
                ws, _expand_home(raw))) if not os.path.isabs(
                    _expand_home(raw)) else os.path.realpath(
                        _expand_home(raw))
            if path == "/dev/null":
                continue
            if not (path == ws or path.startswith(ws + "/")
                    or path.startswith("/sdcard/")
                    or path.startswith("/storage/")):
                return "ask"
        # rm/mv/cp with bare names can still leave the workspace via
        # operands we cannot resolve; deleting always asks unless
        # every operand is plainly inside the workspace.
        if re.search(r"\brm\b|\bfind\b[^|;&]*\s-(delete|exec|execdir)\b",
                     cmd):
            return "ask"
    return "allow"


def action_key(command, kind=None):
    """Identity of 'the same action' for always/session grants."""
    if kind:
        return kind
    cmd = command or ""
    hosts = extract_hosts(cmd)
    if hosts:
        if DOWNLOAD_EXEC_RE.search(cmd):
            what = "exec"
        elif UPLOAD_RE.search(cmd):
            what = "upload"
        else:
            what = "fetch"
        return "net:%s:%s" % (hosts[0], what)
    toks = [t for t in _tokens(cmd) if t not in (";", "&&", "||", "|")]
    head = os.path.basename(toks[0]) if toks else "cmd"
    sub = ""
    for tok in toks[1:]:
        if not tok.startswith("-"):
            sub = tok
            break
    return "cmd:%s:%s" % (head, sub)


def content_hash(description):
    return hashlib.sha256((description or "").encode()).hexdigest()
