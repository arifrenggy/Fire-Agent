"""Deterministic context compression (pure, no model call)."""
import json

from .redaction import redact_log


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
