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
import signal
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VERSION = "0.2.9"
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
WORKSPACE = os.environ.get("SANDALWOOD_WORKSPACE", "/root/workspace")
PHONE = "/root/phone"
STARTED_AT = time.time()
# Fixed, agent-readable debug log. It lives outside the workspace so the
# file tools can read it but cannot rewrite it; the Android app shows the
# same file in Pengaturan > Log agent. Secrets are redacted before write.
LOG_PATH = os.environ.get("SANDALWOOD_LOG", "/root/.fire-agent/agent.log")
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


def log_event(event, detail=""):
    """Append one bounded, redacted line to the agent-readable log."""
    try:
        line = "%s %-18s %s" % (
            time.strftime("%Y-%m-%d %H:%M:%S"), str(event)[:18],
            redact_log(detail).replace("\n", " ")[:1000])
        with _LOG_LOCK:
            os.makedirs(os.path.dirname(LOG_PATH) or ".", exist_ok=True)
            if os.path.exists(LOG_PATH) and os.path.getsize(LOG_PATH) > 512 * 1024:
                with open(LOG_PATH, "rb") as f:
                    f.seek(-256 * 1024, os.SEEK_END)
                    tail = f.read().split(b"\n", 1)[-1]
                with open(LOG_PATH, "wb") as f:
                    f.write(tail)
            with open(LOG_PATH, "a", encoding="utf-8") as f:
                f.write(line.rstrip() + "\n")
    except Exception:
        pass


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


def _resolved(path):
    if not path or not os.path.isabs(path):
        path = os.path.join(WORKSPACE, path or "")
    return os.path.realpath(path)


def _under(path, root):
    return path == root or path.startswith(root.rstrip("/") + "/")


def path_policy(path, write):
    """Returns 'allow', 'approval', or 'deny' for a file tool path."""
    resolved = _resolved(path)
    if not write and resolved == _resolved(LOG_PATH):
        return "allow"
    if resolved in PROTECTED_FILES or any(
            _under(resolved, p) for p in PROTECTED_PREFIXES):
        return "deny"
    if _under(resolved, _resolved(WORKSPACE)) or _under(resolved, PHONE):
        return "allow"
    if not write and _under(resolved, "/root"):
        return "allow"
    return "approval"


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
        self.process = None  # tool subprocess currently running, if any

    def stop(self):
        """Stop means stop: flag the loop, wake approval waits, and kill
        the tool process group instead of letting it run to its timeout
        while the next run starts in the same workspace (audit high 5)."""
        self.stopped.set()
        for slot in list(self.approvals.values()):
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


def ask_approval(run, emit, description):
    """Approval card round-trip. Returns None when approved, else the
    tool result text explaining the refusal to the model."""
    approval_id = uuid.uuid4().hex
    log_event("persetujuan", "diminta: " + description)
    run.begin_approval(approval_id)
    emit({"type": "approval", "id": approval_id, "command": description})
    approved, timed_out = run.wait_approval(approval_id)
    if approved and not run.stopped.is_set():
        log_event("persetujuan", "disetujui pengguna")
        emit({"type": "note", "text": "Disetujui pengguna."})
        return None
    if timed_out and not run.stopped.is_set():
        log_event("persetujuan", "waktu habis; tidak dijalankan")
        emit({"type": "note",
              "text": "Waktu persetujuan habis; tidak dijalankan."})
        return ("Waktu persetujuan habis; tidak dijalankan. "
                "Tanyakan pengguna lagi bila ini masih perlu.")
    log_event("persetujuan", "ditolak atau dihentikan")
    return "Pengguna menolak. Jangan jalankan; jelaskan pilihan lain."


