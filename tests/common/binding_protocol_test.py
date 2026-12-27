"""Loopback checks for the optional /qqbind and timeout capabilities, with a fake monotonic clock."""
import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import tempfile
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parent))
from protocol_test import GSON_SHA256, HERE, LOOPBACK, SOURCES, connect, jdk_tool, require


@contextmanager
def fixture(folder, gson, identity, profile, code):
    classes = folder / "classes"
    classes.mkdir()
    require(hashlib.sha256(gson.read_bytes()).hexdigest() == GSON_SHA256, "Expected the pinned Gson")
    javac = jdk_tool("javac")
    banner = subprocess.check_output([javac, "-version"], stderr=subprocess.STDOUT, text=True)
    release = [] if "javac 1.8." in banner else ["--release", "8"]
    subprocess.run([javac, *release, "-proc:none", "-encoding", "UTF-8", "-cp", gson, "-d", classes,
                    *sorted(SOURCES.rglob("*.java")), HERE / "BindingProtocolProbe.java"],
                   cwd=folder, check=True, timeout=75)
    require(all(int.from_bytes(path.read_bytes()[6:8], "big") == 52 for path in classes.rglob("*.class")),
            "Not Java 8 bytecode")
    with socket.socket() as probe:
        probe.bind((LOOPBACK, 0))
        port = probe.getsockname()[1]
    token = secrets.token_urlsafe(32)
    proc = subprocess.Popen([jdk_tool("java"), "-cp", os.pathsep.join(map(str, (classes, gson))),
                             "cn.pixeltail.whitelist.BindingProtocolProbe", str(folder), str(port), identity,
                             profile["uuid"], profile["name"]], cwd=folder, stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8")
    try:
        def control(command):
            proc.stdin.write(command + "\n")
            proc.stdin.flush()
            value = proc.stdout.readline().strip()
            require(value and code not in value and token not in value, "Invalid synthetic control reply")
            if command != "summary":
                require(value == "ok", "Unexpected fixture state")
            return value.split()
        proc.stdin.write(token + "\n" + code + "\n")
        proc.stdin.flush()
        require(proc.stdout.readline().strip() == "ready", "Bridge did not become ready")
        yield port, token, control
    finally:
        try:
            out, err = proc.communicate("stop\n", timeout=8)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.communicate()
            raise
        require(proc.returncode == 0 and not any(item in out + err for item in (code, token)),
                "Private data reached logs or the fixture exited abnormally")


def exercise(work, gson):
    identity = "binding-" + uuid.uuid4().hex[:8]
    profile = {"uuid": str(uuid.uuid4()), "name": "TestAccount"}
    owner = secrets.token_urlsafe(24)
    code = "PT-" + "-".join("".join(secrets.choice("ABCDEFGHJKLMNPQRSTUVWXYZ23456789") for _ in range(4))
                            for _ in range(3))
    private = [code, owner]
    with fixture(work, gson, identity, profile, code) as (port, token, control):
        control("help")
        require(control("summary")[0] == "help", "Local help needs a socket")
        control("status")
        require(control("summary")[0] == "status", "No local offline reply")

        def request(action, *peers):
            control("+4")
            control(action)
            rows = [peer.receive() for peer in peers]
            require(len({row["seq"] for row in rows}) == 1, "Event counters differ")
            keys = [row["request_id"] for row in rows]
            require(len(set(keys)) == len(keys), "Request IDs crossed connections")
            for peer, row in zip(peers, rows):
                require(row["type"] == "binding_request" and row["instance_id"] == peer.instance
                        and row["uuid"] == profile["uuid"] and row["name"] == profile["name"]
                        and row["action"] == action and row["at_ms"] > 0
                        and re.fullmatch(r"[0-9a-f]{32}", row["request_id"]), "Bad command event")
            return keys

        with connect(port, token, identity, private) as peer:
            require(peer.hello["bridge_release"] == "0.6.0" and
                    {"whitelist.bind_command", "whitelist.bind_timeout"} <= set(peer.hello["capabilities"]),
                    "Capabilities missing")
            require(peer.call("command.exec", command="qqbind")["blocked"], "Remote dispatch was allowed")

            def prompt(key=None, expected=False, client=peer):
                ticket = uuid.uuid4().hex
                client.private.append(ticket)
                fields = {} if key is None else {"request_id": key}
                result = client.action("prompt", expected=expected, code=code, ticket=ticket, **profile, **fields)
                if expected:
                    require(result["state"] == "prompted", "Missing delivery confirmation")
                return ticket

            def reply(key, reason="eligible", expected=True, client=peer):
                return client.action("bind_reply", expected=expected, request_id=key, reason=reason, **profile)

            def notice(seconds, expected=True, client=peer, **fields):
                value = client.action("bind_notice", expected=expected, remaining_seconds=seconds, **profile, **fields)
                if expected:
                    require(value["state"] == ("checked" if fields.get("probe") else "notified")
                            and re.fullmatch("[a-f0-9]{32}", value["entry_id"]), "Bad notice")
                return value

            def expire(row, expected=False, client=peer, **overrides):
                fields = {"guard": row["guard"], "entry_id": row["entry_id"], "lease_id": client.lease()}
                fields.update(overrides)
                return client.action("bind_expire", expected=expected, **profile, **fields)

            prompt()
            # A malformed caller cannot make the correlation ID echo a private code.
            peer.send(1, json.dumps({"req_id": "bad-" + code, "method": "whitelist.prompt",
                                     "params": {}}).encode())
            require(peer.receive()["req_id"] == "", "Sensitive request ID was reflected")
            with connect(port, token, identity, private) as second:
                first, other = request("status", peer, second)
                control("code")  # local cooldown, no duplicate request on either peer
                prompt(first)
                reply(other, expected=False)
                reply(first, reason="custom", expected=False)
                require(reply(first)["state"] == "replied", "Status not acknowledged")
                reply(other, expected=False, client=second)
                first, other = request("code", peer, second)
                prompt(first, client=second)
                old = prompt(first, True)
                require(control("summary")[1] == "1", "Wrong code count")
                control("+61")
                first, _ = request("code", peer, second)
                fresh = prompt(first, True)
                peer.action("convert", expected=False, **profile, ticket=old, owner_token=owner, lease_id=peer.lease())
                control("command")
                peer.action("convert", expected=False, **profile, ticket=fresh, owner_token=owner, lease_id=peer.lease())
                control("command")
                peer.action("convert", expected=False, **profile, ticket=fresh, owner_token=owner, lease_id=peer.lease())
                require(control("summary")[3] == "0", "Old code was still accepted")
                control("+61")
                first, _ = request("code", peer, second)
                control("rejoin")
                prompt(first)
                first, _ = request("status", peer, second)
                control("+31")
                reply(first, expected=False)
                control("mode broken")
                first, _ = request("code", peer, second)
                prompt(first)
                control("mode normal")
                require(control("summary")[1] == "2", "Unconfirmed delivery reported as successful")
                for invalid in (-2, 1801, "4", 0.5, True):
                    notice(invalid, expected=False)
                notice(1, expected=False, group_hint="密码")
                notice(1, expected=False, probe="yes")
                require("guard" not in notice(-1) and control("summary")[0] == "reminder", "Reminder armed a timer")
                require("guard" not in notice(0), "Zero started a timer")
                control("mode drop")
                notice(1, expected=False)
                before = control("summary")[2]
                control("mode delayed")
                notice(1, expected=False)
                control("resume")
                require(control("summary")[2] == before, "Deferred notice survived expiration")
                control("mode normal")
                require("guard" not in notice(5, probe=True), "Undelivered notice armed a timer")
                countdown = notice(61, group_hint="Test")
                require(control("summary")[0] == "two-minutes", "Missing rounded notice")
                previous = countdown
                require("guard" not in notice(-1), "Plain reminder exposed an old guard")
                expire(previous)
                countdown = notice(1)
                require(countdown["guard"] != previous["guard"], "A disabled guard was reactivated")
                require(countdown["guard"] == notice(1)["guard"], "An early reminder reset the guard")
                require(countdown["guard"] == notice(0)["guard"], "Zero replaced an existing guard")
                require(countdown["guard"] == notice(0, probe=True)["guard"], "Probe rotated guard")
                other = notice(0, client=second, probe=True)
                require("guard" not in other, "Guard leaked to another connection")
                control("+60")
                require(expire(countdown)["error_code"] == "too_early", "Premature timeout")
                control("+1")
                expire(countdown, client=second)
                expire(countdown, entry_id=uuid.uuid4().hex)
                expire(countdown, lease_id=second.lease())
                result = expire(countdown, True)
                require(result["state"] == "removed" and result["kicked_online"], "Removal evidence missing")
                expire(countdown)
                require(control("summary")[3:6] == ["1", "1", "0"], "Removal repeated")

            control("entry")
            notice(1, expected=False, entry_id=countdown["entry_id"])
            countdown = notice(1)
            control("+1")
            control("rejoin")
            expire(countdown)
            require(notice(1, probe=True)["entry_id"] == countdown["entry_id"], "Relog changed entry identity")
            control("op")
            require(notice(1, expected=False)["state"] == "exempt", "Operator not exempt")
            control("op")
            control("mode op-unknown")
            require(notice(1, expected=False)["state"] == "exempt", "Unknown operator status armed a timer")
            control("mode normal")
            for flag in ("op", "enabled", "entry", "offline", "command"):
                active = notice(1)
                control("+1")
                control(flag)
                expire(active)
                if flag == "offline":
                    control("rejoin")
                elif flag != "entry":
                    control(flag)
            require(control("summary")[3:6] == ["1", "1", "0"], "Bad session mutated the list")
            for mode in ("partial", "fail", "late-op"):
                active = notice(1)
                control("+1")
                control("mode " + mode)
                expire(active)
                expire(active)
                control("mode normal")
                if mode == "late-op":
                    control("op")
            require(control("summary")[3:] == ["4", "1", "3", "free"], "Failed transfer not compensated")
            active = notice(1)
        with connect(port, token, identity, private) as peer2:
            control("+1")
            expire(active, client=peer2)
            control("mode no-kick")
            active = notice(1, client=peer2)
            control("+1")
            require(not expire(active, True, peer2)["kicked_online"], "Invented kick")
            control("entry")
            active = notice(1, client=peer2)
            control("+1")
            control("mode foreign")
            expire(active, client=peer2)
            require(control("summary")[3:] == ["6", "2", "3", "owned"], "A foreign entry was released")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gson", required=True, type=Path)
    parser.add_argument("--work", type=Path)
    args = parser.parse_args()
    if args.work:
        args.work.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="binding-", dir=args.work) as tmp:
        exercise(Path(tmp).resolve(), args.gson.resolve())
    print("Binding protocol checks completed on loopback with synthetic identities")


if __name__ == "__main__":
    main()
