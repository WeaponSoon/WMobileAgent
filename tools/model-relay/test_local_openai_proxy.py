#!/usr/bin/env python3
"""Tests for tools/model-relay/local_openai_proxy.py (stdlib unittest).

Run:
    python3 -m unittest -v tools/model-relay/test_local_openai_proxy.py

Covers pure-Python AES-256-GCM/HKDF protocol vectors, config onboarding,
and an end-to-end local proxy -> relay -> Node model host -> mock OpenAI
upstream flow with streaming SSE, tool-call passthrough, auth errors,
wrong E2E key handling and client cancellation.  Every wait has a hard
timeout and all child processes/servers are cleaned up.
"""

from __future__ import annotations

import contextlib
import http.client
import http.server
import io
import json
import os
import pathlib
import shutil
import socket
import stat
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from typing import Any, Dict, List, Optional, Tuple

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import local_openai_proxy as proxy  # noqa: E402

RELAY_SERVER = HERE / "model_relay_server.py"
HOST_SCRIPT = HERE / "model_host.js"
CLIENT_TOKEN = "test-local-proxy-client-token"
HOST_TOKEN = "test-local-proxy-host-token"
UPSTREAM_KEY = "test-upstream-omlx-key"
E2E_KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
WRONG_E2E_KEY = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"


class TimeoutMixin:
    def setUp(self) -> None:
        self._old_alarm = None
        try:
            import signal

            self._old_alarm = signal.alarm(40)
        except Exception:
            pass

    def tearDown(self) -> None:
        try:
            import signal

            if self._old_alarm is not None:
                signal.alarm(0)
        except Exception:
            pass


def find_node() -> Optional[str]:
    candidate = shutil.which("node")
    if candidate:
        return candidate
    for path in ("/opt/homebrew/bin/node", "/usr/local/bin/node"):
        if os.path.exists(path):
            return path
    return None


def free_port() -> int:
    sock = socket.socket()
    try:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])
    finally:
        sock.close()


def http_json(
    port: int,
    method: str,
    path: str,
    *,
    token: Optional[str] = None,
    body: Optional[bytes] = None,
    headers: Optional[Dict[str, str]] = None,
    timeout: float = 10.0,
) -> Tuple[int, Dict[str, str], bytes]:
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
    try:
        hdr = dict(headers or {})
        if token is not None:
            hdr["Authorization"] = "Bearer " + token
        if body is not None:
            hdr.setdefault("Content-Type", "application/json")
            hdr["Content-Length"] = str(len(body))
        conn.request(method, path, body=body, headers=hdr)
        response = conn.getresponse()
        raw = response.read()
        return response.status, {k.lower(): v for k, v in response.getheaders()}, raw
    finally:
        conn.close()


