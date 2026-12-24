#!/usr/bin/env python3
"""Stdlib-only automated tests for the WMobileAgent remote relay.

Run:
    python3 -m unittest -v tools/remote-relay/test_remote_relay.py
or:
    python3 tools/remote-relay/test_remote_relay.py

Every test spawns its own relay subprocess on an ephemeral port (--port 0),
uses bounded socket/process/thread timeouts (<= 10s) and always terminates
the subprocess during tearDown/tearDownClass.
"""

from __future__ import annotations

import http.client
import json
import os
import re
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urlencode

HERE = os.path.dirname(os.path.abspath(__file__))
RELAY_SCRIPT = os.path.join(HERE, "relay_server.py")
MOBILE_HTML = os.path.join(HERE, "mobile.html")

TOKEN = "test-secret-token-123"
ENV_TOKEN = "env-secret-token-456"

START_TIMEOUT = 10.0
STOP_TIMEOUT = 10.0
REQUEST_TIMEOUT = 10.0
JOIN_TIMEOUT = 8.0

READY_RE = re.compile(r"listening on http://\S+:(\d+)")


class RelayProcess:
    """Manage one relay_server.py subprocess on a free ephemeral port."""

    def __init__(
        self,
        token: str = TOKEN,
        *,
        use_token_arg: bool = True,
        env_token: Optional[str] = None,
        html: Optional[str] = None,
        extra_args: Optional[List[str]] = None,
        port: int = 0,
    ) -> None:
        cmd = [
            sys.executable,
            "-u",
            RELAY_SCRIPT,
            "--port",
            str(port),
            "--bind",
            "127.0.0.1",
        ]
        if use_token_arg:
            cmd += ["--token", token]
        if html is not None:
            cmd += ["--html", html]
        if extra_args:
            cmd += list(extra_args)

        env = os.environ.copy()
        env.pop("WMOBILE_RELAY_TOKEN", None)
        if env_token is not None:
            env["WMOBILE_RELAY_TOKEN"] = env_token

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
        self._reader = threading.Thread(target=self._read_stderr, name="relay-stderr-reader", daemon=True)
        self._reader.start()
        if not self._ready.wait(START_TIMEOUT) or self.port is None:
            self.stop()
            raise RuntimeError(
                "relay did not become ready within %.0fs; exit=%r logs=%r"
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

    def stop(self) -> Optional[int]:
        proc = self.proc
        if proc is None:
            return None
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
        return proc.returncode


# ---------------------------------------------------------------------------
# HTTP helpers
# ---------------------------------------------------------------------------


def http_request(
    host: str,
    port: int,
    method: str,
    path: str,
    *,
    token: Optional[str] = TOKEN,
    body: Optional[Dict[str, Any]] = None,
    raw_body: Optional[bytes] = None,
    headers: Optional[Dict[str, str]] = None,
    timeout: float = REQUEST_TIMEOUT,
) -> Tuple[int, Dict[str, str], bytes]:
    """Perform one HTTP request on a fresh connection with a hard timeout."""
    conn = http.client.HTTPConnection(host, port, timeout=timeout)
    try:
        req_headers: Dict[str, str] = {"Connection": "close"}
        if headers:
            req_headers.update(headers)
        if token is not None and "Authorization" not in req_headers:
            req_headers["Authorization"] = "Bearer " + token
        data: Optional[bytes] = None
        if raw_body is not None:
            data = raw_body
        elif body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            req_headers.setdefault("Content-Type", "application/json; charset=utf-8")
        conn.request(method, path, body=data, headers=req_headers)
        response = conn.getresponse()
        payload = response.read()
        resp_headers = {key.lower(): value for key, value in response.getheaders()}
        return response.status, resp_headers, payload
    finally:
        conn.close()


def raw_http_exchange(
    host: str,
    port: int,
    request_bytes: bytes,
    *,
    timeout: float = 5.0,
    read_timeout: float = 5.0,
) -> Tuple[int, str, bytes]:
    """Send raw bytes over a socket and read one response with hard timeout."""
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.sendall(request_bytes)
        sock.settimeout(read_timeout)
        buffer = b""
        while True:
            try:
                chunk = sock.recv(4096)
            except socket.timeout:
                break
            if not chunk:
                break
            buffer += chunk
            head, sep, body = buffer.partition(b"\r\n\r\n")
            if sep:
                match = re.search(br"(?i)\r\nContent-Length:\s*(\d+)", b"\r\n" + head)
                if match and len(body) >= int(match.group(1)):
                    break
    head, _, body = buffer.partition(b"\r\n\r\n")
    status_line = head.split(b"\r\n", 1)[0].decode("iso-8859-1")
    parts = status_line.split()
    status = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 0
    return status, head.decode("iso-8859-1"), body


# ---------------------------------------------------------------------------
# Shared server test cases
# ---------------------------------------------------------------------------


class RelayServerApiTests(unittest.TestCase):
    relay: RelayProcess

    @classmethod
    def setUpClass(cls) -> None:
        cls.relay = RelayProcess(token=TOKEN)
        cls.host = cls.relay.host
        cls.port = int(cls.relay.port)  # type: ignore[arg-type]

    @classmethod
    def tearDownClass(cls) -> None:
        if getattr(cls, "relay", None) is not None:
            cls.relay.stop()

    def setUp(self) -> None:
        self._device_counter = 0

    # -- helpers -----------------------------------------------------------

    def fresh_device(self, label: str = "d") -> str:
        base = "dev_%s_%s_%d" % (self._testMethodName, label, self._device_counter)
        self._device_counter += 1
        return base[:64]

    def call(self, method: str, path: str, **kwargs: Any) -> Tuple[int, Dict[str, str], bytes]:
        return http_request(self.host, self.port, method, path, **kwargs)

    def expect_json(
        self,
        status: int,
        headers: Dict[str, str],
        payload: bytes,
        expected_status: int,
    ) -> Dict[str, Any]:
        self.assertEqual(status, expected_status, msg="body=%r" % (payload[:400],))
        self.assertEqual(headers.get("content-type"), "application/json; charset=utf-8")
        self.assertIn("content-length", headers)
        self.assertEqual(int(headers["content-length"]), len(payload))
        obj = json.loads(payload.decode("utf-8"))
        self.assertIsInstance(obj, dict)
        return obj

    def get_json(self, path: str, expected_status: int = 200, **kwargs: Any) -> Dict[str, Any]:
        status, headers, payload = self.call("GET", path, **kwargs)
        return self.expect_json(status, headers, payload, expected_status)

    def post_json(
        self,
        path: str,
        body: Any,
        expected_status: int = 200,
        **kwargs: Any,
    ) -> Dict[str, Any]:
        status, headers, payload = self.call("POST", path, body=body, **kwargs)
        return self.expect_json(status, headers, payload, expected_status)

    def start_long_poll(self, path: str, timeout: float = REQUEST_TIMEOUT) -> Tuple[threading.Thread, Dict[str, Any]]:
        box: Dict[str, Any] = {}

        def worker() -> None:
            started = time.monotonic()
            try:
                status, headers, payload = self.call("GET", path, timeout=timeout)
                box["status"] = status
                box["headers"] = headers
                box["payload"] = payload
            except Exception as exc:  # noqa: BLE001 - surfaced in finish_long_poll
                box["error"] = exc
            box["elapsed"] = time.monotonic() - started

        thread = threading.Thread(target=worker, name="relay-long-poll-test", daemon=True)
        thread.start()
        return thread, box

    def finish_long_poll(
        self,
        thread: threading.Thread,
        box: Dict[str, Any],
        join_timeout: float = JOIN_TIMEOUT,
    ) -> Dict[str, Any]:
        thread.join(timeout=join_timeout)
        self.assertFalse(thread.is_alive(), "long poll thread did not finish within %.1fs" % join_timeout)
        self.assertNotIn("error", box, "long poll raised: %r" % (box.get("error"),))
        return self.expect_json(box["status"], box["headers"], box["payload"], 200)

    # -- tests -------------------------------------------------------------

    def test_01_health_and_html_without_auth(self) -> None:
        obj = self.get_json("/health", expected_status=200, token=None)
        self.assertEqual(obj, {"ok": True, "service": "wmobile-relay", "version": 1})

        for path in ("/", "/mobile.html"):
            status, headers, payload = self.call("GET", path, token=None)
            self.assertEqual(status, 200, msg="path=%s" % path)
            self.assertEqual(headers.get("content-type"), "text/html; charset=utf-8")
            self.assertEqual(headers.get("cache-control"), "no-store")
            self.assertEqual(int(headers["content-length"]), len(payload))
            html = payload.decode("utf-8")
            self.assertIn("<!doctype html>", html.lower())
            self.assertIn("width=device-width, initial-scale=1, viewport-fit=cover", html)
            self.assertIn("prefers-color-scheme", html)
            self.assertIn("WMobileAgent", html)
            self.assertIn("id=\"connectView\"", html)
            # No external CDN / stylesheet / script references.
            self.assertNotRegex(html, r'(?i)<(?:script|link|img)[^>]+(?:src|href)\s*=\s*["\']https?://')
            self.assertNotIn("@import", html)
            self.assertNotIn("url(http", html)

        obj = self.get_json("/does-not-exist", expected_status=404, token=None)
        self.assertEqual(obj, {"ok": False, "error": "not_found"})

        # The mobile page itself must reference the expected protocol and
        # storage keys required by the product spec.
        with open(MOBILE_HTML, "r", encoding="utf-8") as handle:
            html = handle.read()
        for needle in (
            "wmobile_relay_token",
            "wmobile_relay_device",
            "/api/phone/recv",
            "/api/phone/send",
            "after=latest",
            "POLL_WAIT_SECONDS = 15",
            "wait=",
            "session.subscribe",
            "session.create",
            "session.messages",
            "chat.send",
            "chat.stop",
            "meta.get",
            "hostOnline",
            "activeSessionIds",
            "思考过程",
            "令牌无效",
            "电脑端离线，请确认电脑端 WMobileAgent 已开启远程控制并连接中继",
        ):
            self.assertIn(needle, html, msg="mobile.html missing %r" % needle)

    def test_02_auth_required_on_all_api_endpoints(self) -> None:
        endpoints = [
            ("GET", "/api/phone/recv?after=latest&wait=0"),
            ("GET", "/api/host/recv?after=latest&wait=0"),
            ("POST", "/api/phone/send?device=pc"),
            ("POST", "/api/host/send?device=pc"),
            ("GET", "/api/unknown"),
            ("POST", "/api/unknown"),
        ]
        bad_auth_options: List[Dict[str, Any]] = [
            {"token": None},
            {"token": "wrong-" + TOKEN},
            {"token": None, "headers": {"Authorization": "Basic " + TOKEN}},
            {"token": None, "headers": {"Authorization": "Bearer "}},
            {"token": None, "headers": {"Authorization": "Bearer " + TOKEN + "x"}},
            {"token": None, "headers": {"Authorization": TOKEN}},
        ]
        for method, path in endpoints:
            for auth in bad_auth_options:
                kwargs = dict(auth)
                if method == "POST":
                    kwargs["body"] = {"type": "ping", "id": "x"}
                status, headers, payload = self.call(method, path, **kwargs)
                obj = self.expect_json(status, headers, payload, 401)
                self.assertEqual(obj, {"ok": False, "error": "unauthorized"}, msg="%s %s" % (method, path))

        # Valid token: unknown API path gives 404 JSON, known recv works.
        obj = self.get_json("/api/unknown", expected_status=404)
        self.assertEqual(obj, {"ok": False, "error": "not_found"})
        obj = self.post_json("/api/unknown", {"x": 1}, expected_status=404)
        self.assertEqual(obj, {"ok": False, "error": "not_found"})
        obj = self.get_json("/api/phone/recv?device=%s&after=latest&wait=0" % self.fresh_device())
        self.assertTrue(obj["ok"])
        self.assertEqual(obj["messages"], [])
        self.assertIn("hostOnline", obj)

        # Wrong HTTP methods on known API paths -> 405 JSON.
        obj = self.get_json("/api/phone/send?device=pc", expected_status=405)
        self.assertFalse(obj["ok"])
        obj = self.post_json("/api/host/recv?device=pc", {}, expected_status=405)
        self.assertFalse(obj["ok"])

    def test_03_device_and_query_and_json_validation(self) -> None:
        bad_devices = ["", "bad device", "../x", "a" * 65, "中文", "a/b", "a?b", "pc\n", "a\tb", "a:b"]
        for bad in bad_devices:
            query = urlencode({"device": bad, "after": "latest", "wait": "0"})
            obj = self.get_json("/api/phone/recv?" + query, expected_status=400)
            self.assertFalse(obj["ok"], msg="bad device on GET: %r" % bad)
            obj = self.post_json(
                "/api/phone/send?" + urlencode({"device": bad}),
                {"x": 1},
                expected_status=400,
            )
            self.assertFalse(obj["ok"], msg="bad device on POST: %r" % bad)
            obj = self.get_json("/api/host/recv?" + query, expected_status=400)
            self.assertFalse(obj["ok"])

        # Valid device characters and max length.
        for good in ("pc", "A.b_c-09", "a" * 64):
            url = "/api/host/recv?" + urlencode({"device": good, "after": "latest", "wait": "0"})
            obj = self.get_json(url)
            self.assertTrue(obj["ok"], msg="good device rejected: %r" % good)
        unusual = "A.b_c-09-" + str(int(time.time() * 1000) % 100000)
        seq = self.post_json("/api/phone/send?" + urlencode({"device": unusual}), {"probe": True})["seq"]
        self.assertGreaterEqual(seq, 1)
        obj = self.get_json(
            "/api/host/recv?" + urlencode({"device": unusual, "after": "latest", "wait": "0"})
        )
        self.assertEqual(obj["head"], seq)

        # Default device is "pc" when the query parameter is absent.
        default_probe = {"probe": "default-device", "token": int(time.time() * 1000)}
        seq = self.post_json("/api/phone/send", default_probe)["seq"]
        self.assertGreaterEqual(seq, 1)
        obj = self.get_json("/api/host/recv?after=latest&wait=0")
        self.assertGreaterEqual(obj["head"], seq)
        all_msgs = self.get_json("/api/host/recv?after=0&wait=0")
        self.assertIn(default_probe, [item["payload"] for item in all_msgs["messages"]])

        # Invalid query parameters -> 400 (server must never crash).
        device = self.fresh_device()
        for after in ("abc", "-1", "1.5", "", "latestx", "0x10", "+1"):
            obj = self.get_json(
                "/api/phone/recv?" + urlencode({"device": device, "after": after, "wait": "0"}),
                expected_status=400,
            )
            self.assertFalse(obj["ok"], msg="after=%r" % after)
        for wait in ("abc", "nan", "inf", "-inf", "", "1,5"):
            obj = self.get_json(
                "/api/host/recv?" + urlencode({"device": device, "after": "latest", "wait": wait}),
                expected_status=400,
            )
            self.assertFalse(obj["ok"], msg="wait=%r" % wait)
        # Negative wait is clamped to 0; after=latest ignores wait entirely.
        started = time.monotonic()
        obj = self.get_json(
            "/api/host/recv?" + urlencode({"device": device, "after": "latest", "wait": "-5"})
        )
        self.assertLess(time.monotonic() - started, 2.0)
        self.assertFalse(obj["gap"])

        # Invalid JSON bodies -> 400 and no queue mutation.
        post_path = "/api/phone/send?" + urlencode({"device": device})
        for raw in (
            b"",
            b"{bad",
            b"[]",
            b'"hello"',
            b"null",
            b"123",
            b"true",
            b'{"x": NaN}',
            b'{"x": Infinity}',
            b'{"x": 1} trailing',
            b"\xff\xfe",
        ):
            status, headers, payload = self.call("POST", post_path, raw_body=raw)
            obj = self.expect_json(status, headers, payload, 400)
            self.assertFalse(obj["ok"], msg="raw=%r" % raw)
        obj = self.get_json(
            "/api/host/recv?" + urlencode({"device": device, "after": "latest", "wait": "0"})
        )
        self.assertEqual(obj["head"], 0)
        self.assertEqual(obj["messages"], [])

        # Missing Content-Length -> 411 JSON; oversized Content-Length -> 413 JSON (no body read).
        raw_req = (
            "POST %s HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer %s\r\n"
            "Content-Type: application/json\r\nConnection: close\r\n\r\n{}" % (post_path, TOKEN)
        ).encode("utf-8")
        status, _, body = raw_http_exchange(self.host, self.port, raw_req)
        self.assertEqual(status, 411, msg=body[:200])
        self.assertEqual(json.loads(body.decode("utf-8"))["ok"], False)

        big_req = (
            "POST %s HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer %s\r\n"
            "Content-Type: application/json\r\nContent-Length: %d\r\nConnection: close\r\n\r\n{}"
            % (post_path, TOKEN, 64 * 1024 + 1)
        ).encode("utf-8")
        status, _, body = raw_http_exchange(self.host, self.port, big_req)
        self.assertEqual(status, 413, msg=body[:200])
        obj = json.loads(body.decode("utf-8"))
        self.assertEqual(obj, {"ok": False, "error": "payload_too_large"})

        # Exactly 64 KiB body is accepted (limit is inclusive).
        padding = "a" * (64 * 1024 - len('{"pad":""}'))
        exact_body = ('{"pad":"' + padding + '"}').encode("utf-8")
        self.assertEqual(len(exact_body), 64 * 1024)
        status, headers, payload = self.call("POST", post_path, raw_body=exact_body)
        obj = self.expect_json(status, headers, payload, 200)
        self.assertTrue(obj["ok"])

    def test_04_queue_seq_cursor_and_wait_zero(self) -> None:
        device = self.fresh_device()
        base = "/api/" 
        host_q = lambda q: base + "host/recv?" + urlencode({"device": device, **q})
        phone_q = lambda q: base + "phone/recv?" + urlencode({"device": device, **q})

        # Fresh device: phone sees hostOnline=false before any host request.
        obj = self.get_json(phone_q({"after": "latest", "wait": 0}))
        self.assertEqual(obj, {"ok": True, "messages": [], "head": 0, "gap": False, "hostOnline": False})

        # Fresh device: heads start at 0, host recv has no hostOnline field.
        obj = self.get_json(host_q({"after": "latest", "wait": 0}))
        self.assertEqual(obj, {"ok": True, "messages": [], "head": 0, "gap": False})
        self.assertNotIn("hostOnline", obj)
        # The host recv above marks the host as active for this device.
        obj = self.get_json(phone_q({"after": "latest", "wait": 0}))
        self.assertEqual(obj, {"ok": True, "messages": [], "head": 0, "gap": False, "hostOnline": True})

        # Phone -> host: three messages, seq strictly increasing from 1.
        payloads = [
            {"type": "chat.send", "id": "a", "sessionId": "s1", "text": "你好"},
            {"type": "event", "event": "x", "data": {"a": [1, 2, {"b": "中文"}], "flag": True, "nil": None, "n": -1.5}},
            {"nested": {"emoji": "🚀", "quote": "\"<>\"", "empty": []}},
        ]
        seqs = []
        for payload in payloads:
            obj = self.post_json("/api/phone/send?" + urlencode({"device": device}), payload)
            self.assertEqual(obj["ok"], True)
            seqs.append(obj["seq"])
        self.assertEqual(seqs, [1, 2, 3])

        # after=latest returns current head immediately with no messages.
        obj = self.get_json(host_q({"after": "latest", "wait": 30}))
        self.assertEqual(obj["head"], 3)
        self.assertEqual(obj["messages"], [])
        self.assertFalse(obj["gap"])

        # after=0 returns all messages in order with original payloads.
        obj = self.get_json(host_q({"after": 0, "wait": 0}))
        self.assertEqual(obj["head"], 3)
        self.assertFalse(obj["gap"])
        self.assertEqual([m["seq"] for m in obj["messages"]], [1, 2, 3])
        self.assertEqual([m["payload"] for m in obj["messages"]], payloads)

        # after cursor does not duplicate already processed messages.
        obj = self.get_json(host_q({"after": 2, "wait": 0}))
        self.assertEqual([m["seq"] for m in obj["messages"]], [3])
        self.assertEqual(obj["head"], 3)
        self.assertFalse(obj["gap"])

        # wait=0 with after==head returns immediately, empty, not a gap.
        started = time.monotonic()
        obj = self.get_json(host_q({"after": 3, "wait": 0}))
        elapsed = time.monotonic() - started
        self.assertLess(elapsed, 2.0)
        self.assertEqual(obj, {"ok": True, "messages": [], "head": 3, "gap": False})

        # Available messages return immediately even with the default wait=20.
        started = time.monotonic()
        obj = self.get_json(host_q({"after": 1}))
        self.assertLess(time.monotonic() - started, 2.0)
        self.assertEqual([m["seq"] for m in obj["messages"]], [2, 3])

        # Short wait without new messages times out and returns empty.
        started = time.monotonic()
        obj = self.get_json(host_q({"after": 3, "wait": 0.2}))
        elapsed = time.monotonic() - started
        self.assertGreaterEqual(elapsed, 0.15)
        self.assertLess(elapsed, 2.0)
        self.assertEqual(obj["messages"], [])
        self.assertEqual(obj["head"], 3)
        self.assertFalse(obj["gap"])

        # Next send continues the same sequence and is returned by cursor poll.
        obj = self.post_json("/api/phone/send?" + urlencode({"device": device}), {"next": 4})
        self.assertEqual(obj["seq"], 4)
        obj = self.get_json(host_q({"after": 3, "wait": 0}))
        self.assertEqual([m["seq"] for m in obj["messages"]], [4])
        self.assertEqual(obj["messages"][0]["payload"], {"next": 4})

        # Host -> phone uses an independent sequence starting at 1.
        host_payloads = [{"type": "event", "event": "sessions", "data": {"sessions": []}}, {"type": "response", "id": "a", "ok": True, "data": {"pong": True}}]
        host_seqs = []
        for i, payload in enumerate(host_payloads):
            obj = self.post_json("/api/host/send?" + urlencode({"device": device}), payload)
            self.assertEqual(obj["seq"], i + 1)
            host_seqs.append(obj["seq"])
        self.assertEqual(host_seqs, [1, 2])
        obj = self.get_json(phone_q({"after": 0, "wait": 0}))
        self.assertEqual(obj["head"], 2)
        self.assertFalse(obj["gap"])
        self.assertTrue(obj["hostOnline"])
        self.assertEqual([m["seq"] for m in obj["messages"]], [1, 2])
        self.assertEqual([m["payload"] for m in obj["messages"]], host_payloads)

        obj = self.get_json(phone_q({"after": 1, "wait": 0}))
        self.assertEqual([m["seq"] for m in obj["messages"]], [2])
        self.assertEqual(obj["head"], 2)
        self.assertTrue(obj["hostOnline"])
        obj = self.get_json(phone_q({"after": 2, "wait": 0.15}))
        self.assertEqual(obj["messages"], [])
        self.assertEqual(obj["head"], 2)
        self.assertIn("hostOnline", obj)

    def test_05_long_poll_wakeup_and_host_online(self) -> None:
        # --- phone -> host: waiting host recv wakes immediately on phone send
        device_a = self.fresh_device("a")
        self.get_json("/api/host/recv?" + urlencode({"device": device_a, "after": "latest", "wait": 0}))
        thread, box = self.start_long_poll(
            "/api/host/recv?" + urlencode({"device": device_a, "after": 0, "wait": 8})
        )
        time.sleep(0.35)
        payload = {"type": "chat.send", "id": "req-1", "sessionId": "s1", "text": "hello"}
        post_started = time.monotonic()
        seq = self.post_json("/api/phone/send?" + urlencode({"device": device_a}), payload)["seq"]
        self.assertEqual(seq, 1)
        result = self.finish_long_poll(thread, box)
        self.assertLess(time.monotonic() - post_started, 3.0)
        self.assertLess(box["elapsed"], 3.0)
        self.assertEqual(result["head"], 1)
        self.assertFalse(result["gap"])
        self.assertEqual(result["messages"], [{"seq": 1, "payload": payload}])
        self.assertNotIn("hostOnline", result)

        # --- host -> phone: waiting phone recv wakes immediately on host send
        device_b = self.fresh_device("b")
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_b, "after": "latest", "wait": 0}))
        self.assertFalse(obj["hostOnline"])
        thread, box = self.start_long_poll(
            "/api/phone/recv?" + urlencode({"device": device_b, "after": 0, "wait": 8})
        )
        time.sleep(0.35)
        event_payload = {"type": "event", "event": "sessions", "data": {"sessions": [], "activeSessionIds": []}}
        post_started = time.monotonic()
        seq = self.post_json("/api/host/send?" + urlencode({"device": device_b}), event_payload)["seq"]
        self.assertEqual(seq, 1)
        result = self.finish_long_poll(thread, box)
        self.assertLess(time.monotonic() - post_started, 3.0)
        self.assertLess(box["elapsed"], 3.0)
        self.assertEqual(result["head"], 1)
        self.assertFalse(result["gap"])
        self.assertTrue(result["hostOnline"])
        self.assertEqual(result["messages"], [{"seq": 1, "payload": event_payload}])

        # --- hostOnline: fresh device false, host recv makes it true
        device_c = self.fresh_device("c")
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_c, "after": "latest", "wait": 0}))
        self.assertFalse(obj["hostOnline"])
        obj = self.get_json("/api/host/recv?" + urlencode({"device": device_c, "after": "latest", "wait": 0}))
        self.assertTrue(obj["ok"])
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_c, "after": "latest", "wait": 0}))
        self.assertTrue(obj["hostOnline"])

        # --- hostOnline: host send makes it true as well
        device_d = self.fresh_device("d")
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_d, "after": "latest", "wait": 0}))
        self.assertFalse(obj["hostOnline"])
        self.post_json("/api/host/send?" + urlencode({"device": device_d}), {"type": "event", "event": "host"})
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_d, "after": "latest", "wait": 0}))
        self.assertTrue(obj["hostOnline"])

        # --- hostOnline: a host long poll marks host active at start and end
        device_e = self.fresh_device("e")
        thread, box = self.start_long_poll(
            "/api/host/recv?" + urlencode({"device": device_e, "after": 0, "wait": 0.6})
        )
        time.sleep(0.2)
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_e, "after": "latest", "wait": 0}))
        self.assertTrue(obj["hostOnline"])
        result = self.finish_long_poll(thread, box)
        self.assertEqual(result["messages"], [])
        self.assertEqual(result["head"], 0)
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_e, "after": "latest", "wait": 0}))
        self.assertTrue(obj["hostOnline"])

    def test_06_device_isolation(self) -> None:
        device_a = self.fresh_device("a")
        device_b = self.fresh_device("b")
        device_c = self.fresh_device("c")
        device_d = self.fresh_device("d")

        seq_a1 = self.post_json("/api/phone/send?" + urlencode({"device": device_a}), {"to": "A1"})["seq"]
        seq_b1 = self.post_json("/api/phone/send?" + urlencode({"device": device_b}), {"to": "B1"})["seq"]
        seq_a2 = self.post_json("/api/phone/send?" + urlencode({"device": device_a}), {"to": "A2"})["seq"]
        # Independent sequences per device.
        self.assertEqual((seq_a1, seq_b1, seq_a2), (1, 1, 2))

        obj = self.get_json("/api/host/recv?" + urlencode({"device": device_a, "after": 0, "wait": 0}))
        self.assertEqual(obj["head"], 2)
        self.assertEqual([m["payload"] for m in obj["messages"]], [{"to": "A1"}, {"to": "A2"}])
        obj = self.get_json("/api/host/recv?" + urlencode({"device": device_b, "after": 0, "wait": 0}))
        self.assertEqual(obj["head"], 1)
        self.assertEqual([m["payload"] for m in obj["messages"]], [{"to": "B1"}])
        obj = self.get_json("/api/host/recv?" + urlencode({"device": device_c, "after": "latest", "wait": 0}))
        self.assertEqual(obj, {"ok": True, "messages": [], "head": 0, "gap": False})

        # Host -> phone isolation and per-device hostOnline.
        self.post_json("/api/host/send?" + urlencode({"device": device_a}), {"from": "A1"})
        self.post_json("/api/host/send?" + urlencode({"device": device_a}), {"from": "A2"})
        self.post_json("/api/host/send?" + urlencode({"device": device_b}), {"from": "B1"})

        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_a, "after": 0, "wait": 0}))
        self.assertEqual(obj["head"], 2)
        self.assertEqual([m["payload"] for m in obj["messages"]], [{"from": "A1"}, {"from": "A2"}])
        self.assertTrue(obj["hostOnline"])
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_b, "after": 0, "wait": 0}))
        self.assertEqual(obj["head"], 1)
        self.assertEqual([m["payload"] for m in obj["messages"]], [{"from": "B1"}])
        self.assertTrue(obj["hostOnline"])
        # device_c had a host request above so it is online; untouched device_d is offline.
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_c, "after": "latest", "wait": 0}))
        self.assertTrue(obj["hostOnline"])
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device_d, "after": "latest", "wait": 0}))
        self.assertEqual(obj["head"], 0)
        self.assertEqual(obj["messages"], [])
        self.assertFalse(obj["hostOnline"])

    def test_07_gap_semantics_and_queue_overflow(self) -> None:
        device = self.fresh_device()
        host_path = "/api/host/recv?" + urlencode({"device": device, "after": 0, "wait": 0})
        phone_latest = "/api/phone/recv?" + urlencode({"device": device, "after": "latest", "wait": 0})
        host_send = "/api/host/send?" + urlencode({"device": device})

        # after > head (fresh relay / sequence reset) -> gap=true immediately.
        obj = self.get_json("/api/host/recv?" + urlencode({"device": device, "after": 5, "wait": 0}))
        self.assertEqual(obj, {"ok": True, "messages": [], "head": 0, "gap": True})
        started = time.monotonic()
        obj = self.get_json("/api/host/recv?" + urlencode({"device": device, "after": 5, "wait": 10}))
        self.assertLess(time.monotonic() - started, 2.0)
        self.assertEqual(obj["gap"], True)
        self.assertEqual(obj["messages"], [])

        # Fill 305 messages into to_phone (queue keeps only newest 300).
        total = 305
        for n in range(1, total + 1):
            obj = self.post_json(host_send, {"n": n})
            self.assertEqual(obj["seq"], n)

        obj = self.get_json(phone_latest)
        self.assertEqual(obj["head"], total)
        self.assertEqual(obj["messages"], [])
        self.assertFalse(obj["gap"])

        # after=0: messages 1..5 were evicted -> gap=true, 300 messages 6..305.
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device, "after": 0, "wait": 0}))
        self.assertEqual(obj["head"], total)
        self.assertTrue(obj["gap"])
        self.assertEqual(len(obj["messages"]), 300)
        self.assertEqual([m["seq"] for m in obj["messages"]], list(range(6, total + 1)))
        self.assertEqual(obj["messages"][0]["payload"], {"n": 6})
        self.assertEqual(obj["messages"][-1]["payload"], {"n": 305})
        self.assertTrue(obj["hostOnline"])

        # after=4 still misses seq 5 -> gap=true.
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device, "after": 4, "wait": 0}))
        self.assertTrue(obj["gap"])
        self.assertEqual([m["seq"] for m in obj["messages"]], list(range(6, total + 1)))

        # after=5 is contiguous (starts at 6) -> gap=false.
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device, "after": 5, "wait": 0}))
        self.assertFalse(obj["gap"])
        self.assertEqual([m["seq"] for m in obj["messages"]], list(range(6, total + 1)))

        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device, "after": 6, "wait": 0}))
        self.assertFalse(obj["gap"])
        self.assertEqual(len(obj["messages"]), 299)
        self.assertEqual(obj["messages"][0]["seq"], 7)

        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device, "after": 304, "wait": 0}))
        self.assertFalse(obj["gap"])
        self.assertEqual([m["seq"] for m in obj["messages"]], [305])

        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device, "after": 305, "wait": 0}))
        self.assertEqual(obj["messages"], [])
        self.assertEqual(obj["head"], 305)
        self.assertFalse(obj["gap"])

        # after > head -> gap=true (e.g. relay restarted and seq reset).
        obj = self.get_json("/api/phone/recv?" + urlencode({"device": device, "after": 306, "wait": 0}))
        self.assertEqual(obj["messages"], [])
        self.assertEqual(obj["head"], 305)
        self.assertTrue(obj["gap"])

        # Same after > head behavior on the to_host direction with wait=0.
        obj = self.get_json("/api/host/recv?" + urlencode({"device": device, "after": 999, "wait": 0}))
        self.assertEqual(obj, {"ok": True, "messages": [], "head": 0, "gap": True})

    def test_08_client_disconnect_does_not_break_server(self) -> None:
        device = self.fresh_device()
        request_bytes = (
            "GET /api/host/recv?device=%s&after=0&wait=5 HTTP/1.1\r\n"
            "Host: 127.0.0.1\r\n"
            "Authorization: Bearer %s\r\n"
            "Connection: close\r\n\r\n" % (device, TOKEN)
        ).encode("ascii")
        sock = socket.create_connection((self.host, self.port), timeout=5.0)
        try:
            sock.sendall(request_bytes)
        finally:
            sock.close()

        time.sleep(0.25)
        # Wake the abandoned long poll; its write hits a closed socket and must be swallowed.
        seq = self.post_json("/api/phone/send?" + urlencode({"device": device}), {"type": "ping"})["seq"]
        self.assertEqual(seq, 1)
        time.sleep(0.25)

        obj = self.get_json("/health", token=None)
        self.assertTrue(obj["ok"])
        obj = self.get_json("/api/host/recv?" + urlencode({"device": device, "after": "latest", "wait": 0}))
        self.assertEqual(obj["head"], 1)


