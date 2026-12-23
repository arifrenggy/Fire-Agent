"""Secret redaction for logs and memory (pure, no engine state)."""
import re


_SECRET_PATTERNS = [
    (re.compile(r"data:image/[A-Za-z0-9.+-]+;base64,[A-Za-z0-9+/=]+"),
     "data:image/[disembunyikan]"),
    (re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----", re.S),
     "[kunci privat disembunyikan]"),
    (re.compile(r"(?i)(authorization\s*[:=]\s*(?:bearer|basic|token)\s+)[^\s'\"]+"), r"\1[disembunyikan]"),
    (re.compile(r"(?i)\b(cookie|set-cookie)\b(\s*[:=]\s*)[^\n]+"), r"\1\2[disembunyikan]"),
    (re.compile(r"(?i)\b(api[_-]?key|access[_-]?token|bridge[_-]?token|password|passwd|secret|private[_-]?key|credential)\b(\s*[:=]\s*)[^\s'\"]+"), r"\1\2[disembunyikan]"),
    (re.compile(r"([a-z][a-z0-9+.-]*://)[^/@\s'\"]+:[^/@\s'\"]+@", re.I), r"\1[disembunyikan]@"),
    (re.compile(r"\b(ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|gho_[A-Za-z0-9]{20,}|ghu_[A-Za-z0-9]{20,}|ghs_[A-Za-z0-9]{20,}|ghr_[A-Za-z0-9]{20,})\b"), "[disembunyikan]"),
    (re.compile(r"\bAIza[0-9A-Za-z_-]{20,}\b"), "[disembunyikan]"),
    (re.compile(r"\bxox[baprs]-[A-Za-z0-9-]{10,}\b"), "[disembunyikan]"),
    (re.compile(r"\b(AKIA|ASIA)[0-9A-Z]{16}\b"), "[disembunyikan]"),
    (re.compile(r"\b(sk-[A-Za-z0-9_-]{12,}|sk-or-[A-Za-z0-9_-]{12,}|gsk_[A-Za-z0-9_-]{12,})\b"), "[disembunyikan]"),
]


def redact_log(text):
    value = str(text or "")
    for pattern, replacement in _SECRET_PATTERNS:
        value = pattern.sub(replacement, value)
    return value
