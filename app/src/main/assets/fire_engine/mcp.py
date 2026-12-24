"""Minimal MCP client (Model Context Protocol), standard library only.

Supports the two transports Hermes uses without OAuth:
  - stdio: a command/args pair, spoken to over newline-delimited JSON-RPC
  - http:  a URL accepting JSON-RPC POST (plain JSON or SSE response)

Servers are started lazily and cached by their settings fingerprint, so
one server process serves every chat until the settings change. Tools are
exposed to the model as mcp__<server>__<tool>; results are returned as
text (or JSON when the server sends structuredContent). No auth headers,
no resource/prompt exposure, and no tool execution beyond tools/call.
"""

import json
import queue
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

MAX_TOOLS_PER_SERVER = 50
DEFAULT_TIMEOUT = 20
MAX_NAME_LENGTH = 64


class MCPError(Exception):
    pass


def _safe(name):
    out = []
    for ch in str(name):
        out.append(ch if ch.isalnum() or ch in "._-" else "_")
    return "".join(out)[:MAX_NAME_LENGTH] or "server"


def _parse_specs(settings):
    raw = (settings or {}).get("mcpServers") or "[]"
    if isinstance(raw, str):
        raw = json.loads(raw) if raw.strip() else []
    if not isinstance(raw, list):
        raise MCPError("mcpServers harus JSON array")
    if len(raw) > 5:
        raise MCPError("maksimal 5 server MCP")
    specs = []
    for index, item in enumerate(raw[:5]):
        if not isinstance(item, dict):
            raise MCPError("server MCP ke-%d harus object" % (index + 1))
        name = str(item.get("name") or ("server%d" % (index + 1))).strip()
        if not name or len(name) > 64:
            raise MCPError("nama server MCP tidak valid")
        if "url" in item and item["url"]:
            url = str(item["url"]).strip()
            if not url.startswith(("https://", "http://")):
                raise MCPError("URL server %s harus http/https" % name)
            specs.append({"name": name, "url": url,
                          "timeout": int(item.get("timeout") or DEFAULT_TIMEOUT)})
        elif "command" in item and item["command"]:
            command = str(item["command"]).strip()
            if not command:
                raise MCPError("command server %s kosong" % name)
            args = [str(a) for a in (item.get("args") or [])]
            specs.append({"name": name, "command": command, "args": args,
                          "timeout": int(item.get("timeout") or DEFAULT_TIMEOUT)})
        else:
            raise MCPError("server %s butuh url atau command" % name)
    return specs


class _StdioTransport:
    def __init__(self, command, args, timeout):
        self.timeout = timeout
        self.lock = threading.Lock()
        self.lines = queue.Queue()
        self.process = subprocess.Popen(
            [command] + list(args),
            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.PIPE, text=True, bufsize=1)
        threading.Thread(target=self._pump, args=(self.process.stdout,),
                         daemon=True).start()
        threading.Thread(target=self._pump, args=(self.process.stderr,),
                         daemon=True).start()

    def _pump(self, stream):
        try:
            for line in stream:
                self.lines.put(line)
        except Exception:
            self.lines.put("")

    def request(self, request_id, method, params, timeout=None):
        with self.lock:
            message = {"jsonrpc": "2.0", "id": request_id, "method": method,
                       "params": params or {}}
            try:
                self.process.stdin.write(json.dumps(message) + "\n")
                self.process.stdin.flush()
            except Exception as exc:
                raise MCPError("server MCP tidak jalan: %s" % exc)
            deadline = time.time() + (timeout or self.timeout)
            while time.time() < deadline:
                try:
                    line = self.lines.get(
                        timeout=max(0.1, deadline - time.time()))
                except queue.Empty:
                    raise MCPError("waktu habis menunggu %s" % method)
                if not line.strip():
                    continue
                try:
                    message = json.loads(line)
                except ValueError:
                    continue
                if message.get("id") == request_id:
                    if "error" in message:
                        raise MCPError(str(message["error"].get(
                            "message", message["error"])))
                    return message.get("result") or {}
            raise MCPError("waktu habis menunggu %s" % method)


