#!/usr/bin/env python3
"""WMobileAgent model relay server (Python 3 standard library only).

The relay only forwards opaque JSON envelopes between the phone client and
the Mac model host using HTTP long polling.  All encryption/decryption and
OpenAI protocol handling stays on the two endpoints; the relay never parses
or logs message contents.

API summary (role-specific Bearer tokens):

  GET  /health                                  (no auth)
  GET  /api/client/recv?device=&after=&wait=    (client token)
  POST /api/client/send?device=                 (client token)
  GET  /api/host/recv?device=&after=&wait=      (host token)
  POST /api/host/send?device=                   (host token)

Queues are kept in memory per device (max 512 messages each direction,
message TTL 300 seconds).
"""

from __future__ import annotations

import argparse
import hmac
import json
import math
import os
import re
import signal
import sys
import threading
import time
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Deque, Dict, List, Optional, Tuple, Union
from urllib.parse import parse_qs, urlsplit

SERVICE_NAME = "wmobile-model-relay"
PROTOCOL_VERSION = 1

QUEUE_MAXLEN = 512
MAX_BODY_BYTES = 64 * 1024
MESSAGE_TTL = 300.0
HOST_ONLINE_TTL = 45.0
MAX_WAIT_SECONDS = 25.0
DEFAULT_WAIT_SECONDS = 20.0
DEFAULT_DEVICE = "pc"
MAX_DEVICE_LEN = 64

DEVICE_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
AFTER_RE = re.compile(r"^[0-9]+$")

JSON_CONTENT_TYPE = "application/json; charset=utf-8"


def log(message: str) -> None:
    """Write a concise, timestamped line to stderr (never message bodies)."""
    stamp = time.strftime("%Y-%m-%d %H:%M:%S")
    try:
        sys.stderr.write("[%s] [model-relay] %s\n" % (stamp, message))
        sys.stderr.flush()
    except Exception:
        pass


def _reject_json_constant(value: str) -> Any:
    raise ValueError("invalid JSON constant: %s" % value)


class DeviceState:
    """In-memory queues and host activity for a single device id."""

    def __init__(self, name: str) -> None:
        self.name = name
        self.lock = threading.Lock()
        # Both conditions share the same lock; to_host wakes host long polls,
        # to_client wakes phone/client long polls.
        self.host_cond = threading.Condition(self.lock)
        self.client_cond = threading.Condition(self.lock)
        self.to_host: Deque[Dict[str, Any]] = deque(maxlen=QUEUE_MAXLEN)
        self.to_client: Deque[Dict[str, Any]] = deque(maxlen=QUEUE_MAXLEN)
        self.head_to_host = 0
        self.head_to_client = 0
        self.last_host_seen: Optional[float] = None

    def touch_host_locked(self) -> None:
        self.last_host_seen = time.monotonic()

    def host_online_locked(self) -> bool:
        if self.last_host_seen is None:
            return False
        return (time.monotonic() - self.last_host_seen) <= HOST_ONLINE_TTL

    def push_to_host(self, payload: Dict[str, Any]) -> int:
        """Client -> Mac host. Returns the assigned sequence number."""
        now = time.monotonic()
        with self.lock:
            self.head_to_host += 1
            seq = self.head_to_host
            self.to_host.append({"seq": seq, "payload": payload, "ts": now})
            self.host_cond.notify_all()
            return seq

    def push_to_client(self, payload: Dict[str, Any]) -> int:
        """Mac host -> client. Returns the assigned sequence number."""
        now = time.monotonic()
        with self.lock:
            self.head_to_client += 1
            seq = self.head_to_client
            self.to_client.append({"seq": seq, "payload": payload, "ts": now})
            # A host send is host activity.
            self.touch_host_locked()
            self.client_cond.notify_all()
            return seq


