"""End-to-end tests: real HTTP server + real tools, fake provider.

These cover the journeys the phone actually makes (health, chat SSE
with tool calls, signed approval, plugin catalog,
background mode) instead of only unit-testing the pieces. The model
is replaced by a scripted gateway; everything else -- Handler,
agent_loop, run_tool, path policy, verification ledger, session
files -- is the production code path.
"""
import base64
import hashlib
import http.client
import importlib.util
import json
import pathlib
import tempfile
import threading
import time
import unittest
from http.server import ThreadingHTTPServer

ASSETS = pathlib.Path(__file__).parent.parent / "app/src/main/assets"
spec = importlib.util.spec_from_file_location("engine", ASSETS / "engine.py")
engine = importlib.util.module_from_spec(spec)
spec.loader.exec_module(engine)


def b64url(raw):
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def sign_approval(private_scalar, message):
    """Deterministic ECDSA P-256 signing for tests (RFC 6979 style k
    derived from the key+message; test-only, never shipped in engine)."""
    digest = hashlib.sha256(message.encode()).digest()
    z = int.from_bytes(digest, "big")
    k = int.from_bytes(hashlib.sha256(
        private_scalar.to_bytes(32, "big") + digest).digest(),
        "big") % (engine._N - 1) + 1
    point = engine._ec_mul(k, engine._G)
    r = point[0] % engine._N
    s = pow(k, -1, engine._N) * (z + r * private_scalar) % engine._N
    return b64url(r.to_bytes(32, "big") + s.to_bytes(32, "big"))