class _HTTPTransport:
    def __init__(self, url, timeout):
        self.url = url
        self.timeout = timeout

    def request(self, request_id, method, params, timeout=None):
        message = {"jsonrpc": "2.0", "id": request_id, "method": method,
                   "params": params or {}}
        request = urllib.request.Request(
            self.url, data=json.dumps(message).encode("utf-8"),
            headers={"Content-Type": "application/json",
                     "Accept": "application/json, text/event-stream"},
            method="POST")
        try:
            with urllib.request.urlopen(
                    request, timeout=timeout or self.timeout) as response:
                content_type = (response.headers.get("Content-Type") or "")
                body = response.read(1024 * 1024)
        except urllib.error.HTTPError as exc:
            raise MCPError("HTTP %d dari server MCP" % exc.code)
        except Exception as exc:
            raise MCPError(str(exc))
        if "text/event-stream" in content_type:
            for line in body.decode("utf-8", "replace").splitlines():
                if line.startswith("data:"):
                    try:
                        message = json.loads(line[5:].strip())
                    except ValueError:
                        continue
                    if message.get("id") == request_id:
                        if "error" in message:
                            raise MCPError(str(message["error"].get(
                                "message", message["error"])))
                        return message.get("result") or {}
            raise MCPError("respons SSE tidak lengkap")
        try:
            message = json.loads(body.decode("utf-8", "replace"))
        except ValueError:
            raise MCPError("respons bukan JSON-RPC")
        if message.get("id") != request_id:
            raise MCPError("id respons tidak cocok")
        if "error" in message:
            raise MCPError(str(message["error"].get("message",
                                                       message["error"])))
        return message.get("result") or {}


class MCPServer:
    def __init__(self, spec):
        self.spec = spec
        self.name = spec["name"]
        self.timeout = int(spec.get("timeout") or DEFAULT_TIMEOUT)
        self.tools = None
        if "url" in spec:
            self.transport = _HTTPTransport(spec["url"], self.timeout)
        else:
            self.transport = _StdioTransport(
                spec["command"], spec.get("args") or [], self.timeout)

    def initialize(self):
        if self.tools is None:
            self.transport.request(1, "initialize", {
                "protocolVersion": "2024-11-05",
                "capabilities": {},
                "clientInfo": {"name": "FireAgent", "version": "0.5.0"},
            }, timeout=min(self.timeout, 15))
            result = self.transport.request(
                2, "tools/list", {}, timeout=min(self.timeout, 20))
            tools = result.get("tools") or []
            if not isinstance(tools, list):
                raise MCPError("tools/list tidak berupa array")
            self.tools = tools[:MAX_TOOLS_PER_SERVER]
        return self.tools

    def call(self, tool_name, arguments):
        self.initialize()
        result = self.transport.request(
            3, "tools/call",
            {"name": tool_name, "arguments": arguments or {}},
            timeout=self.timeout)
        return result


_MANAGERS = {}
_MANAGER_LOCK = threading.Lock()


def _managers(settings):
    specs = _parse_specs(settings)
    key = json.dumps(specs, sort_keys=True, ensure_ascii=False)
    with _MANAGER_LOCK:
        managers = _MANAGERS.get(key)
        if managers is None:
            managers = {}
            for spec in specs:
                try:
                    managers[spec["name"]] = MCPServer(spec)
                except Exception as exc:
                    # Satu server rusak tidak mematikan server
                    # sehat lain; catat nama+penyebabnya, lalu lewati.
                    print("MCP server %s dilewati: %s"
                          % (spec["name"], exc), file=sys.stderr)
                    continue
            _MANAGERS[key] = managers
        return managers


def mcp_tool_schemas(settings):
    """Tool schemas for the model, or [] when MCP is off/broken."""
    try:
        managers = _managers(settings)
    except Exception:
        return []
    schemas = []
    for server_name, server in managers.items():
        try:
            tools = server.initialize()
        except Exception as exc:
            print("MCP server %s gagal initialize: %s"
                  % (server_name, exc), file=sys.stderr)
            continue
        for tool in tools:
            name = str(tool.get("name") or "")
            if not name:
                continue
            input_schema = tool.get("inputSchema") or {
                "type": "object", "properties": {}}
            schemas.append({
                "type": "function",
                "function": {
                    "name": "mcp__%s__%s" % (_safe(server_name), _safe(name)),
                    "description": ("MCP server '%s', tool '%s'. %s" % (
                        server_name, name,
                        (tool.get("description") or "")[:800])).strip(),
                    "parameters": input_schema,
                }}
            )
    return schemas


def mcp_call(tool_name, args, settings):
    managers = _managers(settings)
    for server_name, server in managers.items():
        prefix = "mcp__%s__" % _safe(server_name)
        if tool_name.startswith(prefix):
            tool_name = tool_name[len(prefix):]
            result = server.call(tool_name, args or {})
            content = result.get("content")
            if isinstance(content, list):
                parts = []
                for item in content:
                    if isinstance(item, dict) and item.get("type") == "text":
                        parts.append(str(item.get("text", "")))
                if parts:
                    return "\n".join(parts)
            if result.get("structuredContent") is not None:
                return json.dumps(result["structuredContent"],
                                  ensure_ascii=False)
            return json.dumps(result, ensure_ascii=False)
    raise MCPError("tool MCP tidak ditemukan: " + str(tool_name))