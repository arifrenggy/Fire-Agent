"""Vision attachments: send uploaded images to vision models.

The Android side already copies attachments into
/root/workspace/uploads/<session-id>/ and lists those paths in the
user message under "[Lampiran masuk ke workspace Ubuntu]". That
path list is the metadata contract between Android and the engine:
one absolute Ubuntu path per line, "- /root/workspace/uploads/...",
optionally followed by inline display metadata in parentheses
(mime, size, dimensions). That saved path list is the single
contract: it survives in history, so no separate structured
attachments payload is sent or needed. The engine detects images
by extension and magic bytes, and only reads paths that stay
inside the uploads folder.

For a vision-capable model the last user message is sent as
OpenAI-compatible content parts: the original text plus one
image_url part per image with a base64 data URI. The base64 lives
only in that one provider payload; sessions and history keep the
plain text with paths, never the image data.

For a text-only model no image is sent. The message gains an
honest note saying the selected model cannot see the image, so
the agent never pretends it looked at it.
"""
import base64
import os
import re

IMAGE_MIME = {
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".png": "image/png",
    ".webp": "image/webp",
    ".gif": "image/gif",
}
# Payload guard: at most 4 images, 5 MB each, per provider call.
# The upload cap stays 25 MB per file in the workspace; oversized
# images are named in the note instead of bloating the payload.
MAX_IMAGES = 4
MAX_IMAGE_BYTES = 5 * 1024 * 1024
UPLOADS_ROOT = "/root/workspace/uploads"
# Image formats the picker may show as thumbnails but the vision
# payload does not carry; they get an honest note, never silence.
UNSUPPORTED_IMAGE_EXTS = {".bmp", ".heic", ".heif", ".avif"}

_ATTACHMENT_LINE = re.compile(
    r"^-\s+(/root/workspace/uploads/[^\s(]+)"
    r"(?:\s+\([^)]*\))?\s*$", re.MULTILINE)

# Model families known to accept image input through the
# OpenAI-compatible endpoints Fire Agent uses. Matching is by
# substring on the lowercased model id, per provider where the
# same name means different things.
# Keep this table in step with VisionModels in Core.kt so the
# marker in Chat and the engine's routing never disagree.
_VISION_MARKERS = (
    "vision", "-vl", "_vl", "vl-", "llava", "pixtral", "gpt-4o",
    "gpt-4.1", "gpt-5", "claude", "gemini", "glm-4.6v",
    "glm-4.5v", "glm-4v", "qwen2-vl", "qwen2.5-vl", "qwen3-vl",
    "internvl", "moondream", "nemotron-3.5-super-vl",
    "llama-4-scout", "llama-4-maverick", "command-a-vision",
    "command-a-plus", "gemma-3", "gemma-4", "muse-glimmer",
)


def is_vision_model(provider, model):
    name = (model or "").lower()
    if not name:
        return False
    # Text-only exceptions inside otherwise vision families.
    if any(word in name for word in ("embedding", "tts", "whisper")):
        return False
    return any(marker in name for marker in _VISION_MARKERS)


def _inside_uploads(path):
    """True only for a path that stays under the uploads root.

    Lexical check first (rejects ".." escapes in crafted message
    text), then symlink resolution, so a link planted inside
    uploads cannot point the reader at files elsewhere.
    """
    normalized = os.path.normpath(path)
    if os.path.commonpath([normalized, UPLOADS_ROOT]) != UPLOADS_ROOT:
        return False
    if normalized == UPLOADS_ROOT:
        return False
    resolved = os.path.realpath(normalized)
    return os.path.commonpath([resolved, UPLOADS_ROOT]) == UPLOADS_ROOT


def attachment_paths(text):
    """Upload paths listed in a user message, in order, deduped."""
    seen = []
    for path in _ATTACHMENT_LINE.findall(text or ""):
        if path not in seen and _inside_uploads(path):
            seen.append(path)
    return seen


def image_paths(text):
    """Paths the vision payload can carry (jpg/png/webp/gif)."""
    return [p for p in attachment_paths(text)
            if os.path.splitext(p)[1].lower() in IMAGE_MIME]


def unsupported_image_paths(text):
    return [p for p in attachment_paths(text)
            if os.path.splitext(p)[1].lower() in UNSUPPORTED_IMAGE_EXTS]


def image_attachment_paths(text):
    """Every attached image path, supported or not."""
    return image_paths(text) + unsupported_image_paths(text)


def _magic_mime(data):
    if data.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if data.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif"
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"
    return None


def _read_image(path, opener=open):
    """(mime, base64) for a real image file, else (None, reason)."""
    if not _inside_uploads(path):
        return None, "path di luar workspace uploads"
    try:
        with opener(path, "rb") as f:
            data = f.read(MAX_IMAGE_BYTES + 1)
    except OSError:
        return None, "tidak bisa dibaca"
    if len(data) > MAX_IMAGE_BYTES:
        return None, "terlalu besar untuk dikirim ke model (batas %d MB)" % (
            MAX_IMAGE_BYTES // (1024 * 1024))
    mime = _magic_mime(data)
    if not mime:
        return None, "isi file bukan gambar jpg/png/webp/gif"
    return mime, base64.b64encode(data).decode("ascii")


def prepare_messages(messages, provider, model, opener=open):
    """Copy of messages with the last user turn vision-ready.

    Vision model: text part + image_url data URI parts.
    Text-only model: original text plus an honest cannot-see note.
    No image attachment: messages returned unchanged.
    """
    index = None
    for i in range(len(messages) - 1, -1, -1):
        if messages[i].get("role") == "user" and isinstance(
                messages[i].get("content"), str):
            index = i
            break
    if index is None:
        return messages
    text = messages[index]["content"]
    paths = image_paths(text)
    unsupported = unsupported_image_paths(text)
    if not paths and not unsupported:
        return messages
    prepared = [dict(m) for m in messages]
    if not is_vision_model(provider, model):
        names = ", ".join(os.path.basename(p)
                          for p in paths + unsupported)
        prepared[index]["content"] = text + (
            "\n\n[Catatan sistem: pengguna melampirkan gambar (%s), "
            "tetapi model terpilih (%s) tidak bisa melihat gambar. "
            "Jangan pura-pura sudah melihatnya. Beri tahu pengguna "
            "terus terang dan sarankan memilih model vision dari "
            "provider yang terhubung di model picker.]" % (names, model))
        return prepared
    parts = [{"type": "text", "text": text}]
    skipped = ["%s (format gambar belum didukung untuk dikirim ke "
               "model; yang didukung jpg, png, webp, gif)"
               % os.path.basename(p) for p in unsupported]
    for path in paths[:MAX_IMAGES]:
        mime, payload = _read_image(path, opener)
        if mime:
            parts.append({"type": "image_url", "image_url": {
                "url": "data:%s;base64,%s" % (mime, payload)}})
        else:
            skipped.append("%s (%s)" % (os.path.basename(path), payload))
    for path in paths[MAX_IMAGES:]:
        skipped.append("%s (melewati batas %d gambar per pesan)" % (
            os.path.basename(path), MAX_IMAGES))
    if skipped:
        parts[0] = {"type": "text", "text": text + (
            "\n\n[Catatan sistem: gambar berikut tidak ikut terkirim "
            "ke model: %s. File aslinya tetap ada di workspace "
            "uploads.]" % "; ".join(skipped))}
    prepared[index]["content"] = parts
    return prepared
