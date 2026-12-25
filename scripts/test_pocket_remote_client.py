import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch

from pocket_remote_client import LocalServer, RemoteMcp, local_send, parse_endpoint, save_image


class Reply:
    def __init__(self, status, body, headers=None):
        self.status = status
        self.body = b"" if body is None else json.dumps(body).encode()
        self.headers = headers or {}

    def getheader(self, name):
        return self.headers.get(name)

    def read(self, count):
        return self.body[:count]


class FakeTransport:
    def __init__(self):
        self.requests = []
        self.fail = None

    def __call__(self, host, port, timeout):
        transport = self

        class Connection:
            def request(self, method, path, body, headers):
                self.rpc = json.loads(body) if body else None
                self.method = method
                transport.requests.append((host, port, method, path, self.rpc, headers))

            def getresponse(self):
                if transport.fail:
                    return Reply(transport.fail, {"failure": True})
                if self.method == "DELETE" or "id" not in self.rpc:
                    return Reply(202, None)
                method = self.rpc["method"]
                if method == "initialize":
                    result = {"protocolVersion": "2025-11-25"}
                    headers = {"Mcp-Session-Id": "mock-session"}
                elif method == "tools/list":
                    result = {"tools": [{"name": "phone_apps"}, {"name": "debug_history"}]}
                    headers = {}
                else:
                    result = {"content": [{"type": "text", "text": "synthetic"}]}
                    headers = {}
                return Reply(200, {"jsonrpc": "2.0", "id": self.rpc["id"], "result": result}, headers)

            def close(self):
                pass
        return Connection()


class RelayTests(unittest.TestCase):
    def setUp(self):
        self.transport = FakeTransport()
        self.relay = RemoteMcp("https://test.example/mcp", "test-local-only", self.transport)

    def test_https_only_and_no_credentials_in_url(self):
        for url in ("http://test.example/mcp", "https://a:b@test.example/mcp",
                    "https://test.example/mcp?auth=secret", "https://test.example/other"):
            with self.assertRaises(ValueError):
                parse_endpoint(url)

    def test_handshake_bearer_session_ids_scope_and_delete(self):
        self.relay.connect()
        self.assertEqual(self.relay.list(), {"tools": [{"name": "phone_apps"}]})
        self.relay.call("phone_apps", {})
        self.relay.call("phone_apps", {})
        self.relay.close()
        calls = self.transport.requests
        self.assertNotIn("Mcp-Session-Id", calls[0][5])
        for call in calls:
            self.assertEqual(call[5]["Authorization"], "Bearer test-local-only")
        for call in calls[1:]:
            self.assertEqual(call[5]["Mcp-Session-Id"], "mock-session")
        self.assertEqual(calls[1][4]["method"], "notifications/initialized")
        ids = [c[4]["id"] for c in calls if c[4] and "id" in c[4]]
        self.assertEqual(len(ids), len(set(ids)))
        self.assertEqual(calls[-1][2], "DELETE")
        self.assertIsNone(self.relay.session)

    def test_rejected_scope_never_reaches_transport(self):
        for name, args in (("debug_history", {}), ("phone_act", {"display_target": "physical"}),
                           ("phone_shell", {"action": "exec", "command": "echo synthetic"}),
                           ("phone_shell", {"action": "capture", "display_id": 0})):
            with self.assertRaises(ValueError):
                self.relay.call(name, args)
        self.assertEqual(self.transport.requests, [])

    def test_redirect_not_followed(self):
        self.transport.fail = 302
        with self.assertRaisesRegex(RuntimeError, "MCP HTTP 302"):
            self.relay.connect()
        self.assertEqual(len(self.transport.requests), 1)

    def test_private_image_output_never_overwrites_or_prints_base64(self):
        reply = {"result": {"content": [{"type": "image", "mimeType": "image/png", "data": "c3ludGhldGlj"}]}}
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "image.png"
            save_image(reply, path)
            self.assertEqual(path.read_bytes(), b"synthetic")
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertNotIn("data", reply["result"]["content"][0])
            with self.assertRaises(FileExistsError):
                save_image({"result": {"content": [{"type":"image", "mimeType":"image/png", "data":"c3ludGhldGlj"}]}}, path)

    def test_private_unix_socket_entry_point_and_stop(self):
        self.relay.connect()
        with tempfile.TemporaryDirectory() as temp:
            with patch.dict(os.environ, {"XDG_RUNTIME_DIR": temp}):
                directory = Path(temp) / f"pocket-agent-relay-{os.getuid()}"
                directory.mkdir(mode=0o700)
                path = directory / "mcp.sock"
                server = LocalServer(path, self.relay)
                self.assertEqual(path.stat().st_mode & 0o777, 0o600)
                def run():
                    while not server.should_stop:
                        server.handle_request()
                thread = threading.Thread(target=run, daemon=True)
                thread.start()
                try:
                    self.assertTrue(local_send({"action": "status"})["result"]["connected"])
                    self.assertTrue(local_send({"action": "list"})["ok"])
                    self.assertFalse(local_send({"action": "call", "name": "debug_state"})["ok"])
                    self.assertTrue(local_send({"action": "stop"})["result"]["stopping"])
                    thread.join(2)
                    self.assertFalse(thread.is_alive())
                finally:
                    server.server_close()
        self.relay.close()


if __name__ == "__main__":
    unittest.main()
