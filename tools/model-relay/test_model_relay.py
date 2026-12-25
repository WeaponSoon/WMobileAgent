#!/usr/bin/env python3
"""Stdlib-only automated tests for the WMobileAgent model relay server.

Run:
    python3 -m unittest -v tools/model-relay/test_model_relay.py

Every test class spawns its own model_relay_server.py subprocess on an
ephemeral loopback port, uses hard socket/process/thread timeouts (<=10s),
and terminates the subprocess in tearDownClass.
"""

from __future__ import annotations

import http.client
import json
import os
import re
import subprocess
import sys
import threading
import time
import unittest
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urlencode

HERE = os.path.dirname(os.path.abspath(__file__))
SERVER_SCRIPT = os.path.join(HERE, "model_relay_server.py")

CLIENT_TOKEN = "test-client-token-123"
HOST_TOKEN = "test-host-token-456"

START_TIMEOUT = 10.0
STOP_TIMEOUT = 10.0
REQUEST_TIMEOUT = 10.0
JOIN_TIMEOUT = 8.0
READY_RE = re.compile(r"listening on http://\S+:(\d+)")


class RelayProcess:
    def __init__(
        self,
        *,
        client_token: str = CLIENT_TOKEN,
        host_token: str = HOST_TOKEN,
        use_args: bool = True,
        env_only: bool = False,
    ) -> None:
        cmd = [sys.executable, "-u", SERVER_SCRIPT, "--port", "0", "--bind", "127.0.0.1"]
        env = os.environ.copy()
        env.pop("WMODEL_CLIENT_TOKEN", None)
        env.pop("WMODEL_HOST_TOKEN", None)
        if use_args and not env_only:
            cmd += ["--client-token", client_token, "--host-token", host_token]
        else:
            env["WMODEL_CLIENT_TOKEN"] = client_token
            env["WMODEL_HOST_TOKEN"] = host_token
        self.proc = subprocess.Popen(
            cmd,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            stdin=subprocess.DEVNULL,
            text=True,
            bufsize=1,
            env=env,
        )
        self.lines: List[str] = []
        self.port: Optional[int] = None
        self.host = "127.0.0.1"
        self._ready = threading.Event()
        self._reader = threading.Thread(target=self._read_stderr, daemon=True)
        self._reader.start()
        if not self._ready.wait(START_TIMEOUT) or self.port is None:
            self.stop()
            raise RuntimeError(
                "model relay did not become ready within %.0fs; exit=%r logs=%r"
                % (START_TIMEOUT, self.proc.poll(), self.lines[-12:])
            )

    def _read_stderr(self) -> None:
        try:
            stream = self.proc.stderr
            if stream is None:
                return
            for raw_line in stream:
                line = raw_line.rstrip("\r\n")
                self.lines.append(line)
                match = READY_RE.search(line)
                if match and self.port is None:
                    self.port = int(match.group(1))
                    self._ready.set()
        except Exception:
            pass
        finally:
            self._ready.set()

    def stop(self) -> None:
        proc = self.proc
        if proc.poll() is None:
            try:
                proc.terminate()
            except OSError:
                pass
            try:
                proc.wait(timeout=STOP_TIMEOUT)
            except subprocess.TimeoutExpired:
                proc.kill()
                try:
                    proc.wait(timeout=5.0)
                except subprocess.TimeoutExpired:
                    pass
        self._reader.join(timeout=2.0)
        try:
            if proc.stderr is not None:
                proc.stderr.close()
        except Exception:
            pass


def http_request(
    host: str,
    port: int,
    method: str,
    path: str,
    *,
    token: Optional[str] = CLIENT_TOKEN,
    body: Optional[Dict[str, Any]] = None,
    raw_body: Optional[bytes] = None,
    timeout: float = REQUEST_TIMEOUT,
) -> Tuple[int, Dict[str, str], bytes]:
    conn = http.client.HTTPConnection(host, port, timeout=timeout)
    try:
        headers: Dict[str, str] = {"Connection": "close"}
        if token is not None:
            headers["Authorization"] = "Bearer " + token
        data: Optional[bytes] = None
        if raw_body is not None:
            data = raw_body
        elif body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        conn.request(method, path, body=data, headers=headers)
        response = conn.getresponse()
        payload = response.read()
        resp_headers = {key.lower(): value for key, value in response.getheaders()}
        return response.status, resp_headers, payload
    finally:
        conn.close()


