"""Secret redaction for logs and memory (pure, no engine state)."""
import re


_SECRET_PATTERNS = [
    (re.compile(r"data:image/[A-Za-z0-9.+-]+;base64,[A-Za-z0-9+/=]+"),
     "data:image/[disembunyikan]"),
    (re.compile(r"(?i)(authorization\s*[:=]\s*bearer\s+)[^\s'\"]+"), r"\1[disembunyikan]"),
    (re.compile(r"(?i)\b(api[_-]?key|access[_-]?token|bridge[_-]?token|password|passwd|secret)\b(\s*[:=]\s*)[^\s'\"]+"), r"\1\2[disembunyikan]"),
    (re.compile(r"\b(sk-[A-Za-z0-9_-]{12,}|sk-or-[A-Za-z0-9_-]{12,}|gsk_[A-Za-z0-9_-]{12,})\b"), "[disembunyikan]"),
]


def redact_log(text):
    value = str(text or "")
    for pattern, replacement in _SECRET_PATTERNS:
        value = pattern.sub(replacement, value)
    return value
