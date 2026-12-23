#!/usr/bin/env python3
"""Fire Engine: one Python process inside Ubuntu.

Agent core pathways (chat loop, tools, approval, stop, sessions are driven
by the Android UI) with a provider gateway module in the same process:
provider routing, model listing, and fallback on rate limits, ported in
spirit from 9Router's gateway logic (MIT, decolua/9router) and the agent
loop shape of Hermes (MIT, Nous Research). No second gateway process and
no web dashboard. Standard library only, so install stays small.
"""
import json
import os
import re
import subprocess
import threading
import urllib.error
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VERSION = "0.2.5"
PORT = 20129
TOKEN = os.environ.get("SANDALWOOD_TOKEN", "")
WORKSPACE = os.environ.get("SANDALWOOD_WORKSPACE", "/root/workspace")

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
    r"\brm\s+(-[a-z]*r[a-z]*f|-[a-z]*f[a-z]*r)\b",
    r"\b(mkfs|fdisk|shred)\b|\bdd\s+if=",
    r"\b(chmod|chown)\s+-R\b",
    r"\b(apt|apt-get|dpkg)\s+(remove|purge)\b",
    r"\b(pkill|killall)\b.*\b(engine\.py|python3)\b",
    r"\bcurl\b.*\|\s*(ba)?sh\b",
    r">\s*/(etc|usr|bin|sbin)/",
    r"\b(shutdown|reboot|poweroff)\b",
    r"\brm\s+.*(/root/sandalwood|/root/\.hermes)",
]
DANGEROUS_RE = [re.compile(p) for p in DANGEROUS]


def is_dangerous(command):
    return any(p.search(command or "") for p in DANGEROUS_RE)


class GatewayError(Exception):
    def __init__(self, message, status=0):
        super().__init__(message)
        self.status = status


def http_json(url, key, payload=None, timeout=120):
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


TOOLS = [
    {"type": "function", "function": {
        "name": "terminal",
        "description": "Run a shell command in Ubuntu. Working directory /root/workspace. Phone storage is /root/phone when permission is granted.",
        "parameters": {"type": "object", "properties": {
            "command": {"type": "string"}}, "required": ["command"]}}},
    {"type": "function", "function": {
        "name": "read_file",
        "description": "Read a text file by absolute path.",
        "parameters": {"type": "object", "properties": {
            "path": {"type": "string"}}, "required": ["path"]}}},
    {"type": "function", "function": {
        "name": "write_file",
        "description": "Write a text file by absolute path, creating folders.",
        "parameters": {"type": "object", "properties": {
            "path": {"type": "string"}, "content": {"type": "string"}},
            "required": ["path", "content"]}}},
]


class Run:
    """One chat run: stop flag plus approval waits, keyed by request id."""

    def __init__(self, approval_timeout=600):
        self.stopped = threading.Event()
        self.approval_timeout = approval_timeout
        self.approvals = {}  # approval id -> [Event, decision]

    def begin_approval(self, approval_id):
        self.approvals[approval_id] = [threading.Event(), False]

    def wait_approval(self, approval_id):
        """Returns (approved, timed_out). Unknown ids count as timed out."""
        slot = self.approvals.get(approval_id)
        if slot is None:
            return False, True
        decided = slot[0].wait(timeout=self.approval_timeout)
        self.approvals.pop(approval_id, None)
        if not decided:
            return False, True
        return slot[1], False

    def decide(self, approval_id, approved):
        slot = self.approvals.get(approval_id)
        if slot:
            slot[1] = bool(approved)
            slot[0].set()
            return True
        return False


RUNS = {}


def stream_completion(route, messages, emit):
    """One provider call, streaming. Returns (text, tool_calls)."""
    provider, model, key = route["provider"], route["model"], route.get("key", "")
    info = PROVIDERS.get(provider)
    if not info or not info["base"]:
        raise GatewayError(
            "Antigravity memakai login akun Google lewat Terminal (agy); "
            "gateway belum bisa memakai tokennya. Pilih Groq, OpenRouter, atau OpenCode.")
    payload = {"model": model, "messages": messages, "tools": TOOLS, "stream": True}
    text_parts = []
    tool_calls = {}
    with http_json(info["base"] + "/chat/completions", key, payload) as r:
        for raw in r:
            line = raw.decode("utf-8", "replace").strip()
            if not line.startswith("data:"):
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
            delta = choices[0].get("delta") or {}
            content = delta.get("content")
            if content:
                text_parts.append(content)
                emit({"type": "delta", "text": content})
            for tc in delta.get("tool_calls") or []:
                slot = tool_calls.setdefault(tc.get("index", 0),
                                             {"id": "", "name": "", "arguments": ""})
                if tc.get("id"):
                    slot["id"] = tc["id"]
                fn = tc.get("function") or {}
                if fn.get("name"):
                    slot["name"] += fn["name"]
                if fn.get("arguments"):
                    slot["arguments"] += fn["arguments"]
    calls = [tool_calls[k] for k in sorted(tool_calls) if tool_calls[k]["name"]]
    return "".join(text_parts), calls


