"""Hermes-style automatic memory review: prompt and pure parsing.

Applying entries to MEMORY.md/USER.md/memory.json stays in the
engine, where the file paths and locks live.
"""
import json
import re

from .redaction import redact_log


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
