"""Public, offline MC Bridge smoke test. Only a JDK, Python 3.9+ and the pinned Gson JAR are required.

From the bridge root:
    python tests/common/protocol_test.py --gson /path/to/gson-2.10.1.jar

The test owns two short-lived Java processes and all of their files. It cannot
connect to a configured game server and never downloads or installs anything.
"""

import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
import uuid
from contextlib import contextmanager

HERE = Path(__file__).resolve().parent
SOURCES = HERE.parents[1] / "common" / "src"
LOOPBACK = "127.0.0.1"
GSON_SHA256 = "4241c14a7727c34feea6507ec801318a3d4a90f070e4525681079fb94ee4c593"
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


def require(condition, label):
    if not condition:
        # Never print untrusted frames, credentials or one-time codes.
        raise AssertionError(label)


def jdk_tool(name):
    home = os.environ.get("JAVA_HOME")
    if home:
        name = str(Path(home) / "bin" / (name + (".exe" if os.name == "nt" else "")))
    executable = shutil.which(name)
    require(executable, "Provide a full JDK via JAVA_HOME or PATH")
    return executable


def compile_probe(classes, gson):
    require(hashlib.sha256(gson.read_bytes()).hexdigest() == GSON_SHA256, "Expected the pinned Gson 2.10.1 JAR")
    sources = sorted(SOURCES.rglob("*.java"))
    require(sources, "No common Java sources found")
    javac = jdk_tool("javac")
    version = subprocess.check_output([javac, "-version"], stderr=subprocess.STDOUT, text=True)
    release = [] if "javac 1.8." in version else ["--release", "8"]
    subprocess.run([javac, *release, "-proc:none", "-encoding", "UTF-8", "-cp", gson,
                    "-d", classes, *sources, HERE / "CommonProtocolProbe.java"], check=True, timeout=90)
    outputs = list(classes.rglob("*.class"))
    require(outputs and all(int.from_bytes(p.read_bytes()[6:8], "big") == 52 for p in outputs), "Expected only Java 8 bytecode")
    print(f"Compiled the shared engine and probe with {version.strip()} (class file version 52)")


@contextmanager
def serve(directory, classpath, identity, profile, code):
    with socket.socket() as probe:
        probe.bind((LOOPBACK, 0))
        port = probe.getsockname()[1]
    ready = directory / "ready"
    ready.unlink(missing_ok=True)
    token = secrets.token_urlsafe(32)
    process = subprocess.Popen(
        [jdk_tool("java"), "-cp", classpath, "cn.pixeltail.whitelist.CommonProtocolProbe",
         directory, str(port), identity, profile["uuid"], profile["name"]],
        stdin=subprocess.PIPE, cwd=directory)
    try:
        process.stdin.write(f"{token}\n{code}\n".encode("ascii"))
        process.stdin.flush()
        deadline = time.monotonic() + 25
        while not ready.is_file():
            require(process.poll() is None and time.monotonic() < deadline, "Bridge did not become ready")
            time.sleep(0.05)
        yield port, token, process
    finally:
        try:
            process.communicate(timeout=8)
        except subprocess.TimeoutExpired:
            process.kill()
            process.communicate()
            raise
        require(process.returncode == 0, "Probe failed to stop cleanly")


def auth_check(port, token, identity, expected):
    connection = http.client.HTTPConnection(LOOPBACK, port, timeout=6)
    try:
        connection.request("GET", "/v2/status", headers={
            "Authorization": "Bearer " + token, "X-PixelTail-Server": identity})
        response = connection.getresponse()
        require(response.status == expected, "Unexpected authentication decision")
        require("entries" not in json.loads(response.read()), "Authentication rejection exposed whitelist data")
    finally:
        connection.close()