def gateway_chat(routes, messages, emit, transport=stream_completion):
    """Try routes in order; fall back on rate limit / server / network errors."""
    last = None
    for i, route in enumerate(routes):
        try:
            return transport(route, messages, emit)
        except GatewayError as e:
            last = e
            retryable = e.status in (0, 408, 429) or e.status >= 500
            if not retryable or i == len(routes) - 1:
                raise
            nxt = routes[i + 1]
            emit({"type": "note", "text":
                  f"{PROVIDERS[route['provider']]['label']} gagal ({e}). "
                  f"Pindah ke cadangan {PROVIDERS[nxt['provider']]['label']} · {nxt['model']}."})
    raise last or GatewayError("Tidak ada rute provider.")


def run_tool(name, args, run, emit):
    if name == "terminal":
        command = args.get("command", "")
        emit({"type": "tool", "text": "$ " + command})
        if is_dangerous(command):
            approval_id = uuid.uuid4().hex
            run.begin_approval(approval_id)
            emit({"type": "approval", "id": approval_id, "command": command})
            approved, timed_out = run.wait_approval(approval_id)
            if not approved:
                if timed_out:
                    emit({"type": "note",
                          "text": "Waktu persetujuan habis; perintah tidak dijalankan."})
                    return ("Waktu persetujuan habis; perintah tidak dijalankan. "
                            "Tanyakan pengguna lagi bila perintah ini masih perlu.")
                return "Pengguna menolak perintah ini. Jangan jalankan; jelaskan pilihan lain."
            emit({"type": "note", "text": "Perintah disetujui pengguna."})
        try:
            p = subprocess.run(["/bin/sh", "-lc", command], cwd=WORKSPACE,
                               capture_output=True, text=True, timeout=180)
            out = (p.stdout or "") + (p.stderr or "")
            return (out.strip() or f"(selesai, kode keluar {p.returncode})")[-8000:]
        except subprocess.TimeoutExpired:
            return "Perintah melewati batas 180 detik dan dihentikan."
    if name == "read_file":
        path = args.get("path", "")
        emit({"type": "tool", "text": "Baca " + path})
        try:
            with open(path, encoding="utf-8", errors="replace") as f:
                return f.read()[-12000:]
        except Exception as e:
            return f"Gagal membaca: {e}"
    if name == "write_file":
        path = args.get("path", "")
        emit({"type": "tool", "text": "Tulis " + path})
        if is_dangerous("cat > " + path):
            return "Jalur sistem dilindungi; pengguna harus menyetujui lewat terminal."
        try:
            os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
            with open(path, "w", encoding="utf-8") as f:
                f.write(args.get("content", ""))
            return "Tertulis: " + path
        except Exception as e:
            return f"Gagal menulis: {e}"
    return "Tool tidak dikenal: " + name


def agent_loop(request, run, emit):
    routes = request.get("routes") or []
    if not routes:
        raise GatewayError("Belum ada provider dan model. Atur di Pengaturan dulu.")
    messages = [{"role": "system", "content": request.get("system", "")}]
    messages += request.get("messages") or []
    for _ in range(24):
        if run.stopped.is_set():
            emit({"type": "note", "text": "Dihentikan pengguna."})
            return
        text, calls = gateway_chat(routes, messages, emit)
        if not calls:
            return
        messages.append({"role": "assistant", "content": text or None,
                         "tool_calls": [{"id": c["id"] or uuid.uuid4().hex,
                                         "type": "function",
                                         "function": {"name": c["name"],
                                                      "arguments": c["arguments"]}}
                                        for c in calls]})
        for c in calls:
            if run.stopped.is_set():
                emit({"type": "note", "text": "Dihentikan pengguna."})
                return
            try:
                args = json.loads(c["arguments"] or "{}")
            except ValueError:
                args = {}
            result = run_tool(c["name"], args, run, emit)
            messages.append({"role": "tool",
                             "tool_call_id": c["id"] or "",
                             "content": result})
    emit({"type": "note", "text": "Batas langkah agent tercapai."})


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def authorized(self):
        return not TOKEN or self.headers.get("X-Sandalwood-Token") == TOKEN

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
                            "providers": list(PROVIDERS)})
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
            run = RUNS.get(request.get("requestId", ""))
            ok = bool(run and run.decide(request.get("approvalId", ""),
                                         request.get("approved")))
            self.send_json({"ok": ok})
            return
        if self.path == "/stop":
            run = RUNS.get(request.get("requestId", ""))
            if run:
                run.stopped.set()
                for slot in list(run.approvals.values()):
                    slot[0].set()
            self.send_json({"ok": bool(run)})
            return
        if self.path == "/chat":
            request_id = request.get("requestId") or uuid.uuid4().hex
            run = Run()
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
                emit({"type": "error", "text": str(e)})
            except Exception as e:
                emit({"type": "error", "text": f"Mesin error: {e}"})
            finally:
                RUNS.pop(request_id, None)
            return
        self.send_json({"error": "tidak ditemukan"}, 404)


if __name__ == "__main__":
    os.makedirs(WORKSPACE, exist_ok=True)
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