class RelayProc:
    def __init__(self) -> None:
        self.proc = subprocess.Popen(
            [
                sys.executable,
                "-u",
                str(RELAY_SERVER),
                "--port",
                "0",
                "--bind",
                "127.0.0.1",
                "--client-token",
                CLIENT_TOKEN,
                "--host-token",
                HOST_TOKEN,
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            text=True,
            bufsize=1,
        )
        self.port: Optional[int] = None
        self.lines: List[str] = []
        self._ready = threading.Event()
        self._reader = threading.Thread(target=self._read, daemon=True)
        self._reader.start()
        if not self._ready.wait(8.0) or self.port is None:
            self.stop()
            raise RuntimeError("relay did not start: %s" % "\n".join(self.lines[-8:]))

    def _read(self) -> None:
        assert self.proc.stderr is not None
        import re

        for line in self.proc.stderr:
            self.lines.append(line.strip())
            m = re.search(r"listening on http://\S+:(\d+)", line)
            if m and self.port is None:
                self.port = int(m.group(1))
                self._ready.set()
        self._ready.set()

    def stop(self) -> None:
        if self.proc.poll() is None:
            try:
                self.proc.terminate()
                self.proc.wait(timeout=5.0)
            except Exception:
                try:
                    self.proc.kill()
                    self.proc.wait(timeout=3.0)
                except Exception:
                    pass
        self._reader.join(timeout=2.0)
        try:
            if self.proc.stderr:
                self.proc.stderr.close()
        except Exception:
            pass


class MockUpstream:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.requests: List[Dict[str, Any]] = []
        self.cancel_event = threading.Event()
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.0"

            def log_message(self, fmt: str, *args: Any) -> None:
                return

            def _check_auth(self) -> bool:
                if self.headers.get("Authorization") != "Bearer " + UPSTREAM_KEY:
                    data = json.dumps({"error": {"message": "bad upstream key"}}).encode()
                    self.send_response(401)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                    return False
                return True

            def do_GET(self) -> None:
                if not self._check_auth():
                    return
                if self.path != "/v1/models":
                    self.send_error(404)
                    return
                data = json.dumps(
                    {"object": "list", "data": [{"id": "mock-local-model", "object": "model"}]}
                ).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self) -> None:
                if not self._check_auth():
                    return
                if self.path != "/v1/chat/completions":
                    self.send_error(404)
                    return
                length = int(self.headers.get("Content-Length") or "0")
                raw = self.rfile.read(length)
                try:
                    parsed = json.loads(raw.decode("utf-8"))
                except Exception:
                    parsed = None
                with outer.lock:
                    outer.requests.append(
                        {
                            "headers": {k.lower(): v for k, v in self.headers.items()},
                            "body": parsed,
                        }
                    )
                if isinstance(parsed, dict) and parsed.get("model") == "error-model":
                    data = json.dumps({"error": {"message": "mock upstream error"}}).encode()
                    self.send_response(400)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                    return
                content = ""
                if isinstance(parsed, dict) and parsed.get("messages"):
                    content = str(parsed["messages"][0].get("content", ""))
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.send_header("Cache-Control", "no-cache")
                self.end_headers()
                try:
                    if content == "HANG":
                        self.wfile.write(b'data: {"choices":[{"delta":{"content":"start"}}]}\n\n')
                        self.wfile.flush()
                        for i in range(100):
                            time.sleep(0.1)
                            self.wfile.write(
                                (f'data: {{"choices":[{{"delta":{{"content":"{i}"}}}}]}}\n\n').encode()
                            )
                            self.wfile.flush()
                        return
                    chunks = [
                        'data: {"choices":[{"delta":{"reasoning_content":"think"}}]}\n\n',
                        'data: {"choices":[{"delta":{"content":"hello"}}]}\n\n',
                    ]
                    if isinstance(parsed, dict) and parsed.get("tools"):
                        chunks.append(
                            'data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"read_text","arguments":"{}"}}]}}]}\n\n'
                        )
                    chunks.append(
                        'data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":2}}\n\n'
                    )
                    chunks.append("data: [DONE]\n\n")
                    for chunk in chunks:
                        self.wfile.write(chunk.encode())
                        self.wfile.flush()
                        time.sleep(0.02)
                except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                    outer.cancel_event.set()

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self) -> None:
        try:
            self.server.shutdown()
            self.server.server_close()
            self.server.server_close()
        except Exception:
            pass
        try:
            self.server.close()
        except Exception:
            pass