# ---------------------------------------------------------------------------
# CLI / lifecycle tests (separate processes)
# ---------------------------------------------------------------------------


class RelayServerCliTests(unittest.TestCase):
    def test_missing_token_exits_nonzero(self) -> None:
        env = os.environ.copy()
        env.pop("WMOBILE_RELAY_TOKEN", None)
        started = time.monotonic()
        result = subprocess.run(
            [sys.executable, RELAY_SCRIPT, "--port", "0", "--bind", "127.0.0.1"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=START_TIMEOUT,
            env=env,
        )
        self.assertLess(time.monotonic() - started, START_TIMEOUT)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("WMOBILE_RELAY_TOKEN", result.stderr)

    def test_env_token_custom_html_and_sigterm_clean_exit(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            custom_html = os.path.join(tmp_dir, "custom.html")
            with open(custom_html, "w", encoding="utf-8") as handle:
                handle.write("<!doctype html><html><body><h1>自定义中继页面</h1></body></html>")
            relay = RelayProcess(
                use_token_arg=False,
                env_token=ENV_TOKEN,
                html=custom_html,
            )
            try:
                self.assertIsNotNone(relay.port)
                status, headers, payload = http_request(
                    relay.host, int(relay.port), "GET", "/", token=None, timeout=REQUEST_TIMEOUT
                )
                self.assertEqual(status, 200)
                self.assertEqual(headers.get("content-type"), "text/html; charset=utf-8")
                self.assertEqual(headers.get("cache-control"), "no-store")
                self.assertIn("自定义中继页面", payload.decode("utf-8"))

                # --html custom page served, env token accepted, wrong token rejected.
                status, headers, payload = http_request(
                    relay.host, int(relay.port), "GET",
                    "/api/phone/recv?device=pc&after=latest&wait=0",
                    token=ENV_TOKEN,
                    timeout=REQUEST_TIMEOUT,
                )
                self.assertEqual(status, 200, msg=payload[:200])
                self.assertTrue(json.loads(payload.decode("utf-8"))["ok"])

                status, headers, payload = http_request(
                    relay.host, int(relay.port), "GET",
                    "/api/phone/recv?device=pc&after=latest&wait=0",
                    token=TOKEN,
                    timeout=REQUEST_TIMEOUT,
                )
                self.assertEqual(status, 401)
                self.assertEqual(json.loads(payload.decode("utf-8"))["error"], "unauthorized")
            finally:
                returncode = relay.stop()

            self.assertEqual(returncode, 0, msg="relay should exit cleanly on SIGTERM; logs=%r" % (relay.lines[-12:],))
            self.assertTrue(any("listening on" in line for line in relay.lines))
            self.assertTrue(any("stopped" in line for line in relay.lines))


if __name__ == "__main__":
    unittest.main(verbosity=2)