class Peer:
    """Minimal masked client for this loopback test. No third-party WebSocket library."""

    def __init__(self, connection, stream, identity, private):
        self.connection = connection
        self.stream = stream
        self.identity = identity
        self.private = private
        self.closed = False

    def send(self, opcode, payload):
        size = len(payload)
        require(size <= 65535, "Test request too large")
        length = bytes([size | 128]) if size < 126 else b"\xfe" + size.to_bytes(2, "big")
        mask = secrets.token_bytes(4)
        self.connection.sendall(bytes([128 | opcode]) + length + mask +
                                bytes(value ^ mask[i % 4] for i, value in enumerate(payload)))

    def read(self, size):
        data = self.stream.read(size)
        require(len(data) == size, "Incomplete WebSocket frame")
        return data

    def receive(self):
        while True:
            first, length = self.read(2)
            require(first & 128 and not length & 128, "Expected a complete, unmasked server frame")
            if length >= 126:
                length = int.from_bytes(self.read(2 if length == 126 else 8), "big")
            require(length <= 1024 * 1024, "Oversized server frame")
            body = self.read(length)
            if first == 0x89:
                self.send(10, body)
                continue
            if first == 0x88:
                if not self.closed:
                    self.send(8, body)
                self.closed = True
                return None
            require(first == 0x81, "Unexpected server frame type")
            require(not any(secret.encode() in body for secret in self.private), "Private material in a reply")
            row = json.loads(body)
            require(row["protocol"] == 2 and row["server_identity"] == self.identity, "Wrong protocol or server")
            if row["type"] != "heartbeat":
                return row

    def call(self, method, **params):
        request = uuid.uuid4().hex
        self.send(1, json.dumps({"method": method, "params": params, "req_id": request}).encode())
        result = self.receive()
        require(result and result["type"] == "res" and result["req_id"] == request, "RPC correlation failed")
        return result

    def lease(self):
        lease = self.call("whitelist.lease")
        require(lease["instance_id"] == self.instance and lease["ok"] is True
                and 0 < lease["expires_in_ms"] <= 15000, "Invalid mutation lease")
        return lease["lease_id"]

    def action(self, method, *, expected=True, **params):
        params.setdefault("instance_id", self.instance)
        result = self.call("whitelist." + method, **params)
        require(result["instance_id"] == self.instance and result["ok"] is expected
                and result["verified"] is expected, "Unexpected decision for " + method)
        return result


@contextmanager
def connect(port, token, identity, private):
    with socket.create_connection((LOOPBACK, port), timeout=10) as connection, connection.makefile("rb") as stream:
        key = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        request = (f"GET /v2/ws HTTP/1.1\r\nHost: {LOOPBACK}:{port}\r\n"
                   f"Authorization: Bearer {token}\r\nX-PixelTail-Server: {identity}\r\n"
                   f"Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n"
                   f"Sec-WebSocket-Key: {key}\r\n\r\n")
        connection.sendall(request.encode("ascii"))
        require(stream.readline(256).startswith(b"HTTP/1.1 101 "), "Upgrade failed")
        headers = http.client.parse_headers(stream)
        accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode("ascii")).digest()).decode("ascii")
        require(headers.get("Sec-WebSocket-Accept") == accept and headers.get("X-PixelTail-Server") == identity,
                "Invalid upgrade receipt")
        peer = Peer(connection, stream, identity, [token, *private])
        peer.hello = peer.receive()
        require(peer.hello["type"] == "hello", "No authenticated hello")
        peer.instance = peer.hello["instance_id"]
        try:
            yield peer
        finally:
            if not peer.closed:
                peer.closed = True
                peer.send(8, (1000).to_bytes(2, "big"))
                require(peer.receive() is None, "Missing close acknowledgement")


def stop(peer, process):
    process.stdin.write(b"stop\n")
    process.stdin.flush()
    final = peer.receive()
    require(final["type"] == "server_event" and final["action"] == "stopping"
            and final["instance_id"] == peer.instance, "Missing normal-stop event")
    require(peer.receive() is None, "Missing normal close")


