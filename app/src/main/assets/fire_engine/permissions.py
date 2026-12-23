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