class LocalProxyTests(TimeoutMixin, unittest.TestCase):
    def test_pure_aes_gcm_and_protocol_vector(self) -> None:
        # NIST AES-256 ECB vector.
        key = bytes.fromhex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        pt = bytes.fromhex("00112233445566778899aabbccddeeff")
        rk = proxy._expand_key_256(key)
        self.assertEqual(
            proxy._aes_encrypt_block(pt, rk).hex(),
            "8ea2b7ca516745bfeafc49904b496089",
        )
        # Known E2E protocol vector (must match model_host.js / Android).
        crypto = proxy.ModelRelayCrypto(E2E_KEY)
        self.assertEqual(crypto.kid, "90c69600977230d1")
        nonce = bytes(range(12))
        plain = b"\x01" + b'{"type":"request","method":"GET","path":"/models"}'
        frame = crypto.encrypt_frame(
            proxy.DIR_C2H, "pc", "00112233445566778899aabbccddeeff", 1, plain, nonce
        )
        self.assertEqual(
            frame["data"],
            "M-RnyXgcVZmIEPXzcoOrId5z457VsvLVBkpCLFmS-piKbEaziKvMGfvotS9nPFT4vcpurpjUrbZ0RLsraUsKtTrbGQ",
        )
        self.assertEqual(
            crypto.decrypt_frame(proxy.DIR_C2H, "pc", "00112233445566778899aabbccddeeff", 1, frame),
            plain,
        )
        # Tampered ciphertext fails.
        bad = dict(frame)
        data = bytearray(proxy.base64url_decode(frame["data"]))
        data[0] ^= 1
        bad["data"] = proxy.base64url_encode(bytes(data))
        with self.assertRaises(proxy.CryptoError) as ctx:
            crypto.decrypt_frame(proxy.DIR_C2H, "pc", "00112233445566778899aabbccddeeff", 1, bad)
        self.assertEqual(ctx.exception.code, "decrypt_failed")
        # Larger pure-Python roundtrip > one block and AAD bindings.
        pure = proxy.PureAESGCM(crypto.c2h_key)
        nonce2 = os.urandom(12)
        big = os.urandom(3000)
        aad = b"aad-bind"
        sealed = pure.encrypt(nonce2, big, aad)
        self.assertEqual(pure.decrypt(nonce2, sealed, aad), big)
        with self.assertRaises(ValueError):
            pure.decrypt(nonce2, sealed, aad + b"x")

    def test_client_connection_reset_is_handled_quietly(self) -> None:
        cfg = proxy.ProxyConfig(
            config_path=pathlib.Path(tempfile.gettempdir()) / "unused-proxy-config.json",
            relay_url="http://127.0.0.1:1",
            client_token="x",
            e2e_key=E2E_KEY,
            device_id="pc",
            local_api_key="sk-test",
            local_host="127.0.0.1",
            local_port=0,
        )
        server = proxy.ProxyHTTPServer(("127.0.0.1", 0), cfg, None)
        port = int(server.server_address[1])
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        thread.start()
        self.addCleanup(lambda: (server.shutdown(), server.server_close()))
        stderr_buf = io.StringIO()
        with contextlib.redirect_stderr(stderr_buf):
            for _ in range(3):
                sock = socket.create_connection(("127.0.0.1", port), timeout=2.0)
                # Force a TCP RST, reproducing Windows WinError 10054 / macOS reset.
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
                sock.close()
            time.sleep(0.25)
            status, _, raw = http_json(port, "GET", "/health", timeout=3)
            self.assertEqual(status, 200)
            self.assertTrue(json.loads(raw)["ok"])
        self.assertNotIn("Traceback", stderr_buf.getvalue())
        self.assertNotIn("ConnectionResetError", stderr_buf.getvalue())

    def test_onboarding_and_config_persistence(self) -> None:
        tmp = pathlib.Path(tempfile.mkdtemp(prefix="wmobile-proxy-test-"))
        self.addCleanup(lambda: shutil.rmtree(tmp, ignore_errors=True))
        cfg_path = tmp / "config.json"
        inputs = iter(["https://43.139.27.70:18789"])
        secrets_iter = iter([CLIENT_TOKEN, E2E_KEY])
        prompts = []
        outputs = []

        def fake_input(prompt_text: str) -> str:
            prompts.append(prompt_text)
            return next(inputs)

        def fake_secret(prompt_text: str) -> str:
            prompts.append(prompt_text)
            return next(secrets_iter)

        cfg = proxy.load_or_init_config(
            cfg_path,
            port_override=0,
            input_fn=fake_input,
            secret_fn=fake_secret,
            print_fn=lambda *a, **k: outputs.append(" ".join(str(x) for x in a)),
        )
        self.assertEqual(cfg.relay_url, "https://43.139.27.70:18789")
        self.assertEqual(cfg.client_token, CLIENT_TOKEN)
        self.assertEqual(cfg.e2e_key, E2E_KEY)
        self.assertEqual(cfg.device_id, "pc")
        self.assertTrue(cfg.local_api_key.startswith("sk-wmobile-local-"))
        self.assertEqual(stat.S_IMODE(cfg_path.stat().st_mode), 0o600)
        self.assertEqual(stat.S_IMODE(cfg_path.parent.stat().st_mode), 0o700)
        self.assertEqual(len(prompts), 3)
        stored = json.loads(cfg_path.read_text(encoding="utf-8"))
        self.assertEqual(stored["client_token"], CLIENT_TOKEN)
        self.assertEqual(stored["e2e_key"], E2E_KEY)

        # Second run must reuse stored config without prompting and keep key.
        cfg2 = proxy.load_or_init_config(
            cfg_path,
            port_override=0,
            input_fn=lambda p: (_ for _ in ()).throw(AssertionError("should not prompt")),
            secret_fn=lambda p: (_ for _ in ()).throw(AssertionError("should not prompt")),
        )
        self.assertEqual(cfg2.local_api_key, cfg.local_api_key)
        self.assertEqual(cfg2.relay_url, cfg.relay_url)

        # Harness information output contains all required URLs/API key.
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            proxy.print_harness_info(cfg2, 18090)
        out = buf.getvalue()
        self.assertIn("http://127.0.0.1:18090/v1", out)
        self.assertIn("http://127.0.0.1:18090/v1/models", out)
        self.assertIn(cfg2.local_api_key, out)

        # --reset style re-prompts and accepts prefixed key; invalid input retries.
        inputs2 = iter(["http://bad-public.example.com", "https://relay.example.com:18789"])
        secrets2 = iter(["", CLIENT_TOKEN, "wmobile-model-e2e-v1:" + E2E_KEY])
        prompts2 = []

        def fake_input2(p: str) -> str:
            prompts2.append(p)
            return next(inputs2)

        def fake_secret2(p: str) -> str:
            prompts2.append(p)
            return next(secrets2)

        cfg3 = proxy.load_or_init_config(
            cfg_path,
            reset=True,
            port_override=0,
            input_fn=fake_input2,
            secret_fn=fake_secret2,
            print_fn=lambda *a, **k: None,
        )
        self.assertEqual(cfg3.relay_url, "https://relay.example.com:18789")
        self.assertEqual(cfg3.e2e_key, E2E_KEY)
        self.assertGreaterEqual(len(prompts2), 5)
        self.assertNotEqual(cfg3.local_api_key, cfg.local_api_key)

    def test_proxy_end_to_end_with_real_relay_and_host(self) -> None:
        node = find_node()
        if not node:
            self.skipTest("node not available for model host")
        tmp = pathlib.Path(tempfile.mkdtemp(prefix="wmobile-proxy-e2e-"))
        self.addCleanup(lambda: shutil.rmtree(tmp, ignore_errors=True))
        relay = RelayProc()
        self.addCleanup(relay.stop)
        upstream = MockUpstream()
        self.addCleanup(upstream.close)

        host_config = {
            "relay_url": f"http://127.0.0.1:{relay.port}",
            "device_id": "pc",
            "host_token": HOST_TOKEN,
            "client_token": CLIENT_TOKEN,
            "e2e_key": E2E_KEY,
            "upstream_base_url": f"http://127.0.0.1:{upstream.port}/v1",
            "upstream_api_key": UPSTREAM_KEY,
        }
        host_config_path = tmp / "host-config.json"
        host_config_path.write_text(json.dumps(host_config), encoding="utf-8")
        os.chmod(host_config_path, 0o600)
        host_proc = subprocess.Popen(
            [node, str(HOST_SCRIPT), "--config", str(host_config_path)],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            text=True,
        )
        self.addCleanup(self._stop_proc, host_proc)
        # Wait for host online.
        deadline = time.time() + 8.0
        while time.time() < deadline:
            status, _, raw = http_json(
                int(relay.port),
                "GET",
                "/api/client/recv?device=pc&after=latest&wait=0",
                token=CLIENT_TOKEN,
                timeout=3,
            )
            if status == 200 and json.loads(raw.decode()).get("hostOnline") is True:
                break
            time.sleep(0.1)
        else:
            self.fail("host did not come online")

        def start_proxy(e2e_key: str, api_key: str) -> Tuple[subprocess.Popen, int]:
            port = free_port()
            cfg_path = tmp / f"proxy-config-{port}.json"
            cfg_path.write_text(
                json.dumps(
                    {
                        "relay_url": f"http://127.0.0.1:{relay.port}",
                        "client_token": CLIENT_TOKEN,
                        "e2e_key": e2e_key,
                        "device_id": "pc",
                        "local_api_key": api_key,
                        "local_host": "127.0.0.1",
                        "local_port": port,
                    }
                ),
                encoding="utf-8",
            )
            os.chmod(cfg_path, 0o600)
            out_path = tmp / f"proxy-{port}.out"
            out_file = open(out_path, "w", encoding="utf-8")
            proc = subprocess.Popen(
                [sys.executable, str(HERE / "local_openai_proxy.py"), "--config", str(cfg_path)],
                stdout=out_file,
                stderr=subprocess.STDOUT,
            )
            out_file.close()
            self.addCleanup(self._stop_proc, proc)
            wait_deadline = time.time() + 8.0
            while time.time() < wait_deadline:
                try:
                    status, _, _ = http_json(port, "GET", "/health", timeout=1)
                    if status == 200:
                        return proc, port
                except Exception:
                    pass
                if proc.poll() is not None:
                    break
                time.sleep(0.1)
            logs = out_path.read_text(encoding="utf-8", errors="ignore") if out_path.exists() else ""
            self.fail("local proxy did not start: " + logs[-1000:])

        local_key = "sk-wmobile-local-test-key"
        _proc, port = start_proxy(E2E_KEY, local_key)

        # Auth 401 on models.
        status, _, raw = http_json(port, "GET", "/v1/models")
        self.assertEqual(status, 401)
        self.assertEqual(json.loads(raw)["error"]["code"], "invalid_api_key")
        status, _, raw = http_json(port, "GET", "/v1/models", token="wrong")
        self.assertEqual(status, 401)

        # Models through E2E relay/host.
        status, _, raw = http_json(port, "GET", "/v1/models", token=local_key)
        self.assertEqual(status, 200, raw[:300])
        body = json.loads(raw)
        self.assertEqual(body["data"][0]["id"], "mock-local-model")

        # Chat SSE streaming + tools passthrough (harness API key not forwarded).
        chat_req = {
            "model": "mock-local-model",
            "stream": True,
            "messages": [{"role": "user", "content": "hi"}],
            "tools": [{"type": "function", "function": {"name": "read_text", "parameters": {}}}],
        }
        status, headers, raw = http_json(
            port,
            "POST",
            "/v1/chat/completions",
            token=local_key,
            body=json.dumps(chat_req).encode(),
            timeout=15,
        )
        self.assertEqual(status, 200, raw[:300])
        self.assertIn("text/event-stream", headers.get("content-type", ""))
        text = raw.decode("utf-8")
        self.assertIn('"content":"hello"', text)
        self.assertIn('"tool_calls"', text)
        self.assertIn("data: [DONE]", text)
        self.assertTrue(upstream.requests)
        last = upstream.requests[-1]
        self.assertEqual(last["headers"].get("authorization"), "Bearer " + UPSTREAM_KEY)
        self.assertEqual(last["body"], chat_req)
        self.assertNotIn(local_key, json.dumps(last))
        self.assertNotIn(CLIENT_TOKEN, json.dumps(last))

        # Non-SSE JSON error and upstream error body forwarded.
        status, headers, raw = http_json(
            port,
            "POST",
            "/v1/chat/completions",
            token=local_key,
            body=json.dumps({"model": "error-model", "messages": []}).encode(),
            timeout=15,
        )
        self.assertEqual(status, 400)
        self.assertEqual(json.loads(raw)["error"]["message"], "mock upstream error")

        # Wrong E2E key yields clear key mismatch error (not success).
        _proc2, port2 = start_proxy(WRONG_E2E_KEY, "sk-wrong-key-test")
        status, _, raw = http_json(port2, "GET", "/v1/models", token="sk-wrong-key-test", timeout=15)
        self.assertEqual(status, 502, raw[:300])
        self.assertIn("密钥不匹配", raw.decode("utf-8"))

        # Client disconnect mid-stream propagates encrypted cancel to upstream.
        upstream.cancel_event.clear()
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        hang_body = json.dumps(
            {
                "model": "mock-local-model",
                "stream": True,
                "messages": [{"role": "user", "content": "HANG"}],
            }
        ).encode()
        conn.request(
            "POST",
            "/v1/chat/completions",
            body=hang_body,
            headers={
                "Authorization": "Bearer " + local_key,
                "Content-Type": "application/json",
                "Content-Length": str(len(hang_body)),
            },
        )
        response = conn.getresponse()
        self.assertEqual(response.status, 200)
        first = response.readline()
        self.assertIn(b"start", first)
        conn.close()  # abrupt client disconnect
        self.assertTrue(upstream.cancel_event.wait(6.0), "upstream did not receive cancel")
        self._stop_proc(_proc2)

    @staticmethod
    def _stop_proc(proc: subprocess.Popen) -> None:
        if proc.poll() is None:
            try:
                proc.terminate()
                proc.wait(timeout=4.0)
            except Exception:
                try:
                    proc.kill()
                    proc.wait(timeout=3.0)
                except Exception:
                    pass
        try:
            if proc.stderr:
                proc.stderr.close()
        except Exception:
            pass


if __name__ == "__main__":
    unittest.main(verbosity=2)