class ModelRelayApiTests(unittest.TestCase):
    relay: RelayProcess

    @classmethod
    def setUpClass(cls) -> None:
        cls.relay = RelayProcess()
        cls.host = cls.relay.host
        cls.port = int(cls.relay.port)  # type: ignore[arg-type]

    @classmethod
    def tearDownClass(cls) -> None:
        cls.relay.stop()

    def setUp(self) -> None:
        self._n = 0

    def fresh_device(self, label: str = "d") -> str:
        self._n += 1
        return ("t_%s_%s_%d" % (self._testMethodName[:20], label, self._n))[:64]

    def call(self, method: str, path: str, **kwargs: Any) -> Tuple[int, Dict[str, str], bytes]:
        return http_request(self.host, self.port, method, path, **kwargs)

    def get_json(self, path: str, expected: int = 200, **kwargs: Any) -> Dict[str, Any]:
        status, headers, payload = self.call("GET", path, **kwargs)
        self.assertEqual(status, expected, msg=payload[:400])
        self.assertEqual(headers.get("content-type"), "application/json; charset=utf-8")
        obj = json.loads(payload.decode("utf-8"))
        self.assertIsInstance(obj, dict)
        return obj

    def post_json(self, path: str, body: Any, expected: int = 200, **kwargs: Any) -> Dict[str, Any]:
        status, headers, payload = self.call("POST", path, body=body, **kwargs)
        self.assertEqual(status, expected, msg=payload[:400])
        self.assertEqual(headers.get("content-type"), "application/json; charset=utf-8")
        obj = json.loads(payload.decode("utf-8"))
        self.assertIsInstance(obj, dict)
        return obj

    def test_01_health_and_auth_roles(self) -> None:
        self.assertEqual(
            self.get_json("/health", token=None),
            {"ok": True, "service": "wmobile-model-relay", "version": 1},
        )
        self.assertEqual(self.get_json("/", expected=404, token=None), {"ok": False, "error": "not_found"})

        client_paths = [
            ("GET", "/api/client/recv?after=latest&wait=0", None),
            ("POST", "/api/client/send?device=pc", {"x": 1}),
        ]
        host_paths = [
            ("GET", "/api/host/recv?after=latest&wait=0", None),
            ("POST", "/api/host/send?device=pc", {"x": 1}),
        ]
        all_paths = client_paths + host_paths
        for method, path, body in all_paths:
            kwargs: Dict[str, Any] = {"body": body} if body is not None else {}
            for token in (None, "wrong-token"):
                obj = self.get_json(path, expected=401, token=token, **kwargs) if method == "GET" else self.post_json(path, body, expected=401, token=token)
                self.assertEqual(obj, {"ok": False, "error": "unauthorized"})
        for method, path, body in client_paths:
            if method == "GET":
                obj = self.get_json(path, expected=403, token=HOST_TOKEN)
                self.assertEqual(obj, {"ok": False, "error": "forbidden_role"})
            else:
                obj = self.post_json(path, body, expected=403, token=HOST_TOKEN)
                self.assertEqual(obj, {"ok": False, "error": "forbidden_role"})
        for method, path, body in host_paths:
            if method == "GET":
                obj = self.get_json(path, expected=403, token=CLIENT_TOKEN)
                self.assertEqual(obj, {"ok": False, "error": "forbidden_role"})
            else:
                obj = self.post_json(path, body, expected=403, token=CLIENT_TOKEN)
                self.assertEqual(obj, {"ok": False, "error": "forbidden_role"})

        # Wrong HTTP method on known endpoint.
        self.assertEqual(
            self.get_json("/api/client/send?device=pc", expected=405),
            {"ok": False, "error": "method_not_allowed"},
        )
        self.assertEqual(
            self.post_json("/api/host/recv?device=pc", {}, expected=405, token=HOST_TOKEN),
            {"ok": False, "error": "method_not_allowed"},
        )
        # Valid tokens, unknown API path.
        self.assertEqual(self.get_json("/api/client/unknown", expected=404), {"ok": False, "error": "not_found"})
        self.assertEqual(self.get_json("/api/host/unknown", expected=404, token=HOST_TOKEN), {"ok": False, "error": "not_found"})
        self.assertEqual(self.get_json("/unknown", expected=404, token=None), {"ok": False, "error": "not_found"})

    def test_02_device_query_and_body_validation(self) -> None:
        device = self.fresh_device()
        for bad in ("bad device", "../x", "a" * 65, "中文", ""):
            if bad == "":
                # Empty device query parameter is invalid; absent uses default pc.
                query = "device="
            else:
                query = urlencode({"device": bad})
            for endpoint in ("/api/client/recv", "/api/host/recv"):
                token = CLIENT_TOKEN if "client" in endpoint else HOST_TOKEN
                obj = self.get_json(endpoint + "?" + query + "&after=latest&wait=0", expected=400, token=token)
                self.assertFalse(obj["ok"])
            for endpoint in ("/api/client/send", "/api/host/send"):
                token = CLIENT_TOKEN if "client" in endpoint else HOST_TOKEN
                obj = self.post_json(endpoint + "?" + query, {"x": 1}, expected=400, token=token)
                self.assertFalse(obj["ok"])

        for bad_after in ("abc", "-1", "1.5", "0x10"):
            obj = self.get_json(
                "/api/client/recv?" + urlencode({"device": device, "after": bad_after, "wait": "0"}),
                expected=400,
            )
            self.assertFalse(obj["ok"])
        for bad_wait in ("abc", "nan", "inf"):
            obj = self.get_json(
                "/api/host/recv?" + urlencode({"device": device, "after": "latest", "wait": bad_wait}),
                expected=400,
                token=HOST_TOKEN,
            )
            self.assertFalse(obj["ok"])

        post_path = "/api/client/send?" + urlencode({"device": device})
        for raw in (b"", b"{bad", b"[]", b"123", b'{"x": NaN}'):
            status, _, payload = self.call("POST", post_path, raw_body=raw)
            self.assertEqual(status, 400, msg=repr(raw))
            self.assertFalse(json.loads(payload.decode("utf-8"))["ok"])

        # Exactly 64 KiB accepted, 64 KiB + 1 rejected.
        padding = "a" * (64 * 1024 - len('{"pad":""}'))
        exact_body = ('{"pad":"' + padding + '"}').encode("utf-8")
        self.assertEqual(len(exact_body), 64 * 1024)
        status, _, payload = self.call("POST", post_path, raw_body=exact_body)
        self.assertEqual(status, 200, msg=payload[:200])
        status, _, payload = self.call("POST", post_path, raw_body=exact_body + b" ")
        self.assertEqual(status, 413)
        self.assertEqual(json.loads(payload.decode("utf-8"))["error"], "payload_too_large")

    def test_03_opaque_queue_roundtrip_and_host_online(self) -> None:
        device = self.fresh_device()
        host_q = "/api/host/recv?" + urlencode({"device": device, "after": "latest", "wait": 0})
        client_q = "/api/client/recv?" + urlencode({"device": device, "after": "latest", "wait": 0})
        obj = self.get_json(client_q)
        self.assertEqual(obj, {"ok": True, "messages": [], "head": 0, "gap": False, "hostOnline": False})
        self.get_json(host_q, token=HOST_TOKEN)
        obj = self.get_json(client_q)
        self.assertEqual(obj, {"ok": True, "messages": [], "head": 0, "gap": False, "hostOnline": True})

        # Unexpected opaque frame fields must be forwarded unchanged.
        opaque = {
            "v": 1,
            "kid": "0123456789abcdef",
            "rid": "a" * 32,
            "seq": 1,
            "nonce": "abcdefghijklmnop",
            "data": "AA-_" + "x" * 100,
            "nested": {"unicode": "中文🚀", "bool": True, "nil": None, "num": -1.5},
        }
        seq = self.post_json("/api/client/send?" + urlencode({"device": device}), opaque)["seq"]
        self.assertEqual(seq, 1)
        got = self.get_json(host_q.replace("latest", "0"), token=HOST_TOKEN)
        self.assertEqual(got["messages"], [{"seq": 1, "payload": opaque}])
        self.assertFalse(got["gap"])

        # Host -> client has independent sequence.
        reply = {"v": 1, "kid": "0123456789abcdef", "rid": "a" * 32, "seq": 2, "data": "cipher"}
        self.assertEqual(
            self.post_json("/api/host/send?" + urlencode({"device": device}), reply, token=HOST_TOKEN)["seq"],
            1,
        )
        got = self.get_json("/api/client/recv?" + urlencode({"device": device, "after": 0, "wait": 0}))
        self.assertEqual(got["messages"], [{"seq": 1, "payload": reply}])
        self.assertTrue(got["hostOnline"])

        # Invalid after/head cursor reports gap.
        got = self.get_json("/api/client/recv?" + urlencode({"device": device, "after": 999, "wait": 0}))
        self.assertTrue(got["ok"])
        self.assertTrue(got["gap"])

    def test_04_long_poll_wakeup_both_directions(self) -> None:
        device = self.fresh_device()
        # Host starts with latest cursor.
        latest = self.get_json(
            "/api/host/recv?" + urlencode({"device": device, "after": "latest", "wait": 0}),
            token=HOST_TOKEN,
        )
        cursor = latest["head"]
        box: Dict[str, Any] = {}

        def poll_host() -> None:
            started = time.monotonic()
            status, _, payload = self.call(
                "GET",
                "/api/host/recv?" + urlencode({"device": device, "after": cursor, "wait": 5}),
                token=HOST_TOKEN,
                timeout=8,
            )
            box.update(status=status, body=json.loads(payload.decode("utf-8")), elapsed=time.monotonic() - started)

        thread = threading.Thread(target=poll_host, daemon=True)
        thread.start()
        time.sleep(0.2)
        payload = {"hello": "world"}
        self.post_json("/api/client/send?" + urlencode({"device": device}), payload)
        thread.join(timeout=JOIN_TIMEOUT)
        self.assertFalse(thread.is_alive())
        self.assertEqual(box["status"], 200)
        self.assertEqual(box["body"]["messages"][0]["payload"], payload)
        self.assertLess(box["elapsed"], 3.0)

        # Client long-poll wakes on host send and includes hostOnline.
        client_latest = self.get_json(
            "/api/client/recv?" + urlencode({"device": device, "after": "latest", "wait": 0})
        )
        client_cursor = client_latest["head"]
        cbox: Dict[str, Any] = {}

        def poll_client() -> None:
            status, _, raw = self.call(
                "GET",
                "/api/client/recv?" + urlencode({"device": device, "after": client_cursor, "wait": 5}),
                timeout=8,
            )
            cbox.update(status=status, body=json.loads(raw.decode("utf-8")))

        cthread = threading.Thread(target=poll_client, daemon=True)
        cthread.start()
        time.sleep(0.2)
        self.post_json(
            "/api/host/send?" + urlencode({"device": device}),
            {"reply": True},
            token=HOST_TOKEN,
        )
        cthread.join(timeout=JOIN_TIMEOUT)
        self.assertFalse(cthread.is_alive())
        self.assertEqual(cbox["status"], 200)
        self.assertEqual(cbox["body"]["messages"][0]["payload"], {"reply": True})
        self.assertTrue(cbox["body"]["hostOnline"])

    def test_05_gap_when_queue_overflows(self) -> None:
        device = self.fresh_device()
        end = time.monotonic() + 15.0
        seq = 0
        for i in range(513):
            obj = self.post_json("/api/client/send?" + urlencode({"device": device}), {"i": i})
            seq = obj["seq"]
            if time.monotonic() > end:
                self.fail("queue overflow test exceeded time limit")
        self.assertEqual(seq, 513)
        got = self.get_json(
            "/api/host/recv?" + urlencode({"device": device, "after": 0, "wait": 0}),
            token=HOST_TOKEN,
        )
        self.assertTrue(got["gap"])
        self.assertEqual(got["head"], 513)
        self.assertEqual(len(got["messages"]), 512)
        self.assertEqual(got["messages"][0]["seq"], 2)


