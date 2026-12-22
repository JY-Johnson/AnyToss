"""Offline tests. All Java and Android executables are simulated."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

import anytoss_mcp as m


PIN, CERT = "a" * 64, "b" * 64
APK = b"mock APK"
HASH = hashlib.sha256(APK).hexdigest()


class Tests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name).resolve()
        self.policy = self.base / "client/agent/policy.json"
        self.policy.parent.mkdir(parents=True)
        self.folder = self.base / "files"
        self.folder.mkdir()
        self.apk = self.folder / "安卓样例.apk"
        self.apk.write_bytes(APK)
        self.cfg = dict(enabled=True, expires=int(time.time()) + 600,
                        devices={"平板": PIN}, pull_devices={"手机": PIN}, folders={"发件": str(self.folder)},
                        tests={"真机": dict(serial="test-serial", package="org.sample", marker="主页",
                                         actions=list(m.ACTIONS), sha256=HASH, certificate=CERT)})
        self.save()
        self.s = m.Service(self.policy, self.fake)
        self.addCleanup(self.s.close)
        self.s.pairfile.write_text(json.dumps({PIN: dict(host="192.168.31.230", fingerprint=PIN)}))
        self.ref = self.s.call("files_list", dict(folder="发件"))["items"][0]["file"]
        for key, value in (("sdk", self.base), ("java", "java")):
            tool = patch.object(m, key, return_value=value)
            tool.start()
            self.addCleanup(tool.stop)
        (self.base / "build-tools/35.0.0").mkdir(parents=True)
        self.installed, self.locked, self.rc, self.marker = False, False, 0, "主页"
        self.calls = []
        self.hash = HASH

    def save(self):
        self.policy.write_text(json.dumps(self.cfg))

    def fake(self, args, guard, timeout=30):
        guard()
        args = list(map(str, args))
        self.calls.append(args)
        if "pull-list" in args:
            return 0, b"ITEM photo.jpg\nITEM note.txt\n"
        if "pull-get" in args:
            dest = Path(args[-1])
            out = dest / "photo.jpg"
            out.write_bytes(b"pulled-bytes")
            h = hashlib.sha256(b"pulled-bytes").hexdigest().encode()
            return 0, str(out).encode() + b"\nSHA-256 " + h + b"\n"
        if "send" in args:
            self.assertEqual(args[-3:-1], ["192.168.31.230", PIN])
            self.assertEqual(Path(args[-1]).read_bytes(), APK)
            self.assertNotEqual(Path(args[-1]), self.apk)
            return self.rc, ("SHA-256 " + self.hash + "\r\n").encode()
        if "verify" in args:
            return 0, ("Signer #1 certificate SHA-256 digest: " + CERT).encode()
        if "badging" in args:
            return 0, b"package: name='org.sample' versionCode='42'\nlaunchable-activity: name='org.sample.Main'"
        self.assertEqual(args[1:3], ["-s", "test-serial"])
        cmd = " ".join(args[3:])
        if cmd.startswith("install -r "):
            self.installed = True
            return 0, b"Success"
        if cmd.startswith("shell am start -W "):
            return 0, b"Status: ok"
        if cmd.startswith("shell input "):
            return 0, b""
        if cmd == "exec-out screencap -p":
            return 0, b"\x89PNG\r\n\x1a\nfakeIEND"
        responses = {"get-state": "device", "shell dumpsys window policy": "showing=true" if self.locked else "showing=false",
                     "shell dumpsys power": "mWakefulness=Awake",
                     "shell dumpsys package org.sample": "versionCode=42" if self.installed else "Unable to find package",
                     "shell pm path org.sample": "package:/data/app/pkg/base.apk",
                     "shell toybox sha256sum /data/app/pkg/base.apk": self.hash + "  /data/app/pkg/base.apk",
                     "shell dumpsys window windows": "mCurrentFocus=Window{u0 org.sample/.Main}",
                     "exec-out uiautomator dump /dev/tty": f'<hierarchy><node package="org.sample" text="{self.marker}"/></hierarchy>',
                     "shell pidof org.sample": "23123", "logcat -d --pid=23123 -t 150": "sensitive logs"}
        return 0, responses[cmd].encode()

    def transfer(self):
        return self.s.call("transfer_create", dict(files=[self.ref], targets=["平板"]))["task"]

    def plan(self):
        return self.s.call("test_plan", dict(file=self.ref, targets=["真机"], actions=list(m.ACTIONS)))["plan"]

    def wait(self, task):
        for _ in range(200):
            status = self.s.call("task_status", dict(task=task))
            if status["state"] not in ("queued", "running"):
                return status
            time.sleep(.01)
        self.fail("worker did not complete")

    def run_plan(self, plan):
        task = self.s.call("test_run", dict(plan=plan))["task"]
        return self.wait(task)["results"][0]

    def test_stdio(self):
        commands = [dict(method="initialize", params=dict(protocolVersion="2025-06-18"), id=1),
                    dict(method="notifications/initialized"), dict(method="tools/list", id=2),
                    dict(method="tools/call", id=3, params=dict(name="devices_list"))]
        raw = "".join(json.dumps(dict(jsonrpc="2.0", **cmd)) + "\n" for cmd in commands).encode()
        result = subprocess.run([sys.executable, "-B", m.__file__, "--config", self.policy], input=raw,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10, check=True)
        data = [json.loads(line)["result"] for line in result.stdout.splitlines()]
        self.assertEqual(len(data), 3)
        self.assertEqual(data[0]["protocolVersion"], "2025-06-18")
        self.assertEqual(len(data[1]["tools"]), len(m.TOOLS))
        self.assertEqual(json.loads(data[2]["content"][0]["text"])["recipients"], ["平板"])
        self.assertNotIn(PIN.encode(), result.stdout)
        self.assertNotIn(b"test-serial", result.stdout)

    def test_reject_arbitrary_inputs(self):
        for name, args in [("shell", {}), ("files_list", dict(folder="..\\..")),
                           ("files_list", dict(folder="发件", path="other")),
                           ("transfer_create", dict(files=["outside"], targets=["平板"])),
                           ("test_plan", dict(file=self.ref, actions=["install", "shell"], targets=["真机"]))]:
            with self.assertRaises(m.Denied):
                self.s.call(name, args)
        self.assertFalse(self.calls)

    def test_no_policy_and_expiry(self):
        self.policy.unlink()
        with self.assertRaises(m.Denied):
            self.transfer()
        self.cfg["expires"] = 1
        self.save()
        with self.assertRaises(m.Denied):
            self.transfer()

    def test_hardlinks_hidden_and_nested_files(self):
        (self.folder / "linked").hardlink_to(self.apk)
        (self.folder / ".private").touch()
        (self.folder / "nested").mkdir()
        (self.folder / "nested/data").touch()
        self.assertFalse(self.s.call("files_list", dict(folder="发件"))["items"])
        self.assertEqual(self.wait(self.transfer())["state"], "partial_failure")
        self.assertFalse(self.calls)

    def test_receipts(self):
        for rc, digest, expected in [(0, HASH, "delivered"), (0, CERT, "delivery_unconfirmed"),
                                     (2, HASH, "refused"), (3, HASH, "delivery_unconfirmed")]:
            self.rc, self.hash = rc, digest
            self.assertEqual(self.wait(self.transfer())["results"][0]["status"], expected)
        self.s.pairfile.unlink()
        self.assertRaises(m.Denied, self.transfer)

    def test_batch_and_revoke_during_send(self):
        (self.folder / "second").write_bytes(APK)
        refs = [x["file"] for x in self.s.call("files_list", dict(folder="发件"))["items"]]
        def revoked(argv, guard, timeout):
            self.policy.unlink()
            return self.fake(argv, guard, timeout)
        self.s.run = revoked
        task = self.s.call("transfer_create", dict(files=refs, targets=["平板"]))["task"]
        result = self.wait(task)
        self.assertEqual(result["state"], "missing_or_invalid_policy")
        self.assertEqual(len(result["results"]), 1)
        self.assertFalse(self.calls)

    def test_cancel(self):
        entry, resume = threading.Event(), threading.Event()
        def pause(argv, guard, timeout):
            entry.set()
            resume.wait(2)
            return self.fake(argv, guard, timeout)
        self.s.run = pause
        task = self.transfer()
        self.assertTrue(entry.wait(2))
        self.s.call("task_cancel", dict(task=task))
        resume.set()
        self.assertEqual(self.wait(task)["state"], "cancelled")
        self.assertFalse(self.calls)

    def test_lab_full_and_replay(self):
        plan = self.plan()
        result = self.run_plan(plan)
        self.assertEqual(result["status"], "passed")
        self.assertEqual(result["home"], "marker_verified")
        self.assertTrue(self.installed)
        self.assertEqual(len(list((self.policy.parent / "evidence").glob("*/*"))), 4)
        self.assertNotIn("sensitive logs", (self.policy.parent / "audit.jsonl").read_text(encoding="utf8"))
        self.assertRaises(m.Denied, self.run_plan, plan)
        self.assertEqual(self.run_plan(self.plan())["installation"], "already_installed_verified")

    def test_locked_and_marker_missing(self):
        self.locked = True
        self.assertEqual(self.run_plan(self.plan())["status"], "unlock_required")
        self.assertFalse(self.installed)
        self.locked, self.marker = False, "别的页面"
        self.assertEqual(self.run_plan(self.plan())["status"], "marker_not_found")

    def test_no_overwrite_same_version_other_binary(self):
        self.installed, self.hash = True, PIN
        self.assertEqual(self.run_plan(self.plan())["status"], "same_version_different_apk")
        self.assertFalse(any("install" in args for args in self.calls))

    def test_changed_file_and_revocation(self):
        plan = self.plan()
        self.apk.write_bytes(b"changed")
        self.assertEqual(self.run_plan(plan)["status"], "source_changed")
        self.assertFalse(self.installed)
        self.cfg["tests"].clear()
        self.save()
        self.assertRaises(m.Denied, self.plan)

    def test_signer_and_capture_permissions(self):
        self.cfg["tests"]["真机"]["actions"].remove("logs")
        self.save()
        self.ref = self.s.call("files_list", dict(folder="发件"))["items"][0]["file"]
        self.assertRaises(m.Denied, self.plan)
        self.assertFalse(self.calls)
        self.cfg["tests"]["真机"].update(actions=list(m.ACTIONS), certificate=PIN)
        self.save()
        self.ref = self.s.call("files_list", dict(folder="发件"))["items"][0]["file"]
        self.assertRaises(m.Denied, self.plan)
        self.assertFalse(self.installed)

    def test_pull_ui_act_ping_and_html_report(self):
        listed = self.s.call("files_pull", dict(device="手机", action="list", remote_file=""))
        self.assertEqual(listed["items"], ["photo.jpg", "note.txt"])
        got = self.s.call("files_pull", dict(device="手机", action="get", remote_file="photo.jpg"))
        self.assertEqual(got["name"], "photo.jpg")
        self.assertEqual(Path(got["saved"]).read_bytes(), b"pulled-bytes")
        self.assertRaises(m.Denied, self.s.call, "files_pull", dict(device="手机", action="get", remote_file="../secret.txt"))
        act = self.s.call("ui_act", dict(device="真机", action="tap", value="120,240"))
        self.assertEqual(act["status"], "executed")
        self.assertRaises(m.Denied, self.s.call, "ui_act", dict(device="真机", action="key", value="power"))
        ping = self.s.call("devices_ping", {})
        self.assertIn("平板", ping["devices"])
        task = self.s.call("test_run", dict(plan=self.plan()))["task"]
        status = self.wait(task)
        self.assertEqual(status["state"], "completed")
        ev = self.policy.parent / "evidence" / task
        self.assertTrue((ev / status["reportHtml"]).is_file())
        self.assertTrue((ev / status["reportMd"]).is_file())
        self.assertIn("org.sample", (ev / status["reportHtml"]).read_text(encoding="utf-8"))

    def test_zero_adb_phone_bridge_mcp(self):
        import base64
        import socket
        # Missing live-bridge.json cleanly fails with live_bridge_not_running.
        self.assertRaises(m.Denied, self.s.call, "phone_status", {})

        tok = "c" * 64
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.bind(("127.0.0.1", 0))
        srv.listen(4)
        port = srv.getsockname()[1]
        self.addCleanup(srv.close)

        def serve():
            for _ in range(4):
                conn, _ = srv.accept()
                with conn:
                    req = json.loads(conn.recv(65536).decode("utf-8").strip())
                    assert req["token"] == tok
                    act = req["action"]
                    if act == "bridgeStatus":
                        rep = dict(ok=True, connected=True, peer="SM-F7210", status=dict(battery=80, accessibility=True))
                    elif act == "uiTree":
                        rep = dict(ok=True, action="uiTree", data=dict(package="io.demo", count=1, nodes=[dict(i=0, text="发送")]))
                    elif act == "screenshot":
                        rep = dict(ok=True, action="screenshot", data=dict(
                            mime="image/jpeg", width=360, height=800, screenW=1080, screenH=2400,
                            base64=base64.b64encode(b"\xff\xd8mock-jpg").decode("ascii")))
                    else:
                        rep = dict(ok=True, action=act, data=dict(length=len(req.get("text", ""))))
                    conn.sendall((json.dumps(rep, ensure_ascii=False) + "\n").encode("utf-8"))

        t = threading.Thread(target=serve, daemon=True)
        t.start()
        (self.policy.parent.parent / "live-bridge.json").write_text(json.dumps(dict(port=port, token=tok, pid=1)))

        st = self.s.call("phone_status", {})
        self.assertTrue(st["connected"])
        tree = self.s.call("phone_ui_tree", {})
        self.assertEqual(tree["data"]["nodes"][0]["text"], "发送")
        shot = self.s.call("phone_screenshot", {})
        self.assertTrue(shot["ok"])
        self.assertEqual(Path(shot["path"]).read_bytes(), b"\xff\xd8mock-jpg")
        act = self.s.call("phone_act", dict(action="setText", params=json.dumps(dict(text="你好世界"), ensure_ascii=False)))
        self.assertEqual(act["data"]["length"], 4)
        self.assertRaises(m.Denied, self.s.call, "phone_act", dict(action="tap", params="not-json"))


if __name__ == "__main__":
    unittest.main()
