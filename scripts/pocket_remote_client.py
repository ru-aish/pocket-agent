#!/usr/bin/env python3
"""Local-only, user-started relay for Pocket Agent's authenticated remote MCP."""
import argparse
import base64
import getpass
import http.client
import json
import os
from pathlib import Path
import socket
import socketserver
import stat
import struct
import sys
import uuid
from urllib.parse import urlsplit

MAX_BYTES = 16 * 1024 * 1024
ALLOWED_TOOLS = frozenset({
    "phone_capabilities", "phone_apps", "phone_observe", "phone_screen",
    "phone_shell", "phone_open_app", "phone_act",
})


def parse_endpoint(url):
    parsed = urlsplit(url)
    if (parsed.scheme != "https" or not parsed.hostname or parsed.username is not None
            or parsed.password is not None or parsed.query or parsed.fragment
            or parsed.path != "/mcp"):
        raise ValueError("Use an HTTPS endpoint ending exactly in /mcp")
    return parsed.hostname, parsed.port or 443


class RemoteMcp:
    def __init__(self, url, bearer, connection_factory=http.client.HTTPSConnection):
        self.host, self.port = parse_endpoint(url)
        if not bearer or any(not 33 <= ord(c) <= 126 for c in bearer):
            raise ValueError("Invalid bearer")
        self._bearer = bearer
        self._connection_factory = connection_factory
        self.session = None
        self.protocol = "2025-11-25"

    def _request(self, method, body=None):
        headers = {
            "Authorization": "Bearer " + self._bearer,
            "Accept": "application/json, text/event-stream",
            "Content-Type": "application/json",
            "MCP-Protocol-Version": self.protocol,
        }
        if self.session:
            headers["Mcp-Session-Id"] = self.session
        conn = self._connection_factory(self.host, self.port, timeout=45)
        try:
            conn.request(method, "/mcp", None if body is None else json.dumps(body), headers)
            response = conn.getresponse()
            # http.client does not follow redirects, including credential forwarding.
            data = response.read(MAX_BYTES + 1)
            if len(data) > MAX_BYTES:
                raise RuntimeError("Remote response is too large")
            if not 200 <= response.status < 300:
                raise RuntimeError(f"MCP HTTP {response.status}")
            return response.getheader("Mcp-Session-Id"), json.loads(data) if data else None
        finally:
            conn.close()

    def _rpc(self, method, params=None):
        request_id = str(uuid.uuid4())
        body = {"jsonrpc": "2.0", "id": request_id, "method": method}
        if params is not None:
            body["params"] = params
        session, response = self._request("POST", body)
        if not isinstance(response, dict) or response.get("id") != request_id:
            raise RuntimeError("Invalid MCP response")
        if "error" in response:
            raise RuntimeError("MCP rejected the request")
        return session, response["result"]

    def connect(self):
        self.session, result = self._rpc("initialize", {
            "protocolVersion": self.protocol, "capabilities": {},
            "clientInfo": {"name": "pocket-local-relay", "version": "1"},
        })
        if not self.session:
            raise RuntimeError("Server did not establish an MCP session")
        protocol = result.get("protocolVersion")
        if protocol not in ("2025-11-25", "2025-06-18", "2025-03-26"):
            raise RuntimeError("Unsupported MCP protocol version")
        self.protocol = protocol
        self._request("POST", {"jsonrpc": "2.0", "method": "notifications/initialized"})

    def close(self):
        if self.session:
            try:
                self._request("DELETE")
            finally:
                self.session = None

    def status(self):
        if not self.session:
            return {"connected": False}
        try:
            self._rpc("ping")
            return {"connected": True}
        except (OSError, RuntimeError, ValueError):
            return {"connected": False, "note": "Remote session unavailable; check the phone toggle"}

    def list(self):
        _session, result = self._rpc("tools/list")
        return {"tools": [t for t in result.get("tools", []) if t.get("name") in ALLOWED_TOOLS]}

    def call(self, name, args):
        if name not in ALLOWED_TOOLS or not isinstance(args, dict):
            raise ValueError("Tool is outside local relay scope")
        if args.get("display_target", "virtual") != "virtual":
            raise ValueError("Only virtual displays are allowed")
        if name == "phone_shell" and (args.get("action") not in ("acquire", "capture", "release")
                or set(args) - {"action", "max_image_dimension"}):
            raise ValueError("Remote shell is limited to virtual-display lifecycle and capture")
        _session, result = self._rpc("tools/call", {"name": name, "arguments": args})
        return result


def socket_path():
    # Always ensure the containing directory cannot be replaced by another UID.
    base = Path(os.environ.get("XDG_RUNTIME_DIR", "/tmp"))
    directory = base / f"pocket-agent-relay-{os.getuid()}"
    directory.mkdir(mode=0o700, exist_ok=True)
    info = directory.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o700:
        raise RuntimeError("Relay directory must be private and owned by the current user")
    return directory / "mcp.sock"