class ModelRelayEnvConfigTests(unittest.TestCase):
    def test_env_tokens_work(self) -> None:
        relay = RelayProcess(env_only=True)
        try:
            conn = http.client.HTTPConnection(relay.host, int(relay.port), timeout=REQUEST_TIMEOUT)
            try:
                conn.request("GET", "/health")
                res = conn.getresponse()
                self.assertEqual(res.status, 200)
                self.assertEqual(json.loads(res.read().decode("utf-8"))["service"], "wmobile-model-relay")
                conn.request(
                    "GET",
                    "/api/host/recv?after=latest&wait=0",
                    headers={"Authorization": "Bearer " + HOST_TOKEN},
                )
                res = conn.getresponse()
                self.assertEqual(res.status, 200)
                data = json.loads(res.read().decode("utf-8"))
                self.assertTrue(data["ok"])
            finally:
                conn.close()
        finally:
            relay.stop()

    def test_requires_distinct_tokens(self) -> None:
        env = os.environ.copy()
        env["WMODEL_CLIENT_TOKEN"] = "same"
        env["WMODEL_HOST_TOKEN"] = "same"
        result = subprocess.run(
            [sys.executable, SERVER_SCRIPT, "--port", "0", "--bind", "127.0.0.1"],
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=10,
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("不能相同", result.stderr.decode("utf-8", errors="replace"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
