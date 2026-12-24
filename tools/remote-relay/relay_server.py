#!/usr/bin/env python3
"""WMobileAgent remote relay server (Python 3 standard library only).

The relay only forwards JSON messages between a desktop client (host) and a
mobile web page (phone) using HTTP long polling.  All agent logic, model
calls, tools and files stay on the desktop side.

API summary (all /api/* endpoints require `Authorization: Bearer <token>`):

  GET  /health
  GET  /                              -> mobile.html
  GET  /api/phone/recv?device=&after=&wait=
  POST /api/phone/send?device=
  GET  /api/host/recv?device=&after=&wait=
  POST /api/host/send?device=

Queues are kept in memory per device (max 300 messages each direction).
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

SERVICE_NAME = "wmobile-relay"
PROTOCOL_VERSION = 1

QUEUE_MAXLEN = 300
MAX_BODY_BYTES = 64 * 1024
HOST_ONLINE_TTL = 45.0
MAX_WAIT_SECONDS = 30.0
DEFAULT_WAIT_SECONDS = 20.0
DEFAULT_DEVICE = "pc"
MAX_DEVICE_LEN = 64

DEVICE_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
AFTER_RE = re.compile(r"^[0-9]+$")

JSON_CONTENT_TYPE = "application/json; charset=utf-8"
HTML_CONTENT_TYPE = "text/html; charset=utf-8"

HTML_SECURITY_HEADERS = {
    "Content-Security-Policy": (
        "default-src 'none'; "
        "style-src 'unsafe-inline'; "
        "script-src 'unsafe-inline'; "
        "connect-src 'self'; "
        "img-src data:; "
        "base-uri 'none'; "
        "form-action 'none'; "
        "frame-ancestors 'none'"
    ),
    "Referrer-Policy": "no-referrer",
}


def log(message: str) -> None:
    """Write a concise, timestamped line to stderr."""
    stamp = time.strftime("%Y-%m-%d %H:%M:%S")
    try:
        sys.stderr.write("[%s] [relay] %s\n" % (stamp, message))
        sys.stderr.flush()
    except Exception:
        # Logging must never take the server down (e.g. closed stderr).
        pass


def _reject_json_constant(value: str) -> Any:
    # Python's json module accepts NaN/Infinity by default; reject them so the
    # relay only ever forwards standard JSON and re-encoded output stays valid.
    raise ValueError("invalid JSON constant: %s" % value)


class DeviceState:
    """In-memory queues and host activity for a single device id."""

    def __init__(self, name: str) -> None:
        self.name = name
        self.lock = threading.Lock()
        # Both conditions share the same lock; to_host wakes host long polls,
        # to_phone wakes phone long polls.
        self.host_cond = threading.Condition(self.lock)
        self.phone_cond = threading.Condition(self.lock)
        self.to_host: Deque[Dict[str, Any]] = deque(maxlen=QUEUE_MAXLEN)
        self.to_phone: Deque[Dict[str, Any]] = deque(maxlen=QUEUE_MAXLEN)
        self.head_to_host = 0
        self.head_to_phone = 0
        self.last_host_seen: Optional[float] = None

    def touch_host_locked(self) -> None:
        self.last_host_seen = time.monotonic()

    def host_online_locked(self) -> bool:
        if self.last_host_seen is None:
            return False
        return (time.monotonic() - self.last_host_seen) <= HOST_ONLINE_TTL

    def push_to_host(self, payload: Dict[str, Any]) -> int:
        """Phone -> desktop. Returns the assigned sequence number."""
        with self.lock:
            self.head_to_host += 1
            seq = self.head_to_host
            self.to_host.append({"seq": seq, "payload": payload})
            self.host_cond.notify_all()
            return seq

    def push_to_phone(self, payload: Dict[str, Any]) -> int:
        """Desktop -> phone. Returns the assigned sequence number."""
        with self.lock:
            self.head_to_phone += 1
            seq = self.head_to_phone
            self.to_phone.append({"seq": seq, "payload": payload})
            # A host send is host activity, so phone long polls immediately see
            # hostOnline=true when they wake up for this message.
            self.touch_host_locked()
            self.phone_cond.notify_all()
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
        """Wake every waiting long poll so shutdown cannot block on handlers."""
        self.stopping.set()
        with self._lock:
            devices = list(self._devices.values())
        for device in devices:
            with device.lock:
                device.host_cond.notify_all()
                device.phone_cond.notify_all()


def queue_snapshot(
    queue: Deque[Dict[str, Any]],
    head: int,
    after: Union[int, str],
    latest: bool,
) -> Tuple[List[Dict[str, Any]], int, bool]:
    """Take a snapshot for a recv request. Caller must hold the device lock.

    Returns (messages, head, gap).
    """
    if latest:
        return [], head, False
    assert isinstance(after, int)
    if after > head:
        # The relay restarted (sequence numbers reset) or the client is ahead.
        return [], head, True
    if after == head:
        return [], head, False
    messages = [entry for entry in queue if entry["seq"] > after]
    if not messages:
        # after < head but nothing is retrievable (defensive; shouldn't happen
        # while the deque holds the newest QUEUE_MAXLEN entries).
        return [], head, True
    first_seq = queue[0]["seq"]
    gap = (after + 1) < first_seq
    return messages, head, gap


class RelayHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    # Do not join long-poll handler threads in server_close(); RelayState.wake_all()
    # makes them exit promptly, and shutdown must never hang on a slow client.
    block_on_close = False

    def __init__(
        self,
        server_address: Tuple[str, int],
        token: str,
        html_path: str,
    ) -> None:
        self.state = RelayState()
        self.token = token
        self.html_path = html_path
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
    server_version = "WMobileRelay/1"
    sys_version = ""
    # Socket read timeout: long polls wait in memory (not on recv), so this
    # only bounds slow/stalled request bodies and keeps handler threads free.
    timeout = 40

    # ------------------------------------------------------------------ utils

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
            # The client went away mid-response; nothing else to do.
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

    def _authorized(self) -> bool:
        header = self.headers.get("Authorization")
        if not header or not header.startswith("Bearer "):
            return False
        candidate = header[len("Bearer "):]
        expected = self.server.token  # type: ignore[attr-defined]
        return hmac.compare_digest(candidate.encode("utf-8"), expected.encode("utf-8"))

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

    def _serve_html(self) -> None:
        html_path = self.server.html_path  # type: ignore[attr-defined]
        try:
            with open(html_path, "rb") as handle:
                body = handle.read()
        except OSError as exc:
            log("cannot read html file %s: %r" % (html_path, exc))
            self._send_json(500, {"ok": False, "error": "html_unavailable"})
            return
        self._send_bytes(200, body, HTML_CONTENT_TYPE, HTML_SECURITY_HEADERS)

    def _drain_body(self) -> bool:
        """Best-effort consume a small request body before an early error reply.

        Reading the body avoids TCP RSTs (which can hide the error response
        from the client) when we reject a POST without processing it.
        Returns True when the body was fully consumed (or there was none).
        """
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
        """Read a JSON object request body (max 64 KiB). Sends errors itself."""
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
            # Do not read the oversized body; close the connection afterwards.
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
        except Exception as exc:  # pragma: no cover - defensive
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
        if path in ("/", "/mobile.html"):
            self._serve_html()
            return
        if path.startswith("/api/"):
            if not self._authorized():
                self._send_json(401, {"ok": False, "error": "unauthorized"})
                return
            if path == "/api/phone/recv":
                self._handle_recv(query, phone_side=True)
                return
            if path == "/api/host/recv":
                self._handle_recv(query, phone_side=False)
                return
            if path in ("/api/phone/send", "/api/host/send"):
                self._method_not_allowed("POST")
                return
            self._send_json(404, {"ok": False, "error": "not_found"})
            return
        self._send_json(404, {"ok": False, "error": "not_found"})

    def do_POST(self) -> None:
        try:
            self._handle_post()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except Exception as exc:  # pragma: no cover - defensive
            log("internal error on POST %s: %r" % (self.path, exc))
            self.close_connection = True
            try:
                self._send_json(500, {"ok": False, "error": "internal_error"})
            except Exception:
                pass

    def _handle_post(self) -> None:
        path, query = self._query(self.path)
        if not path.startswith("/api/"):
            # Consume a small body (if any) before replying so the client can
            # reliably read the error instead of seeing a TCP reset.
            self._drain_body()
            self.close_connection = True
            if path in ("/health", "/", "/mobile.html"):
                self._method_not_allowed("GET")
            else:
                self._send_json(404, {"ok": False, "error": "not_found"})
            return
        if not self._authorized():
            self._drain_body()
            self.close_connection = True
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return
        if path not in ("/api/phone/send", "/api/host/send"):
            self._drain_body()
            self.close_connection = True
            if path in ("/api/phone/recv", "/api/host/recv"):
                self._method_not_allowed("GET")
            else:
                self._send_json(404, {"ok": False, "error": "not_found"})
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
        if path == "/api/phone/send":
            seq = device.push_to_host(payload)
        else:
            seq = device.push_to_phone(payload)
        self._send_json(200, {"ok": True, "seq": seq})

    def _other_method(self) -> None:
        try:
            path, _ = self._query(self.path)
            if path.startswith("/api/") and not self._authorized():
                self._drain_body()
                self.close_connection = True
                self._send_json(401, {"ok": False, "error": "unauthorized"})
                return
            self._drain_body()
            self.close_connection = True
            self._method_not_allowed()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except Exception as exc:  # pragma: no cover - defensive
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

    def _handle_recv(self, query: Dict[str, List[str]], phone_side: bool) -> None:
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
        is_host = not phone_side
        if is_host:
            with device.lock:
                device.touch_host_locked()

        if phone_side:
            queue = device.to_phone
            cond = device.phone_cond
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
                    if phone_side:
                        head = device.head_to_phone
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
                    # Wake early on new messages (notify_all) or shutdown; the
                    # bounded wait also lets us re-check the deadline.
                    cond.wait(timeout=min(remaining, 0.5))
        finally:
            if is_host:
                # Record host activity when the long poll finishes as well, so
                # phone polls right after a timeout still see hostOnline=true.
                with device.lock:
                    device.touch_host_locked()

        response: Dict[str, Any] = {
            "ok": True,
            "messages": messages,
            "head": head,
            "gap": gap,
        }
        if phone_side:
            response["hostOnline"] = bool(host_online)
        self._send_json(200, response)


# ------------------------------------------------------------------ CLI entry


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="WMobileAgent remote relay server (HTTP long polling + mobile web page)"
    )
    parser.add_argument("--port", type=int, default=8787, help="TCP port to listen on (default: 8787)")
    parser.add_argument("--bind", default="0.0.0.0", help="address to bind (default: 0.0.0.0)")
    parser.add_argument(
        "--token",
        default=None,
        help="shared access token (or set WMOBILE_RELAY_TOKEN environment variable)",
    )
    parser.add_argument(
        "--html",
        default=None,
        help="path to mobile.html (default: mobile.html next to this script)",
    )
    return parser


def main(argv: Optional[List[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    if args.port < 0 or args.port > 65535:
        parser.error("--port must be between 0 and 65535")

    token = args.token if args.token is not None else os.environ.get("WMOBILE_RELAY_TOKEN")
    if not token:
        parser.error("访问令牌必填：请使用 --token 或设置环境变量 WMOBILE_RELAY_TOKEN")
    if "\n" in token or "\r" in token:
        parser.error("--token must not contain newline characters")

    script_dir = os.path.dirname(os.path.abspath(__file__))
    html_path = os.path.abspath(args.html) if args.html else os.path.join(script_dir, "mobile.html")
    if not os.path.isfile(html_path):
        log("warning: html file not found: %s" % html_path)

    try:
        server = RelayHTTPServer((args.bind, args.port), token=token, html_path=html_path)
    except OSError as exc:
        log("failed to bind %s:%s: %s" % (args.bind, args.port, exc))
        return 1

    bound_host, bound_port = server.server_address[:2]
    stop_event = threading.Event()

    def _on_signal(signum: int, _frame: Any) -> None:
        # Only set the event here; the main thread performs the actual shutdown
        # so calling server.shutdown() from a signal handler cannot deadlock.
        stop_event.set()

    old_int = signal.signal(signal.SIGINT, _on_signal)
    old_term = signal.signal(signal.SIGTERM, _on_signal)

    serve_thread = threading.Thread(
        target=server.serve_forever,
        kwargs={"poll_interval": 0.2},
        name="relay-accept-loop",
        daemon=True,
    )
    serve_thread.start()
    log(
        "listening on http://%s:%d (service=%s v%d, html=%s)"
        % (bound_host, bound_port, SERVICE_NAME, PROTOCOL_VERSION, html_path)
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