def run_tool(name, args, run, emit):
    log_event("tool", "%s %s" % (name, args.get("command") or args.get("path") or ""))
    if name == "terminal":
        command = args.get("command", "")
        emit({"type": "tool", "text": "$ " + command})
        if is_dangerous(command):
            refusal = ask_approval(run, emit, command)
            if refusal:
                return refusal
        proc = None
        try:
            os.makedirs(WORKSPACE, exist_ok=True)
            proc = subprocess.Popen(
                ["/bin/sh", "-lc", command], cwd=WORKSPACE,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                text=True, start_new_session=True)
            run.process = proc
            try:
                out, _ = proc.communicate(timeout=180)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
                except Exception:
                    proc.kill()
                proc.communicate()
                return "Perintah melewati batas 180 detik dan dihentikan."
            if run.stopped.is_set():
                return "Dihentikan pengguna."
            return ((out or "").strip()
                    or f"(selesai, kode keluar {proc.returncode})")[-8000:]
        except Exception as e:
            return f"Gagal menjalankan: {e}"
        finally:
            if run.process is proc:
                run.process = None
    if name == "read_file":
        path = args.get("path", "")
        emit({"type": "tool", "text": "Baca " + path})
        policy = path_policy(path, write=False)
        if policy == "deny":
            return ("Jalur terlindungi; membaca file ini ditolak. "
                    "Jelaskan ke pengguna bila file ini memang perlu.")
        if policy == "approval":
            refusal = ask_approval(run, emit, "Baca file di luar workspace: " + path)
            if refusal:
                return refusal
        try:
            with open(_resolved(path), encoding="utf-8", errors="replace") as f:
                return f.read()[-12000:]
        except Exception as e:
            return f"Gagal membaca: {e}"
    if name == "write_file":
        path = args.get("path", "")
        content = args.get("content", "")
        emit({"type": "tool", "text": "Tulis " + path})
        if len(content) > 1000000:
            return "Isi file melewati batas 1 MB; tulis bertahap atau lewat terminal."
        policy = path_policy(path, write=True)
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
        resolved = _resolved(path)
        try:
            os.makedirs(os.path.dirname(resolved) or ".", exist_ok=True)
            with open(resolved, "w", encoding="utf-8") as f:
                f.write(content)
            return "Tertulis: " + resolved
        except Exception as e:
            return f"Gagal menulis: {e}"
    return "Tool tidak dikenal: " + name


def agent_loop(request, run, emit):
    routes = request.get("routes") or []
    if not routes:
        raise GatewayError("Belum ada provider dan model. Atur di Pengaturan dulu.")
    log_event("chat", "mulai: " + ", ".join(
        "%s/%s" % (r.get("provider", "?"), r.get("model", "?")) for r in routes))
    messages = [{"role": "system", "content": request.get("system", "")}]
    messages += request.get("messages") or []
    for _ in range(24):
        if run.stopped.is_set():
            emit({"type": "note", "text": "Dihentikan pengguna."})
            return
        text, calls = gateway_chat(routes, messages, emit)
        if not calls:
            log_event("chat", "selesai")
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
                            "workspace": WORKSPACE})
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
        if self.path == "/stop":
            run = RUNS.get(request.get("requestId", ""))
            if run:
                log_event("chat", "dihentikan pengguna")
                run.stop()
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
                log_event("chat-error", str(e))
                emit({"type": "error", "text": str(e)})
            except Exception as e:
                log_event("mesin-error", str(e))
                emit({"type": "error", "text": f"Mesin error: {e}"})
            finally:
                RUNS.pop(request_id, None)
            return
        self.send_json({"error": "tidak ditemukan"}, 404)


if __name__ == "__main__":
    os.makedirs(WORKSPACE, exist_ok=True)
    if not sys.stdin.isatty():
        # First stdin line from the Android app is the bridge token.
        # It is consumed here and never stored in the environment, so
        # /proc/<pid>/environ holds nothing worth stealing.
        TOKEN = sys.stdin.readline().strip()
    log_event("mesin", "jalan versi %s di 127.0.0.1:%d" % (VERSION, PORT))
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
