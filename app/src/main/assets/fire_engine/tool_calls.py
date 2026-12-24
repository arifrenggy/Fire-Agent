"""Tool-call spelling normalization and text tool-call parsing (pure).

Parsed calls still run through engine.run_tool with the same path
policy and signed approval gates; text form gains no extra power.
"""
import json
import re
import shlex
import uuid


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
        normalized["command"] = shlex.join(
            str(part) for part in normalized["command"])
    # Type validation: string fields must be strings, booleans are
    # coerced explicitly so "false" is never truthy (audit A33).
    for key in ("command", "path", "content", "old_text", "new_text",
                "query", "text", "url", "name", "title", "prompt"):
        if key in normalized and normalized[key] is not None and \
                not isinstance(normalized[key], str):
            return name, normalized, (
                "Argumen tool '%s' wajib teks; panggil ulang dengan "
                "tipe yang benar." % key)
    for key in ("replace_all",):
        if key in normalized:
            value = normalized[key]
            if isinstance(value, str):
                normalized[key] = value.strip().lower() in (
                    "true", "1", "ya", "yes")
            else:
                normalized[key] = bool(value)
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


_TARGET_RE = re.compile(
    r"(\.[a-z0-9]{1,5}\b|/|\\|\b(file|folder|direktori|server|"
    r"aplikasi|app|apk|sistem|terminal|workspace|repo|git|"
    r"database|proses|port|jaringan|internet|web|url|http)\b)",
    re.IGNORECASE)
_CHAT_RE = re.compile(
    r"^\s*(hallo|halo|hai|hello|hi|hei|pagi|siang|sore|malam|"
    r"jelaskan|apa itu|kenapa|bagaimana cara|gimana cara|"
    r"menurutmu|aku suka|saya suka|cerita|ngobrol)\b",
    re.IGNORECASE)


def request_needs_tools(messages):
    """True only for a real command with a file/system target.

    Ordinary chat that merely contains an action word ("aku suka
    baca novel", "jelaskan cara Y") is answered as text. A real
    command ("buatkan file catatan.txt", "cek status server",
    "hapus folder") keeps the tool guard, and done-claims without
    tools are still held by answer_claims_done.
    """
    for message in reversed(messages or []):
        if message.get("role") != "user":
            continue
        content = str(message.get("content") or "")
        if content.startswith("[Verifikasi wajib") or \
                content.startswith("[Mesin:"):
            continue
        lowered = content.lower().strip()
        if re.search(r"\b(apa yang (kamu|anda) bisa|kemampuanmu|"
                     r"bisa apa saja)\b", lowered) or re.search(
                r"^(apakah|bisakah|dapatkah)\b.*\b(bisa|dapat)?\s*"
                r"(di\s?)?(hapus|hilangkan|buang)\b", lowered):
            # Capability / "can it be deleted?" questions are not
            # commands; answer as text, never run tools. Other
            # questions about files/models still get tools.
            return False
        if re.search(r"\b(model|provider)\b.*\b(tersedia|terhubung|"
                     r"daftar|apa saja)\b", lowered):
            return True
        if not _ACTION_RE.search(content):
            return False
        if _CHAT_RE.search(content) and not _TARGET_RE.search(content):
            return False
        return bool(_TARGET_RE.search(content)
                    or len(content.split()) <= 6)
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