class E2ETest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.mkdtemp()
        names = {
            "FIRE_HOME": self.folder,
            "SESSION_DIR": self.folder + "/session",
            "PLUGINS_DIR": self.folder + "/plugins",
            "SKILLS_DIR": self.folder + "/skills",
            "PROCESS_LOG_DIR": self.folder + "/process-logs",
            "CHECKPOINT_DIR": self.folder + "/checkpoints",
            "CACHE_PATH": self.folder + "/cache.json",
            "MEMORY_PATH": self.folder + "/memory.json",
            "MEMORY_MD_PATH": self.folder + "/MEMORY.md",
            "USER_MD_PATH": self.folder + "/USER.md",
            "TODO_PATH": self.folder + "/todo.json",
            "PROCESSES_PATH": self.folder + "/processes.json",
            "SCHEDULES_PATH": self.folder + "/schedules.json",
            "PHONE_STATUS_PATH": self.folder + "/phone_status.json",
            "LOG_PATH": self.folder + "/agent.log",
            "APPROVAL_LOG_PATH": self.folder + "/approvals.log",
            "CONFIG_PATH": self.folder + "/config.yaml",
            "VERSION_FILE": self.folder + "/fire_agent_version",
            "WORKSPACE": self.folder + "/workspace",
            "TOKEN": "token-e2e",
        }
        for name, value in names.items():
            original = getattr(engine, name)
            setattr(engine, name, value)
            self.addCleanup(setattr, engine, name, original)
        pathlib.Path(self.folder + "/workspace").mkdir(
            parents=True, exist_ok=True)
        engine._FROZEN_CONTEXT.clear()
        self.addCleanup(engine._FROZEN_CONTEXT.clear)
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), engine.Handler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(
            target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)

    def post(self, path, body, token="token-e2e"):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        conn.request("POST", path, body=json.dumps(body),
                     headers={"Content-Type": "application/json",
                              "X-Sandalwood-Token": token})
        response = conn.getresponse()
        raw = response.read()
        conn.close()
        return response.status, raw

    def post_json(self, path, body, token="token-e2e"):
        status, raw = self.post(path, body, token)
        return status, json.loads(raw or b"{}")

    def script_gateway(self, responses):
        original = engine.gateway_chat
        queue = list(responses)

        def fake_gateway(routes, messages, emit, tools=None,
                         tool_choice=None):
            text, calls = queue.pop(0)
            if text:
                emit({"type": "delta", "text": text})
            return text, calls

        engine.gateway_chat = fake_gateway
        self.addCleanup(setattr, engine, "gateway_chat", original)
        return queue

    def chat_body(self, text, session="e2e-sesi"):
        return {
            "requestId": "e2e-" + session,
            "sessionId": session,
            "routes": [{"provider": "openrouter", "model": "model-uji"}],
            "messages": [{"role": "user", "content": text}],
            "system": "sistem uji",
            "settings": {"workingDirectory": self.folder + "/workspace",
                         "autoMemory": False},
        }

    def test_health_auth_and_unknown_route(self):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        conn.request("GET", "/health")
        response = conn.getresponse()
        data = json.loads(response.read())
        conn.close()
        self.assertEqual(response.status, 200)
        self.assertEqual(data["version"], engine.VERSION)
        self.assertIn("openrouter", data["providers"])
        status, _ = self.post_json("/approvals", {}, token="salah")
        self.assertEqual(status, 401)
        status, _ = self.post_json("/tidak-ada", {})
        self.assertEqual(status, 404)

    def test_chat_http_write_verify_and_session_saved(self):
        target = self.folder + "/workspace/bukti.txt"
        self.script_gateway([
            ("", [{"id": "1", "name": "write_file",
                   "arguments": json.dumps(
                       {"path": target, "content": "marker-e2e\n"})}]) ,
            ("", [{"id": "2", "name": "terminal",
                   "arguments": json.dumps(
                       {"command": "grep marker-e2e " + target})}]) ,
            ("Selesai, marker-e2e terverifikasi.", []),
        ])
        status, raw = self.post(
            "/chat", self.chat_body("buatkan file bukti dan verifikasi"))
        self.assertEqual(status, 200)
        events = [json.loads(line[5:]) for line in raw.decode().splitlines()
                  if line.startswith("data:")]
        kinds = [e["type"] for e in events]
        self.assertIn("tool_call", kinds)   # visible tool cards
        self.assertEqual(kinds[-1], "done")
        deltas = "".join(e.get("text", "") for e in events
                         if e["type"] == "delta")
        self.assertIn("terverifikasi", deltas)
        self.assertEqual(pathlib.Path(target).read_text(), "marker-e2e\n")
        saved = engine.load_session("e2e-sesi")
        self.assertIsNotNone(saved)
        self.assertIn("terverifikasi", saved["finalText"])

    def test_chat_http_no_tool_claim_held_then_real_tool(self):
        target = self.folder + "/workspace/jujur.txt"
        self.script_gateway([
            ("Selesai, sudah dibuat!", []),  # narration, no tool
            ("", [{"id": "1", "name": "write_file",
                   "arguments": json.dumps(
                       {"path": target, "content": "nyata\n"})}]) ,
            ("", [{"id": "2", "name": "read_file",
                   "arguments": json.dumps({"path": target})}]) ,
            ("Selesai, file nyata dan terbaca.", []),
        ])
        status, raw = self.post(
            "/chat", self.chat_body("buatkan file jujur", "e2e-jujur"))
        self.assertEqual(status, 200)
        deltas = "".join(
            json.loads(line[5:]).get("text", "")
            for line in raw.decode().splitlines()
            if line.startswith("data:")
            and json.loads(line[5:])["type"] == "delta")
        self.assertNotIn("Selesai, sudah dibuat!", deltas)
        self.assertIn("nyata", deltas)
        self.assertTrue(pathlib.Path(target).exists())


    def start_approval(self, request_id):
        """Pending approval harness without a test endpoint."""
        run = engine.Run(request_id=request_id)
        engine.RUNS[request_id] = run
        self.addCleanup(engine.RUNS.pop, request_id, None)
        def work():
            try:
                engine.ask_approval(
                    run, lambda e: None, "Uji kartu persetujuan")
            finally:
                engine.RUNS.pop(request_id, None)
        threading.Thread(target=work, daemon=True).start()
        return request_id

    def test_signed_approval_decision_round_trip(self):
        private_scalar = 0x1234567890ABCDEF1234567890ABCDEF12345678
        public = engine._ec_mul(private_scalar, engine._G)
        original_pubkey = engine.APPROVAL_PUBKEY
        engine.APPROVAL_PUBKEY = b64url(
            public[0].to_bytes(32, "big") + public[1].to_bytes(32, "big"))
        self.addCleanup(setattr, engine, "APPROVAL_PUBKEY", original_pubkey)
        request_id = self.start_approval("e2e-approval")
        pending = []
        for _ in range(50):
            _, body = self.post_json("/approvals", {})
            pending = [p for p in body["pending"]
                       if p["requestId"] == request_id]
            if pending:
                break
            time.sleep(0.1)
        self.assertEqual(len(pending), 1)
        approval_id = pending[0]["id"]
        # Token alone (no signature) is refused and the card stays.
        status, _ = self.post_json("/approve", {
            "requestId": request_id, "approvalId": approval_id,
            "approved": True})
        self.assertEqual(status, 403)
        # A real Keystore-style signature over the exact message works.
        message = engine.approval_decision_message(
            request_id, approval_id, "once")
        status, body = self.post_json("/approve", {
            "requestId": request_id, "approvalId": approval_id,
            "approved": True, "decision": "once",
            "signature": sign_approval(private_scalar, message)})
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"])
        for _ in range(50):
            _, body = self.post_json("/approvals", {})
            if not [p for p in body["pending"]
                    if p["requestId"] == request_id]:
                break
            time.sleep(0.1)
        else:
            self.fail("persetujuan masih pending sesudah keputusan sah")

    def test_approval_tell_with_reason(self):
        private_scalar = 0x1234567890ABCDEF1234567890ABCDEF12345678
        public = engine._ec_mul(private_scalar, engine._G)
        original_pubkey = engine.APPROVAL_PUBKEY
        engine.APPROVAL_PUBKEY = b64url(
            public[0].to_bytes(32, "big") + public[1].to_bytes(32, "big"))
        self.addCleanup(setattr, engine, "APPROVAL_PUBKEY", original_pubkey)
        request_id = self.start_approval("e2e-approval-tell")
        pending = []
        for _ in range(50):
            _, body = self.post_json("/approvals", {})
            pending = [p for p in body["pending"]
                       if p["requestId"] == request_id]
            if pending:
                break
            time.sleep(0.1)
        approval_id = pending[0]["id"]
        # Tell without reason is refused, card stays.
        status, _ = self.post_json("/approve", {
            "requestId": request_id, "approvalId": approval_id,
            "approved": False, "decision": "tell", "reason": "  ",
            "signature": sign_approval(
                private_scalar, engine.approval_decision_message(
                    request_id, approval_id, "tell"))})
        self.assertEqual(status, 400)
        # Wrong signature (reason not signed) is refused.
        status, _ = self.post_json("/approve", {
            "requestId": request_id, "approvalId": approval_id,
            "approved": False, "decision": "tell",
            "reason": "jangan hapus file itu",
            "signature": sign_approval(
                private_scalar, engine.approval_decision_message(
                    request_id, approval_id, "tell"))})
        self.assertEqual(status, 403)
        # Correct tell: reason signed, accepted as rejection.
        message = engine.approval_decision_message(
            request_id, approval_id, "tell", "jangan hapus file itu")
        status, body = self.post_json("/approve", {
            "requestId": request_id, "approvalId": approval_id,
            "approved": False, "decision": "tell",
            "reason": "jangan hapus file itu",
            "signature": sign_approval(private_scalar, message)})
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"])
        run = engine.RUNS.get(request_id)
        self.assertEqual(run._last_approval_reason,
                         "jangan hapus file itu")

    def test_plugin_catalog_endpoint(self):
        status, body = self.post_json(
            "/plugin-catalog", {"action": "list"})
        self.assertEqual(status, 200)
        names = {entry["name"] for entry in body["catalog"]}
        self.assertIn("hitung", names)
        status, body = self.post_json(
            "/plugin-catalog", {"action": "install", "name": "hitung"})
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"])
        installed = pathlib.Path(self.folder + "/plugins/hitung.py")
        self.assertTrue(installed.exists())
        status, body = self.post_json(
            "/plugin-catalog", {"action": "remove", "name": "hitung"})
        self.assertTrue(body["ok"])
        self.assertFalse(installed.exists())

    def test_background_run_completes_and_reports(self):
        self.script_gateway([("Tugas latar selesai.", [])])
        status, started = self.post_json("/background", {
            "requestId": "e2e-latar", "sessionId": "e2e-latar-sesi",
            "routes": [{"provider": "openrouter", "model": "model-uji"}],
            "messages": [{"role": "user", "content": "apa kabar?"}],
            "system": "sistem uji",
            "settings": {"workingDirectory": self.folder + "/workspace",
                         "autoMemory": False},
        })
        self.assertEqual(status, 200)
        self.assertEqual(started["requestId"], "e2e-latar")
        state = {}
        for _ in range(100):
            _, state = self.post_json(
                "/background/status", {"requestId": "e2e-latar"})
            if state.get("status") in ("selesai", "gagal", "dihentikan"):
                break
            time.sleep(0.1)
        self.assertEqual(state.get("status"), "selesai", state)
        self.assertIn("Tugas latar selesai", state.get("text", ""))


if __name__ == "__main__":
    unittest.main()