class RelayState:
    """Device registry shared by all handler threads."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._devices: Dict[str, DeviceState] = {}
        self.stopping = threading.Event()

    def get_device(self, name: str) -> DeviceState:
        with self._lock:
            device = self._devices.get(name)
            if device is None:
                device = DeviceState(name)
                self._devices[name] = device
            return device

    def wake_all(self) -> None:
        self.stopping.set()
        with self._lock:
            devices = list(self._devices.values())
        for device in devices:
            with device.lock:
                device.host_cond.notify_all()
                device.client_cond.notify_all()


def _prune_expired_locked(queue: Deque[Dict[str, Any]], now: float) -> None:
    while queue and (now - float(queue[0].get("ts", now))) > MESSAGE_TTL:
        queue.popleft()


def queue_snapshot(
    queue: Deque[Dict[str, Any]],
    head: int,
    after: Union[int, str],
    latest: bool,
) -> Tuple[List[Dict[str, Any]], int, bool]:
    """Take a snapshot for a recv request. Caller must hold the device lock."""
    if latest:
        return [], head, False
    assert isinstance(after, int)
    now = time.monotonic()
    _prune_expired_locked(queue, now)
    if after > head:
        # Relay restarted (sequence numbers reset) or the client is ahead.
        return [], head, True
    if after == head:
        return [], head, False
    if not queue:
        # after < head but all messages expired or were dropped.
        return [], head, True
    messages = [
        {"seq": entry["seq"], "payload": entry["payload"]}
        for entry in queue
        if entry["seq"] > after
    ]
    if not messages:
        return [], head, True
    first_seq = queue[0]["seq"]
    gap = (after + 1) < first_seq
    return messages, head, gap


class RelayHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    block_on_close = False

    def __init__(
        self,
        server_address: Tuple[str, int],
        client_token: str,
        host_token: str,
    ) -> None:
        self.state = RelayState()
        self.client_token = client_token
        self.host_token = host_token
        super().__init__(server_address, RelayHandler)

    def handle_error(self, request: Any, client_address: Any) -> None:
        exc = sys.exc_info()[1]
        peer = client_address[0] if client_address else "?"
        if isinstance(exc, (BrokenPipeError, ConnectionResetError, ConnectionAbortedError)):
            log("client %s disconnected" % peer)
        else:
            log("connection error from %s: %r" % (peer, exc))


class RelayHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "WMobileModelRelay/1"
    sys_version = ""
    timeout = 40

    @property
    def state(self) -> RelayState:
        return self.server.state  # type: ignore[attr-defined]

    def log_message(self, fmt: str, *args: Any) -> None:
        try:
            log("%s %s" % (self.address_string(), fmt % args))
        except Exception:
            pass

    def _send_bytes(
        self,
        status: int,
        body: bytes,
        content_type: str,
        extra_headers: Optional[Dict[str, str]] = None,
    ) -> None:
        try:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            if self.close_connection:
                self.send_header("Connection", "close")
            if extra_headers:
                for key, value in extra_headers.items():
                    self.send_header(key, value)
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except OSError as exc:
            self.close_connection = True
            log("write error: %r" % (exc,))

    def _send_json(
        self,
        status: int,
        obj: Dict[str, Any],
        extra_headers: Optional[Dict[str, str]] = None,
    ) -> None:
        body = json.dumps(obj, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
        self._send_bytes(status, body, JSON_CONTENT_TYPE, extra_headers)

    def _token_role(self) -> Optional[str]:
        header = self.headers.get("Authorization")
        if not header or not header.startswith("Bearer "):
            return None
        candidate = header[len("Bearer "):]
        c_bytes = candidate.encode("utf-8")
        client_token = self.server.client_token  # type: ignore[attr-defined]
        host_token = self.server.host_token  # type: ignore[attr-defined]
        if hmac.compare_digest(c_bytes, client_token.encode("utf-8")):
            return "client"
        if hmac.compare_digest(c_bytes, host_token.encode("utf-8")):
            return "host"
        return None

    def _require_role(self, expected: str) -> bool:
        role = self._token_role()
        if role is None:
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return False
        if role != expected:
            self._send_json(403, {"ok": False, "error": "forbidden_role"})
            return False
        return True

    def _method_not_allowed(self, allow: Optional[str] = None) -> None:
        headers = {"Allow": allow} if allow else None
        self._send_json(405, {"ok": False, "error": "method_not_allowed"}, headers)

    @staticmethod
    def _query(path: str) -> Tuple[str, Dict[str, List[str]]]:
        parsed = urlsplit(path)
        return parsed.path, parse_qs(parsed.query, keep_blank_values=True)

    @staticmethod
    def _device_from_query(query: Dict[str, List[str]]) -> Optional[str]:
        values = query.get("device")
        device = DEFAULT_DEVICE if not values else values[0]
        if len(device) > MAX_DEVICE_LEN or not DEVICE_RE.fullmatch(device):
            return None
        return device

    @staticmethod
    def _parse_after(query: Dict[str, List[str]]) -> Union[int, str]:
        values = query.get("after")
        raw = "0" if not values else values[0]
        if raw == "latest":
            return "latest"
        if not AFTER_RE.fullmatch(raw):
            raise ValueError("invalid after")
        try:
            return int(raw)
        except ValueError:
            raise ValueError("invalid after")

    @staticmethod
    def _parse_wait(query: Dict[str, List[str]]) -> float:
        values = query.get("wait")
        if not values:
            return DEFAULT_WAIT_SECONDS
        raw = values[0]
        try:
            value = float(raw)
        except (TypeError, ValueError):
            raise ValueError("invalid wait")
        if not math.isfinite(value):
            raise ValueError("invalid wait")
        if value < 0.0:
            return 0.0
        if value > MAX_WAIT_SECONDS:
            return MAX_WAIT_SECONDS
        return value

    def _drain_body(self) -> bool:
        transfer_encoding = self.headers.get("Transfer-Encoding")
        if transfer_encoding and transfer_encoding.strip().lower() != "identity":
            return False
        raw_length = self.headers.get("Content-Length")
        if raw_length is None:
            return False
        try:
            length = int(raw_length.strip())
        except (TypeError, ValueError):
            return False
        if length < 0 or length > MAX_BODY_BYTES:
            return False
        if length == 0:
            return True
        try:
            body = self.rfile.read(length)
        except OSError:
            return False
        return len(body) == length

    def _read_json_object(self) -> Optional[Dict[str, Any]]:
        transfer_encoding = self.headers.get("Transfer-Encoding")
        if transfer_encoding and transfer_encoding.strip().lower() != "identity":
            self.close_connection = True
            self._send_json(411, {"ok": False, "error": "length_required"})
            return None
        raw_length = self.headers.get("Content-Length")
        if raw_length is None:
            self.close_connection = True
            self._send_json(411, {"ok": False, "error": "length_required"})
            return None
        try:
            length = int(raw_length.strip())
        except (TypeError, ValueError):
            self.close_connection = True
            self._send_json(400, {"ok": False, "error": "invalid_content_length"})
            return None
        if length < 0:
            self.close_connection = True
            self._send_json(400, {"ok": False, "error": "invalid_content_length"})
            return None
        if length > MAX_BODY_BYTES:
            self.close_connection = True
            self._send_json(413, {"ok": False, "error": "payload_too_large"})
            return None
        try:
            body = self.rfile.read(length)
        except OSError:
            self.close_connection = True
            return None
        if len(body) != length:
            self.close_connection = True
            self._send_json(400, {"ok": False, "error": "incomplete_body"})
            return None
        try:
            text = body.decode("utf-8")
        except UnicodeDecodeError:
            self._send_json(400, {"ok": False, "error": "invalid_json"})
            return None
        try:
            obj = json.loads(text, parse_constant=_reject_json_constant)
        except (ValueError, RecursionError):
            self._send_json(400, {"ok": False, "error": "invalid_json"})
            return None
        if not isinstance(obj, dict):
            self._send_json(400, {"ok": False, "error": "invalid_json_object"})
            return None
        return obj

    # ------------------------------------------------------------------ routing

    def do_GET(self) -> None:
        try:
            self._handle_get()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except Exception as exc:  # pragma: no cover
            log("internal error on GET %s: %r" % (self.path, exc))
            self.close_connection = True
            try:
                self._send_json(500, {"ok": False, "error": "internal_error"})
            except Exception:
                pass

    def _handle_get(self) -> None:
        path, query = self._query(self.path)
        if path == "/health":
            self._send_json(200, {"ok": True, "service": SERVICE_NAME, "version": PROTOCOL_VERSION})
            return
        if path.startswith("/api/"):
            if path in ("/api/client/recv",):
                if not self._require_role("client"):
                    return
                self._handle_recv(query, client_side=True)
                return
            if path in ("/api/host/recv",):
                if not self._require_role("host"):
                    return
                self._handle_recv(query, client_side=False)
                return
            if path in ("/api/client/send", "/api/host/send"):
                role = self._token_role()
                if role is None:
                    self._send_json(401, {"ok": False, "error": "unauthorized"})
                elif role != ("client" if path == "/api/client/send" else "host"):
                    self._send_json(403, {"ok": False, "error": "forbidden_role"})
                else:
                    self._method_not_allowed("POST")
                return
            if not self._require_role("client" if "/client/" in path else "host" if "/host/" in path else "client"):
                return
            self._send_json(404, {"ok": False, "error": "not_found"})
            return
        self._send_json(404, {"ok": False, "error": "not_found"})

    def do_POST(self) -> None:
        try:
            self._handle_post()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except Exception as exc:  # pragma: no cover
            log("internal error on POST %s: %r" % (self.path, exc))
            self.close_connection = True
            try:
                self._send_json(500, {"ok": False, "error": "internal_error"})
            except Exception:
                pass

    def _handle_post(self) -> None:
        path, query = self._query(self.path)
        if not path.startswith("/api/"):
            self._drain_body()
            self.close_connection = True
            if path == "/health":
                self._method_not_allowed("GET")
            else:
                self._send_json(404, {"ok": False, "error": "not_found"})
            return
        if path not in ("/api/client/send", "/api/host/send"):
            self._drain_body()
            self.close_connection = True
            role = self._token_role()
            if role is None:
                self._send_json(401, {"ok": False, "error": "unauthorized"})
                return
            expected = "client" if path.startswith("/api/client/") else "host" if path.startswith("/api/host/") else None
            if expected is not None and role != expected:
                self._send_json(403, {"ok": False, "error": "forbidden_role"})
                return
            if path in ("/api/client/recv", "/api/host/recv"):
                self._method_not_allowed("GET")
            else:
                self._send_json(404, {"ok": False, "error": "not_found"})
            return
        expected_role = "client" if path == "/api/client/send" else "host"
        if not self._require_role(expected_role):
            self._drain_body()
            self.close_connection = True
            return
        device_name = self._device_from_query(query)
        if device_name is None:
            self._drain_body()
            self.close_connection = True
            self._send_json(400, {"ok": False, "error": "invalid_device"})
            return
        payload = self._read_json_object()
        if payload is None:
            return
        device = self.state.get_device(device_name)
        if path == "/api/client/send":
            seq = device.push_to_host(payload)
        else:
            seq = device.push_to_client(payload)
        self._send_json(200, {"ok": True, "seq": seq})

    def _other_method(self) -> None:
        try:
            path, _ = self._query(self.path)
            if path.startswith("/api/"):
                role = self._token_role()
                if role is None:
                    self._drain_body()
                    self.close_connection = True
                    self._send_json(401, {"ok": False, "error": "unauthorized"})
                    return
                expected = "client" if path.startswith("/api/client/") else "host" if path.startswith("/api/host/") else None
                if expected is not None and role != expected:
                    self._drain_body()
                    self.close_connection = True
                    self._send_json(403, {"ok": False, "error": "forbidden_role"})
                    return
            self._drain_body()
            self.close_connection = True
            self._method_not_allowed()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except Exception as exc:  # pragma: no cover
            self.close_connection = True
            log("internal error on %s %s: %r" % (self.command, self.path, exc))

    def do_PUT(self) -> None:
        self._other_method()

    def do_DELETE(self) -> None:
        self._other_method()

    def do_PATCH(self) -> None:
        self._other_method()

    def do_OPTIONS(self) -> None:
        self._other_method()

    def do_HEAD(self) -> None:
        self._other_method()

    # --------------------------------------------------------------- recv logic

    def _handle_recv(self, query: Dict[str, List[str]], client_side: bool) -> None:
        device_name = self._device_from_query(query)
        if device_name is None:
            self._send_json(400, {"ok": False, "error": "invalid_device"})
            return
        try:
            after = self._parse_after(query)
            wait_seconds = self._parse_wait(query)
        except ValueError as exc:
            self._send_json(400, {"ok": False, "error": str(exc)})
            return
        latest = after == "latest"
        if latest:
            wait_seconds = 0.0
        device = self.state.get_device(device_name)
        is_host = not client_side
        if is_host:
            with device.lock:
                device.touch_host_locked()

        if client_side:
            queue = device.to_client
            cond = device.client_cond
        else:
            queue = device.to_host
            cond = device.host_cond

        deadline = time.monotonic() + wait_seconds
        messages: List[Dict[str, Any]] = []
        head = 0
        gap = False
        host_online: Optional[bool] = None

        try:
            while True:
                with device.lock:
                    if is_host:
                        device.touch_host_locked()
                    if client_side:
                        head = device.head_to_client
                        host_online = device.host_online_locked()
                    else:
                        head = device.head_to_host
                    messages, head, gap = queue_snapshot(queue, head, after, latest)
                    if (
                        latest
                        or gap
                        or messages
                        or wait_seconds <= 0.0
                        or self.state.stopping.is_set()
                    ):
                        break
                    remaining = deadline - time.monotonic()
                    if remaining <= 0.0:
                        break
                    cond.wait(timeout=min(remaining, 0.5))
        finally:
            if is_host:
                with device.lock:
                    device.touch_host_locked()

        response: Dict[str, Any] = {
            "ok": True,
            "messages": messages,
            "head": head,
            "gap": gap,
        }
        if client_side:
            response["hostOnline"] = bool(host_online)
        self._send_json(200, response)


# ------------------------------------------------------------------ CLI entry


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="WMobileAgent model relay server (opaque encrypted envelope relay)"
    )
    parser.add_argument("--port", type=int, default=18088, help="TCP port to listen on (default: 18088)")
    parser.add_argument("--bind", default="127.0.0.1", help="address to bind (default: 127.0.0.1)")
    parser.add_argument(
        "--client-token",
        default=None,
        help="phone/client access token (or WMODEL_CLIENT_TOKEN)",
    )
    parser.add_argument(
        "--host-token",
        default=None,
        help="Mac host access token (or WMODEL_HOST_TOKEN)",
    )
    return parser


def main(argv: Optional[List[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    if args.port < 0 or args.port > 65535:
        parser.error("--port must be between 0 and 65535")

    client_token = args.client_token if args.client_token is not None else os.environ.get("WMODEL_CLIENT_TOKEN")
    host_token = args.host_token if args.host_token is not None else os.environ.get("WMODEL_HOST_TOKEN")
    if not client_token:
        parser.error("客户端令牌必填：请使用 --client-token 或设置环境变量 WMODEL_CLIENT_TOKEN")
    if not host_token:
        parser.error("宿主令牌必填：请使用 --host-token 或设置环境变量 WMODEL_HOST_TOKEN")
    if client_token == host_token:
        parser.error("客户端令牌与宿主令牌不能相同")
    for token in (client_token, host_token):
        if "\n" in token or "\r" in token:
            parser.error("tokens must not contain newline characters")

    try:
        server = RelayHTTPServer((args.bind, args.port), client_token=client_token, host_token=host_token)
    except OSError as exc:
        log("failed to bind %s:%s: %s" % (args.bind, args.port, exc))
        return 1

    bound_host, bound_port = server.server_address[:2]
    stop_event = threading.Event()

    def _on_signal(signum: int, _frame: Any) -> None:
        stop_event.set()

    old_int = signal.signal(signal.SIGINT, _on_signal)
    old_term = signal.signal(signal.SIGTERM, _on_signal)

    serve_thread = threading.Thread(
        target=server.serve_forever,
        kwargs={"poll_interval": 0.2},
        name="model-relay-accept-loop",
        daemon=True,
    )
    serve_thread.start()
    log(
        "listening on http://%s:%d (service=%s v%d)"
        % (bound_host, bound_port, SERVICE_NAME, PROTOCOL_VERSION)
    )

    try:
        while not stop_event.wait(0.5):
            if not serve_thread.is_alive():
                break
    finally:
        server.state.wake_all()
        server.shutdown()
        server.server_close()
        serve_thread.join(timeout=5.0)
        signal.signal(signal.SIGINT, old_int)
        signal.signal(signal.SIGTERM, old_term)
        log("stopped")
    return 0


if __name__ == "__main__":
    sys.exit(main())