def exercise(root, classpath):
    identity = "probe-" + secrets.token_hex(6)
    profile = {"uuid": str(uuid.uuid4()), "name": "P" + secrets.token_hex(6)}
    owner, other = secrets.token_urlsafe(24), secrets.token_urlsafe(24)
    ticket = uuid.uuid4().hex
    code = "PT-" + "-".join("".join(secrets.choice("ABCDEFGHJKLMNPQRSTUVWXYZ23456789") for _ in range(4))
                             for _ in range(3))
    private = (code, ticket, owner, other)
    with serve(root, classpath, identity, profile, code) as (port, token, process):
        auth_check(port, secrets.token_urlsafe(32), identity, 401)
        auth_check(port, token, identity + "-other", 409)
        with connect(port, token, identity, private) as peer:
            previous = peer.instance
            require(not peer.hello["whitelist_enabled"] and not peer.hello["entries"][0]["managed"],
                    "Initial entry should be manual")
            require("command.kick_uuid" not in peer.hello["capabilities"], "Disabled command was advertised")
            denied = peer.call("command.exec", command="list")
            require(denied["blocked"] and not denied["ok"], "Disabled command was accepted")
            denied = peer.call("whitelist.apply", **profile, owner_token=owner, present=False)
            require(denied["blocked"] and not denied["retryable"], "Disabled removal was not rejected")
            review = peer.action("enable_preview")
            require(review["whitelist_count"] == review["online_count"] == 1 and review["unlisted_online"] == 0,
                    "Wrong admission impact")
            with connect(port, token, identity, private) as second:
                second.action("enable", expected=False, review_id=review["review_id"],
                              confirmed=True, lease_id=second.lease())
                require(not peer.call("status.get")["whitelist_enabled"], "Cross-session change was accepted")
                lease = peer.lease()
                peer.action("enable", review_id=review["review_id"], confirmed=True, lease_id=lease)
                peer.action("enable", expected=False, review_id=review["review_id"], confirmed=True, lease_id=peer.lease())
                peer.action("prompt", **profile, code=code, ticket=ticket)
                second.action("convert", expected=False, **profile, owner_token=owner, ticket=ticket,
                              lease_id=second.lease())
                require(peer.action("convert_check", **profile, owner_token=owner)["state"] == "manual",
                        "A different session took ownership")
                converted = peer.action("convert", **profile, owner_token=owner, ticket=ticket, lease_id=peer.lease())
                require(converted["owned"] and not converted["kicked_online"], "Private conversion failed")
                peer.action("convert", expected=False, **profile, owner_token=owner, ticket=ticket, lease_id=peer.lease())
                peer.action("convert_release", expected=False, **profile, owner_token=other, lease_id=peer.lease())
                peer.action("convert_release", expected=False, **profile, owner_token=owner, lease_id=lease)
                require(peer.action("convert_check", **profile, owner_token=owner)["state"] == "owned",
                        "Unauthorized ownership release")
                require(peer.call("status.get")["fixture_sent"] == 1, "Unexpected prompt count")
            stop(peer, process)
    print("PASS authentication, session isolation, one-use approvals and conversion, write guards, clean close")

    with serve(root, classpath, identity, profile, code) as (port, token, process):
        with connect(port, token, identity, private) as peer:
            require(peer.instance != previous and peer.hello["previous_instance_id"] == previous
                    and peer.hello["previous_exit"] == "clean", "Incorrect restart evidence")
            require(peer.hello["whitelist_enabled"] and peer.hello["entries"][0]["managed"], "Lost persisted state")
            peer.action("convert_release", expected=False, **profile, instance_id=previous,
                        owner_token=owner, lease_id=peer.lease())
            require(peer.action("convert_check", **profile, owner_token=owner)["state"] == "owned",
                    "An old instance changed ownership")
            result = peer.action("convert_release", **profile, owner_token=owner, lease_id=peer.lease())
            require(result["state"] == "manual" and not result["kicked_online"], "Release changed native presence")
            status = peer.call("whitelist.inspect")
            require(status["online_count"] == 1 and len(status["entries"]) == 1
                    and not status["entries"][0]["managed"], "Unexpected whitelist or roster mutation")
            stop(peer, process)
    print("PASS restart, retained ownership, stale-instance rejection, ownership-only release")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gson", type=Path, required=True, help="Local path to Gson 2.10.1")
    gson = parser.parse_args().gson.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="bridge-protocol-") as temporary:
        root = Path(temporary)
        classes = root / "classes"
        classes.mkdir()
        compile_probe(classes, gson)
        exercise(root, os.pathsep.join((str(classes), str(gson))))


if __name__ == "__main__":
    main()