class LocalHandler(socketserver.StreamRequestHandler):
    def handle(self):
        peer = self.request.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
        if struct.unpack("3i", peer)[1] != os.getuid():
            return
        self.request.settimeout(10)
        try:
            data = self.rfile.readline(MAX_BYTES + 1)
            if len(data) > MAX_BYTES:
                raise ValueError("Request too large")
            request = json.loads(data)
            action = request.get("action")
            relay = self.server.relay
            if action == "status":
                result = relay.status()
            elif action == "list":
                result = relay.list()
            elif action == "call":
                result = relay.call(request.get("name"), request.get("arguments", {}))
            elif action == "stop":
                self.server.should_stop = True
                result = {"stopping": True}
            else:
                raise ValueError("Unsupported relay action")
            reply = {"ok": True, "result": result}
        except Exception as exc:
            # Avoid printing exception details from the remote service or tool args.
            reply = {"ok": False, "error": (
                str(exc) if type(exc) in (RuntimeError, ValueError)
                else "Relay request failed; check connection and remote access"
            )}
        self.wfile.write(json.dumps(reply).encode() + b"\n")


class LocalServer(socketserver.UnixStreamServer):
    def __init__(self, path, relay):
        self.relay = relay
        self.should_stop = False
        super().__init__(str(path), LocalHandler)
        os.chmod(path, 0o600)


def serve(url, bearer):
    path = socket_path()
    if path.exists() or path.is_symlink():
        raise RuntimeError("Relay socket already exists; stop existing relay first (or remove a stale socket after confirming no relay is running)")
    relay = RemoteMcp(url, bearer)
    old_umask = os.umask(0o177)
    server = None
    try:
        server = LocalServer(path, relay)
        relay.connect()
        print("Remote relay connected. Keep this terminal open; Ctrl-C or 'stop' disconnects.", flush=True)
        server.timeout = 0.5
        while not server.should_stop:
            server.handle_request()
    finally:
        if server:
            server.server_close()
            path.unlink(missing_ok=True)
        os.umask(old_umask)
        try:
            relay.close()
        except Exception:
            print("Server disconnect was not confirmed; switch remote access off on the phone.", file=sys.stderr)


def local_send(request):
    path = socket_path()
    info = path.lstat()
    if not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o600:
        raise RuntimeError("Untrusted relay socket")
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as conn:
        conn.settimeout(55)
        conn.connect(str(path))
        peer = conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
        if struct.unpack("3i", peer)[1] != os.getuid():
            raise RuntimeError("Untrusted relay process")
        conn.sendall(json.dumps(request).encode() + b"\n")
        with conn.makefile("rb") as stream:
            data = stream.readline(MAX_BYTES + 1)
        if len(data) > MAX_BYTES:
            raise RuntimeError("Local relay response is too large")
        return json.loads(data)


def save_image(reply, path):
    """Extract one returned image privately; never print its encoded bytes."""
    content = reply.get("result", {}).get("content", [])
    images = [entry for entry in content if entry.get("type") == "image"]
    if len(images) != 1:
        raise RuntimeError("Expected one screenshot in tool result")
    image = images[0]
    if image.get("mimeType") not in ("image/png", "image/jpeg"):
        raise RuntimeError("Unsupported screenshot MIME type")
    data = base64.b64decode(image["data"], validate=True)
    if len(data) > MAX_BYTES:
        raise RuntimeError("Screenshot is too large")
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as output:
        output.write(data)
    image.pop("data")
    image.update({"saved_path": str(path), "bytes": len(data)})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subs = parser.add_subparsers(dest="action", required=True)
    start = subs.add_parser("start")
    start.add_argument("url")
    for action in ("status", "list", "stop"):
        subs.add_parser(action)
    call = subs.add_parser("call")
    call.add_argument("name")
    arguments = call.add_mutually_exclusive_group()
    arguments.add_argument("--arguments", default="{}", help="JSON tool arguments; omit secrets")
    arguments.add_argument("--arguments-stdin", action="store_true", help="Read JSON from stdin instead of process arguments")
    call.add_argument("--image-out", type=Path, help="Save a returned image to a new mode-0600 file instead of printing base64")
    args = parser.parse_args()
    try:
        if args.action == "start":
            if not sys.stdin.isatty():
                raise RuntimeError("Start the relay from your own interactive terminal")
            serve(args.url, getpass.getpass("Pocket Agent MCP bearer (not ngrok authtoken): "))
        else:
            request = {"action": args.action}
            if args.action == "call":
                payload = sys.stdin.read(MAX_BYTES + 1) if args.arguments_stdin else args.arguments
                if len(payload) > MAX_BYTES:
                    raise ValueError("Arguments too large")
                request.update(name=args.name, arguments=json.loads(payload))
            reply = local_send(request)
            if args.action == "call" and args.image_out and reply.get("ok"):
                save_image(reply, args.image_out)
            print(json.dumps(reply, indent=2))
            return 0 if reply.get("ok") else 1
    except KeyboardInterrupt:
        return 0
    except Exception as exc:
        print(str(exc) if type(exc) in (RuntimeError, ValueError) else
              "Relay unavailable; verify URL, phone toggle, and local socket", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
