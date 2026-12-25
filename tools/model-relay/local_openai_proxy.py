#!/usr/bin/env python3
"""WMobileAgent local OpenAI-compatible proxy (single-file Python script).

Starts a loopback-only OpenAI-compatible HTTP server for any harness:

  GET  /v1/models
  POST /v1/chat/completions   (streaming SSE and non-streaming)

The proxy encrypts each request into the WMobileAgent model relay E2E
protocol (wmobile-model-e2e-v1), sends it through the public relay server to
the Mac model host, and decrypts/streams the response back to the harness.

On first start (or when the stored config is missing/reset) it guides the user
for: relay server URL, relay client token, end-to-end key.  It stores the
config with mode 600, generates a local harness API key, and prints the local
provider URL / model list URL / API key to configure in the harness.

Python 3.8+; uses only the standard library by default.  If the optional
`cryptography` package is installed it accelerates AES-GCM; otherwise a pure
Python AES-256-GCM implementation is used.
"""

from __future__ import annotations

import argparse
import base64
import getpass
import hashlib
import hmac
import http.client
import ipaddress
import json
import os
import queue
import re
import secrets
import select
import signal
import socket
import ssl
import sys
import threading
import time
import urllib.parse
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

PROTOCOL = "wmobile-model-e2e-v1"
KEY_PREFIX = PROTOCOL + ":"
KEY_BYTES = 32
NONCE_BYTES = 12
TAG_BYTES = 16
CHUNK_BYTES = 24 * 1024
MAX_REQUEST_BYTES = 8 * 1024 * 1024
MAX_OUTER_FRAME_BYTES = 64 * 1024
DIR_C2H = "c2h"
DIR_H2C = "h2c"
FT_CONTROL = 1
FT_REQ_BODY = 2
FT_RESP_BODY = 3
SALT = PROTOCOL.encode("utf-8")
INFO_C2H = (PROTOCOL + " c2h").encode("utf-8")
INFO_H2C = (PROTOCOL + " h2c").encode("utf-8")
INFO_KID = (PROTOCOL + " key-id").encode("utf-8")

DEFAULT_LOCAL_PORT = 18090
DEFAULT_LOCAL_HOST = "127.0.0.1"
DEFAULT_DEVICE_ID = "pc"
DEFAULT_CONFIG_PATH = Path.home() / ".config" / "wmobile-model-local-proxy" / "config.json"

RID_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
DEVICE_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
BASE64URL_RE = re.compile(r"^[A-Za-z0-9_-]+$")

RESPONSE_IDLE_TIMEOUT = 300.0
RELAY_WAIT_SECONDS = 20
RELAY_GET_TIMEOUT = 35.0
RELAY_POST_TIMEOUT = 15.0
INIT_RETRY_WINDOW = 8.0
POLL_FAILURE_WINDOW = 15.0
HANDSHAKE_WAIT_TIMEOUT = 18.0


# ===========================================================================
# Pure Python AES-256-GCM (no third-party dependency)
# ===========================================================================

def _gf8_mul(a: int, b: int) -> int:
    result = 0
    for _ in range(8):
        if b & 1:
            result ^= a
        high = a & 0x80
        a = (a << 1) & 0xFF
        if high:
            a ^= 0x1B
        b >>= 1
    return result


def _gf8_inv(a: int) -> int:
    if a == 0:
        return 0
    result = 1
    base = a
    exponent = 254
    while exponent:
        if exponent & 1:
            result = _gf8_mul(result, base)
        base = _gf8_mul(base, base)
        exponent >>= 1
    return result


def _rotl8(value: int, shift: int) -> int:
    return ((value << shift) | (value >> (8 - shift))) & 0xFF


def _build_sbox() -> List[int]:
    box: List[int] = []
    for value in range(256):
        inv = _gf8_inv(value)
        box.append(
            inv ^ _rotl8(inv, 1) ^ _rotl8(inv, 2) ^ _rotl8(inv, 3) ^ _rotl8(inv, 4) ^ 0x63
        )
    return box


SBOX = _build_sbox()
XTIME = [((value << 1) ^ (0x1B if value & 0x80 else 0)) & 0xFF for value in range(256)]


def _expand_key_256(key: bytes) -> List[List[int]]:
    if len(key) != 32:
        raise ValueError("AES-256 key must be 32 bytes")
    words = [list(key[i:i + 4]) for i in range(0, 32, 4)]
    rcon = 1
    for i in range(8, 60):
        temp = words[i - 1][:]
        if i % 8 == 0:
            temp = [SBOX[temp[1]] ^ rcon, SBOX[temp[2]], SBOX[temp[3]], SBOX[temp[0]]]
            rcon = XTIME[rcon]
        elif i % 8 == 4:
            temp = [SBOX[b] for b in temp]
        words.append([words[i - 8][j] ^ temp[j] for j in range(4)])
    round_keys: List[List[int]] = []
    for r in range(15):
        rk: List[int] = []
        for word in words[r * 4:(r + 1) * 4]:
            rk.extend(word)
        round_keys.append(rk)
    return round_keys


def _aes_encrypt_block(block: bytes, round_keys: List[List[int]]) -> bytes:
    if len(block) != 16:
        raise ValueError("AES block must be 16 bytes")
    state = [block[i] ^ round_keys[0][i] for i in range(16)]
    for rnd in range(1, 14):
        t = [
            SBOX[state[0]], SBOX[state[5]], SBOX[state[10]], SBOX[state[15]],
            SBOX[state[4]], SBOX[state[9]], SBOX[state[14]], SBOX[state[3]],
            SBOX[state[8]], SBOX[state[13]], SBOX[state[2]], SBOX[state[7]],
            SBOX[state[12]], SBOX[state[1]], SBOX[state[6]], SBOX[state[11]],
        ]
        key = round_keys[rnd]
        state = [0] * 16
        for c in (0, 4, 8, 12):
            a0, a1, a2, a3 = t[c], t[c + 1], t[c + 2], t[c + 3]
            x0, x1, x2, x3 = XTIME[a0], XTIME[a1], XTIME[a2], XTIME[a3]
            state[c] = x0 ^ x1 ^ a1 ^ a2 ^ a3 ^ key[c]
            state[c + 1] = a0 ^ x1 ^ x2 ^ a2 ^ a3 ^ key[c + 1]
            state[c + 2] = a0 ^ a1 ^ x2 ^ x3 ^ a3 ^ key[c + 2]
            state[c + 3] = x0 ^ a0 ^ a1 ^ a2 ^ x3 ^ key[c + 3]
    t = [
        SBOX[state[0]], SBOX[state[5]], SBOX[state[10]], SBOX[state[15]],
        SBOX[state[4]], SBOX[state[9]], SBOX[state[14]], SBOX[state[3]],
        SBOX[state[8]], SBOX[state[13]], SBOX[state[2]], SBOX[state[7]],
        SBOX[state[12]], SBOX[state[1]], SBOX[state[6]], SBOX[state[11]],
    ]
    key = round_keys[14]
    return bytes(t[i] ^ key[i] for i in range(16))


def _build_ghash_table(h: int) -> List[List[int]]:
    contributions: List[int] = []
    v = h
    for _ in range(128):
        contributions.append(v)
        if v & 1:
            v = (v >> 1) ^ 0xE1000000000000000000000000000000
        else:
            v >>= 1
    table: List[List[int]] = []
    for pos in range(16):
        row = [0] * 256
        base = pos * 8
        for byte in range(256):
            z = 0
            for bit in range(8):
                if byte & (0x80 >> bit):
                    z ^= contributions[base + bit]
            row[byte] = z
        table.append(row)
    return table


def _ghash_mul(table: List[List[int]], x: int) -> int:
    z = 0
    for pos in range(16):
        z ^= table[pos][(x >> (120 - 8 * pos)) & 0xFF]
    return z


class PureAESGCM:
    """Minimal pure-Python AES-256-GCM (12-byte nonce only)."""

    def __init__(self, key: bytes) -> None:
        if len(key) != 32:
            raise ValueError("AES-256 key must be 32 bytes")
        self._round_keys = _expand_key_256(key)
        h = int.from_bytes(_aes_encrypt_block(b"\x00" * 16, self._round_keys), "big")
        self._ghash_table = _build_ghash_table(h)

    def _encrypt_block(self, block: bytes) -> bytes:
        return _aes_encrypt_block(block, self._round_keys)

    def _ghash(self, aad: bytes, ciphertext: bytes) -> bytes:
        y = 0
        for data in (aad, ciphertext):
            for off in range(0, len(data), 16):
                block = data[off:off + 16]
                if len(block) < 16:
                    block = block + b"\x00" * (16 - len(block))
                y = _ghash_mul(self._ghash_table, y ^ int.from_bytes(block, "big"))
        lengths = ((len(aad) * 8) << 64) | (len(ciphertext) * 8)
        y = _ghash_mul(self._ghash_table, y ^ lengths)
        return y.to_bytes(16, "big")

    def _gctr(self, nonce: bytes, data: bytes, counter: int = 2) -> bytes:
        out = bytearray()
        for off in range(0, len(data), 16):
            block = data[off:off + 16]
            stream = self._encrypt_block(nonce + (counter & 0xFFFFFFFF).to_bytes(4, "big"))
            counter = (counter + 1) & 0xFFFFFFFF
            out.extend(bytes(a ^ b for a, b in zip(block, stream)))
        return bytes(out)

    def encrypt(self, nonce: bytes, plaintext: bytes, aad: bytes) -> bytes:
        if len(nonce) != 12:
            raise ValueError("GCM nonce must be 12 bytes")
        j0 = nonce + b"\x00\x00\x00\x01"
        ciphertext = self._gctr(nonce, plaintext, 2)
        s = self._ghash(aad, ciphertext)
        tag = bytes(a ^ b for a, b in zip(s, self._encrypt_block(j0)))
        return ciphertext + tag

    def decrypt(self, nonce: bytes, data: bytes, aad: bytes) -> bytes:
        if len(nonce) != 12:
            raise ValueError("GCM nonce must be 12 bytes")
        if len(data) < TAG_BYTES:
            raise ValueError("ciphertext too short")
        ciphertext, tag = data[:-TAG_BYTES], data[-TAG_BYTES:]
        j0 = nonce + b"\x00\x00\x00\x01"
        s = self._ghash(aad, ciphertext)
        expected_tag = bytes(a ^ b for a, b in zip(s, self._encrypt_block(j0)))
        if not hmac.compare_digest(tag, expected_tag):
            raise ValueError("authentication failed")
        return self._gctr(nonce, ciphertext, 2)


try:  # Optional acceleration when the cryptography package is installed.
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM as _CryptoAESGCM  # type: ignore
except Exception:  # pragma: no cover - optional dependency
    _CryptoAESGCM = None


class _CryptoGCMAdapter:
    def __init__(self, key: bytes) -> None:
        self._aes = _CryptoAESGCM(key)  # type: ignore[misc]

    def encrypt(self, nonce: bytes, plaintext: bytes, aad: bytes) -> bytes:
        return self._aes.encrypt(nonce, plaintext, aad)

    def decrypt(self, nonce: bytes, data: bytes, aad: bytes) -> bytes:
        try:
            return self._aes.decrypt(nonce, data, aad)
        except Exception as exc:
            raise ValueError("authentication failed") from exc


def _new_aes_gcm(key: bytes):
    if _CryptoAESGCM is not None:
        return _CryptoGCMAdapter(key)
    return PureAESGCM(key)


# ===========================================================================
# WMobile model relay E2E protocol
# ===========================================================================

class CryptoError(Exception):
    def __init__(self, code: str, message: str, remote_kid: Optional[str] = None) -> None:
        super().__init__(message)
        self.code = code
        self.remote_kid = remote_kid


def base64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def base64url_decode(text: str) -> bytes:
    if not isinstance(text, str) or not text or not BASE64URL_RE.match(text):
        raise ValueError("invalid base64url")
    padded = text + "=" * ((4 - len(text) % 4) % 4)
    try:
        raw = base64.urlsafe_b64decode(padded.encode("ascii"))
    except Exception as exc:
        raise ValueError("invalid base64url") from exc
    if base64url_encode(raw) != text:
        raise ValueError("non-canonical base64url")
    return raw


def normalize_e2e_key(raw: str) -> str:
    trimmed = (raw or "").strip()
    if trimmed.lower().startswith(KEY_PREFIX):
        trimmed = trimmed[len(KEY_PREFIX):].strip()
    return trimmed


def decode_e2e_key(raw: str) -> bytes:
    normalized = normalize_e2e_key(raw)
    if not normalized:
        raise ValueError("端到端密钥不能为空")
    try:
        key = base64url_decode(normalized)
    except ValueError:
        raise ValueError("端到端密钥格式无效：应为 32 字节随机密钥的 Base64URL 文本（43 位）")
    if len(key) != KEY_BYTES:
        raise ValueError("端到端密钥长度无效：应为 32 字节（Base64URL 43 位）")
    return key


def hkdf_extract(salt: bytes, ikm: bytes) -> bytes:
    return hmac.new(salt, ikm, hashlib.sha256).digest()


def hkdf_expand(prk: bytes, info: bytes, length: int) -> bytes:
    output = bytearray()
    previous = b""
    counter = 1
    while len(output) < length:
        previous = hmac.new(prk, previous + info + bytes([counter]), hashlib.sha256).digest()
        output.extend(previous)
        counter += 1
    return bytes(output[:length])


class ModelRelayCrypto:
    def __init__(self, raw_key: str) -> None:
        self.root = decode_e2e_key(raw_key)
        prk = hkdf_extract(SALT, self.root)
        self.c2h_key = hkdf_expand(prk, INFO_C2H, KEY_BYTES)
        self.h2c_key = hkdf_expand(prk, INFO_H2C, KEY_BYTES)
        self.kid = hkdf_expand(prk, INFO_KID, 8).hex()
        self._c2h_gcm = _new_aes_gcm(self.c2h_key)
        self._h2c_gcm = _new_aes_gcm(self.h2c_key)

    @staticmethod
    def build_aad(kid: str, device: str, direction: str, rid: str, seq: int, nonce_b64: str) -> bytes:
        return (
            f"{PROTOCOL}\n"
            f"alg=A256GCM\n"
            f"kid={kid}\n"
            f"device={device}\n"
            f"dir={direction}\n"
            f"rid={rid}\n"
            f"seq={seq}\n"
            f"nonce={nonce_b64}"
        ).encode("utf-8")

    def encrypt_frame(
        self,
        direction: str,
        device: str,
        rid: str,
        seq: int,
        plaintext: bytes,
        nonce: Optional[bytes] = None,
    ) -> Dict[str, Any]:
        if direction not in (DIR_C2H, DIR_H2C):
            raise ValueError("invalid direction")
        use_nonce = nonce if nonce is not None else os.urandom(NONCE_BYTES)
        if len(use_nonce) != NONCE_BYTES:
            raise ValueError("nonce must be 12 bytes")
        nonce_b64 = base64url_encode(use_nonce)
        aad = self.build_aad(self.kid, device, direction, rid, seq, nonce_b64)
        gcm = self._c2h_gcm if direction == DIR_C2H else self._h2c_gcm
        ciphertext = gcm.encrypt(use_nonce, plaintext, aad)
        return {
            "v": 1,
            "kid": self.kid,
            "rid": rid,
            "seq": seq,
            "nonce": nonce_b64,
            "data": base64url_encode(ciphertext),
        }

    def decrypt_frame(
        self,
        direction: str,
        device: str,
        expected_rid: str,
        expected_seq: int,
        frame: Dict[str, Any],
    ) -> bytes:
        if direction not in (DIR_C2H, DIR_H2C):
            raise ValueError("invalid direction")
        if not isinstance(frame, dict):
            raise CryptoError("invalid_frame", "响应帧格式无效")
        version = frame.get("v")
        if not isinstance(version, int) or isinstance(version, bool) or version != 1:
            raise CryptoError("unsupported_version", "端到端加密响应帧版本不受支持")
        kid = frame.get("kid")
        if kid != self.kid:
            raise CryptoError("key_mismatch", f"端到端密钥不匹配（Mac 端指纹：{kid or '未知'}）", kid)
        if frame.get("rid") != expected_rid:
            raise CryptoError("bad_rid", "响应帧请求编号不匹配")
        seq = frame.get("seq")
        if not isinstance(seq, int) or isinstance(seq, bool) or seq != expected_seq:
            raise CryptoError("bad_seq", "响应帧序号不匹配")
        nonce_b64 = frame.get("nonce")
        data_b64 = frame.get("data")
        try:
            nonce = base64url_decode(nonce_b64)
            if len(nonce) != NONCE_BYTES:
                raise ValueError("nonce length")
        except Exception:
            raise CryptoError("invalid_nonce", "端到端加密响应帧 nonce 无效")
        try:
            data = base64url_decode(data_b64)
            if len(data) < TAG_BYTES:
                raise ValueError("short ciphertext")
        except Exception:
            raise CryptoError("invalid_frame", "端到端加密响应帧数据格式无效")
        aad = self.build_aad(self.kid, device, direction, expected_rid, expected_seq, nonce_b64)
        gcm = self._c2h_gcm if direction == DIR_C2H else self._h2c_gcm
        try:
            return gcm.decrypt(nonce, data, aad)
        except Exception:
            raise CryptoError("decrypt_failed", "端到端加密响应密文校验失败")


def make_control_frame(control: Dict[str, Any]) -> bytes:
    payload = json.dumps(control, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
    return bytes([FT_CONTROL]) + payload


def make_body_frame(frame_type: int, data: bytes) -> bytes:
    return bytes([frame_type]) + data


def parse_plaintext_frame(buf: bytes) -> Tuple[str, Any]:
    if not buf:
        raise CryptoError("invalid_frame", "端到端明文帧为空")
    frame_type = buf[0]
    payload = buf[1:]
    if frame_type == FT_CONTROL:
        try:
            obj = json.loads(payload.decode("utf-8"))
            if not isinstance(obj, dict):
                raise ValueError("not object")
            return "control", obj
        except Exception:
            raise CryptoError("invalid_control", "端到端控制帧格式无效")
    return "body", (frame_type, payload)


# ===========================================================================
# Config & interactive onboarding
# ===========================================================================

class ProxyError(Exception):
    pass


class RelayAuthError(ProxyError):
    pass


def _normalize_relay_url(raw: str) -> str:
    value = (raw or "").strip()
    if not value:
        raise ValueError("中继服务器地址不能为空")
    parsed = urllib.parse.urlsplit(value)
    if parsed.scheme not in ("http", "https"):
        raise ValueError("中继服务器地址必须以 https:// 或 http:// 开头")
    if not parsed.hostname:
        raise ValueError("中继服务器地址缺少主机名")
    if parsed.query or parsed.fragment:
        raise ValueError("中继服务器地址不能包含查询参数或片段")
    if parsed.username or parsed.password:
        raise ValueError("中继服务器地址不能包含用户名或密码")
    if parsed.scheme == "http":
        host = parsed.hostname
        allowed = host in ("localhost", "127.0.0.1", "::1")
        if not allowed:
            try:
                ip = ipaddress.ip_address(host)
                allowed = ip.is_loopback or ip.is_private
            except ValueError:
                allowed = False
        if not allowed:
            raise ValueError("公网中继必须使用 HTTPS（仅本机或局域网地址允许 HTTP）")
    trimmed = value.rstrip("/")
    if trimmed.endswith("/v1"):
        trimmed = trimmed[:-3].rstrip("/")
    # Validate normalized result too.
    again = urllib.parse.urlsplit(trimmed)
    if not again.hostname:
        raise ValueError("中继服务器地址无效")
    return trimmed


def _prompt_line(message: str, input_fn: Callable[[str], str]) -> str:
    try:
        return input_fn(message)
    except EOFError:
        raise KeyboardInterrupt


def _prompt_secret(message: str, secret_fn: Callable[[str], str], fallback_input: Callable[[str], str]) -> str:
    try:
        return secret_fn(message)
    except (EOFError, getpass.GetPassWarning):
        return fallback_input(message)


@dataclass
class ProxyConfig:
    config_path: Path
    relay_url: str
    client_token: str
    e2e_key: str
    device_id: str
    local_api_key: str
    local_host: str
    local_port: int
    config_created: bool = False


def default_config_path() -> Path:
    return DEFAULT_CONFIG_PATH


def _read_config_file(path: Path) -> Dict[str, Any]:
    if not path.exists():
        return {}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        if isinstance(data, dict):
            return data
    except Exception:
        pass
    return {}


def _write_config_file(path: Path, data: Dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(path.parent, 0o700)
    except OSError:
        pass
    tmp = path.with_name(path.name + ".tmp-" + secrets.token_hex(4))
    flags = os.O_WRONLY | os.O_CREAT | os.O_TRUNC
    fd = os.open(str(tmp), flags, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            json.dump(data, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
            handle.flush()
            try:
                os.fsync(handle.fileno())
            except OSError:
                pass
    except Exception:
        try:
            tmp.unlink()
        except OSError:
            pass
        raise
    os.replace(str(tmp), str(path))
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


def generate_local_api_key() -> str:
    return "sk-wmobile-local-" + secrets.token_hex(24)


def validate_device_id(device: str) -> str:
    value = (device or "").strip()
    if not value or not DEVICE_RE.match(value):
        raise ValueError("设备 ID 格式无效：仅支持字母、数字、点、下划线、连字符，长度 1-64")
    return value


def load_or_init_config(
    config_path: Path,
    *,
    reset: bool = False,
    host_override: Optional[str] = None,
    port_override: Optional[int] = None,
    device_override: Optional[str] = None,
    input_fn: Callable[[str], str] = input,
    secret_fn: Callable[[str], str] = getpass.getpass,
    print_fn: Callable[..., None] = print,
) -> ProxyConfig:
    path = Path(config_path).expanduser()
    if reset and path.exists():
        try:
            path.unlink()
        except OSError:
            pass
    exists_before = path.exists()
    data = _read_config_file(path)
    changed = not exists_before or not bool(data)
    prompted = False

    relay_value = str(data.get("relay_url") or "").strip()
    relay_valid = False
    if relay_value:
        try:
            relay_value = _normalize_relay_url(relay_value)
            relay_valid = True
        except ValueError:
            relay_valid = False
    if not relay_valid:
        print_fn("首次使用需要配置 WMobileAgent 本地模型中转。")
        while True:
            raw = _prompt_line("1/3 中继服务器地址（例如 https://43.139.27.70:18789）: ", input_fn)
            try:
                relay_value = _normalize_relay_url(raw)
                break
            except ValueError as exc:
                print_fn(f"地址无效：{exc}")
        changed = True
        prompted = True

    client_token = str(data.get("client_token") or "").strip()
    if not client_token or "\n" in client_token or "\r" in client_token:
        while True:
            raw = _prompt_secret(
                "2/3 中继客户端令牌（输入不回显）: ",
                secret_fn,
                input_fn,
            ).strip()
            if raw and "\n" not in raw and "\r" not in raw:
                client_token = raw
                break
            print_fn("中继客户端令牌不能为空。")
        changed = True
        prompted = True

    e2e_key = normalize_e2e_key(str(data.get("e2e_key") or ""))
    e2e_valid = False
    if e2e_key:
        try:
            decode_e2e_key(e2e_key)
            e2e_valid = True
        except ValueError:
            e2e_valid = False
    if not e2e_valid:
        while True:
            raw = _prompt_secret(
                "3/3 端到端密钥（32 字节 Base64URL，输入不回显）: ",
                secret_fn,
                input_fn,
            )
            candidate = normalize_e2e_key(raw)
            try:
                decode_e2e_key(candidate)
                e2e_key = candidate
                break
            except ValueError as exc:
                print_fn(f"端到端密钥无效：{exc}")
        changed = True
        prompted = True

    try:
        device_id = validate_device_id(device_override or str(data.get("device_id") or DEFAULT_DEVICE_ID))
    except ValueError:
        device_id = DEFAULT_DEVICE_ID
    if device_override or str(data.get("device_id") or "") != device_id:
        changed = True

    local_api_key = str(data.get("local_api_key") or "").strip()
    if not local_api_key or "\n" in local_api_key or "\r" in local_api_key:
        local_api_key = generate_local_api_key()
        changed = True

    local_host = (host_override or str(data.get("local_host") or DEFAULT_LOCAL_HOST)).strip() or DEFAULT_LOCAL_HOST
    try:
        saved_port = int(data.get("local_port") or DEFAULT_LOCAL_PORT)
        if not (1 <= saved_port <= 65535):
            saved_port = DEFAULT_LOCAL_PORT
    except Exception:
        saved_port = DEFAULT_LOCAL_PORT
    local_port = saved_port if port_override is None else int(port_override)
    if not (0 <= local_port <= 65535):
        raise ValueError("本地端口必须在 0-65535 之间")
    if port_override is None and str(data.get("local_port") or "") != str(saved_port):
        changed = True

    effective = ProxyConfig(
        config_path=path,
        relay_url=relay_value,
        client_token=client_token,
        e2e_key=e2e_key,
        device_id=device_id,
        local_api_key=local_api_key,
        local_host=local_host,
        local_port=local_port,
        config_created=prompted,
    )
    if changed or exists_before is False:
        stored = {
            "relay_url": effective.relay_url,
            "client_token": effective.client_token,
            "e2e_key": effective.e2e_key,
            "device_id": effective.device_id,
            "local_api_key": effective.local_api_key,
            "local_host": effective.local_host,
            "local_port": saved_port,
        }
        _write_config_file(path, stored)
    else:
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass
    return effective


# ===========================================================================
# Relay transport (long-poll client with one shared receiver thread)
# ===========================================================================

@dataclass
class RelayHead:
    status: int
    headers: Dict[str, str]


class RelayRequest:
    def __init__(self, rid: str, crypto: ModelRelayCrypto, device_id: str) -> None:
        self.rid = rid
        self.crypto = crypto
        self.device_id = device_id
        self.lock = threading.Lock()
        self.out_seq = 0
        self.in_expected = 1
        self.frames_sent = 0
        self.terminal = False
        self.error_message: Optional[str] = None
        self.cancel_sent = False
        self.response_seen = False
        self.events: "queue.Queue[Tuple[str, Any]]" = queue.Queue()

    def next_out_seq(self) -> int:
        with self.lock:
            self.out_seq += 1
            return self.out_seq

    def mark_frame_sent(self) -> None:
        with self.lock:
            self.frames_sent += 1

    def emit(self, event: Tuple[str, Any]) -> bool:
        with self.lock:
            if self.terminal:
                return False
            self.events.put(event)
            return True

    def emit_terminal(self, kind: str, payload: Any, error_message: Optional[str] = None) -> bool:
        with self.lock:
            if self.terminal:
                return False
            self.terminal = True
            self.cancel_sent = True
            if error_message is not None:
                self.error_message = error_message
            if kind == "error":
                self.events.put(("error", payload))
            elif kind == "end":
                self.events.put(("end", None))
            else:
                self.events.put((kind, payload))
            return True

    def mark_local_failure(self, message: Optional[str] = None) -> bool:
        """Mark terminal from local side; return True if a cancel frame should be sent."""
        with self.lock:
            if self.terminal:
                return False
            self.terminal = True
            if message is not None:
                self.error_message = message
            should_cancel = self.frames_sent > 0 and not self.cancel_sent
            self.cancel_sent = True
            return should_cancel

    def mark_released(self) -> None:
        with self.lock:
            if not self.terminal:
                self.terminal = True
            self.cancel_sent = True


class RelayExchange:
    def __init__(self, connection: "RelayConnection", request: RelayRequest) -> None:
        self.connection = connection
        self.request = request

    def poll_event(self, timeout: float) -> Optional[Tuple[str, Any]]:
        try:
            return self.request.events.get(timeout=max(0.0, timeout))
        except queue.Empty:
            return None

    def await_head(self, timeout: float = RESPONSE_IDLE_TIMEOUT) -> RelayHead:
        deadline = time.monotonic() + timeout
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                self._timeout()
                raise ProxyError("等待电脑端模型响应超时，请重试")
            event = self.poll_event(min(0.25, remaining))
            if event is None:
                continue
            kind, payload = event
            if kind == "head":
                return payload
            if kind == "body":
                self.cancel()
                raise ProxyError("端到端响应协议错误：响应数据出现在状态码之前")
            if kind == "end":
                self.cancel()
                raise ProxyError("端到端响应协议错误：响应在状态码之前结束")
            if kind == "error":
                raise ProxyError(str(payload))

    def read_body_chunk(self, timeout: float = RESPONSE_IDLE_TIMEOUT) -> Optional[bytes]:
        deadline = time.monotonic() + timeout
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                self._timeout()
                raise ProxyError("等待电脑端模型响应超时，请重试")
            event = self.poll_event(min(0.25, remaining))
            if event is None:
                continue
            kind, payload = event
            if kind == "body":
                return payload
            if kind == "end":
                return None
            if kind == "error":
                raise ProxyError(str(payload))
            if kind == "head":
                continue

    def collect_body(self, timeout: float = RESPONSE_IDLE_TIMEOUT) -> bytes:
        chunks: List[bytes] = []
        while True:
            chunk = self.read_body_chunk(timeout=timeout)
            if chunk is None:
                break
            chunks.append(chunk)
        return b"".join(chunks)

    def cancel(self) -> None:
        should_cancel = self.request.mark_local_failure()
        self.connection.remove_active(self.request)
        if should_cancel:
            self.connection.send_cancel_async(self.request)

    def release(self) -> None:
        self.request.mark_released()
        self.connection.remove_active(self.request)

    def _timeout(self) -> None:
        should_cancel = self.request.mark_local_failure("等待电脑端模型响应超时，请重试")
        self.connection.remove_active(self.request)
        if should_cancel:
            self.connection.send_cancel_async(self.request)


class RelayConnection:
    def __init__(self, config: ProxyConfig, crypto: ModelRelayCrypto) -> None:
        self.relay_url = config.relay_url
        self.device_id = config.device_id
        self.token = config.client_token
        self.crypto = crypto
        parsed = urllib.parse.urlsplit(self.relay_url)
        self.scheme = parsed.scheme
        self.host = parsed.hostname or ""
        self.port = parsed.port or (443 if self.scheme == "https" else 80)
        self.path_prefix = parsed.path.rstrip("/")
        self.ssl_context = ssl.create_default_context() if self.scheme == "https" else None
        self.device_query = urllib.parse.quote(self.device_id, safe="")
        self.cond = threading.Condition()
        self.requests: Dict[str, RelayRequest] = {}
        self.thread: Optional[threading.Thread] = None
        self.initialized = False
        self.cursor: Optional[int] = None
        self.host_online: Optional[bool] = None
        self.stopping = False
        self._auth_dead = False
        self._auth_message: Optional[str] = None

    # ------------------------------------------------------------- HTTP helpers

    def _request(
        self,
        method: str,
        path_query: str,
        *,
        body_obj: Optional[Dict[str, Any]] = None,
        timeout: float = RELAY_POST_TIMEOUT,
    ) -> Tuple[int, Dict[str, Any], bytes]:
        if self.scheme == "https":
            conn: Any = http.client.HTTPSConnection(
                self.host, self.port, timeout=timeout, context=self.ssl_context
            )
        else:
            conn = http.client.HTTPConnection(self.host, self.port, timeout=timeout)
        body: Optional[bytes] = None
        headers = {
            "Authorization": "Bearer " + self.token,
            "Accept": "application/json",
            "Connection": "close",
        }
        if body_obj is not None:
            body = json.dumps(body_obj, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
            headers["Content-Length"] = str(len(body))
        try:
            conn.request(method, self.path_prefix + path_query, body=body, headers=headers)
            response = conn.getresponse()
            raw = response.read()
            status = response.status
        finally:
            try:
                conn.close()
            except Exception:
                pass
        parsed: Dict[str, Any] = {}
        if raw:
            try:
                obj = json.loads(raw.decode("utf-8"))
                if isinstance(obj, dict):
                    parsed = obj
            except Exception:
                parsed = {}
        return status, parsed, raw

    def _relay_get(self, path_query: str, timeout: float = RELAY_GET_TIMEOUT) -> Dict[str, Any]:
        status, obj, raw = self._request("GET", path_query, timeout=timeout)
        if status in (401, 403):
            msg = f"模型中继令牌无效或无权限（HTTP {status}）"
            self._auth_dead = True
            self._auth_message = msg
            raise RelayAuthError(msg)
        if status != 200:
            raise ProxyError(f"模型中继返回 HTTP {status}")
        if obj.get("ok") is not True:
            raise ProxyError("模型中继返回错误响应")
        return obj

    def _post_frame(self, frame: Dict[str, Any]) -> None:
        frame_json = json.dumps(frame, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
        raw = frame_json.encode("utf-8")
        if len(raw) > MAX_OUTER_FRAME_BYTES:
            raise ProxyError("加密请求帧超过大小限制")
        status, obj, _ = self._request(
            "POST",
            f"/api/client/send?device={self.device_query}",
            body_obj=frame,
            timeout=RELAY_POST_TIMEOUT,
        )
        if status in (401, 403):
            msg = f"模型中继令牌无效或无权限（HTTP {status}）"
            self._auth_dead = True
            self._auth_message = msg
            raise RelayAuthError(msg)
        if status != 200:
            raise ProxyError(f"发送加密请求失败：中继返回 HTTP {status}")
        if obj.get("ok") is not True:
            raise ProxyError("发送加密请求失败：中继返回错误响应")

    def _post_frame_retry(self, frame: Dict[str, Any], attempts: int = 3) -> None:
        last_error: Optional[Exception] = None
        for attempt in range(attempts):
            try:
                self._post_frame(frame)
                return
            except RelayAuthError:
                raise
            except Exception as exc:
                last_error = exc
                if attempt < attempts - 1:
                    time.sleep(0.15 * (attempt + 1))
        raise ProxyError(f"发送加密请求失败：{last_error}")

    # ------------------------------------------------------------- lifecycle

    def open(self, method: str, path: str, body: Optional[bytes] = None) -> RelayExchange:
        upper = method.upper()
        if (upper == "GET" and path == "/models") or (upper == "POST" and path == "/chat/completions"):
            pass
        else:
            raise ProxyError(f"不支持的模型中转接口：{upper} {path}")
        if upper == "POST":
            if not body:
                raise ProxyError("请求体为空")
            if len(body) > MAX_REQUEST_BYTES:
                raise ProxyError("请求体超过 8 MiB 大小限制")
        else:
            body = None
        if self._auth_dead:
            raise RelayAuthError(self._auth_message or "模型中继令牌无效")
        rid = secrets.token_hex(16)
        request = RelayRequest(rid, self.crypto, self.device_id)
        deadline = time.monotonic() + HANDSHAKE_WAIT_TIMEOUT
        with self.cond:
            request_lock_error = None
            self.requests[rid] = request
            if self.thread is None or not self.thread.is_alive():
                self.initialized = False
                self.cursor = None
                t = threading.Thread(
                    target=self._receiver_loop,
                    name="wmobile-local-relay-receiver",
                    daemon=True,
                )
                self.thread = t
                t.start()
            while not self.initialized and not request.terminal:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                self.cond.wait(timeout=min(0.5, remaining))
        if request.terminal:
            self._remove_request(rid)
            raise ProxyError(request.error_message or "模型中转请求失败")
        if not self.initialized:
            should_cancel = request.mark_local_failure("连接模型中继服务器超时")
            self._remove_request(rid)
            if should_cancel:
                self.send_cancel_async(request)
            raise ProxyError("连接模型中继服务器超时，请检查中继地址和网络")
        request_lock_error = request_lock_error  # noqa: F841 (silence linters)
        try:
            self._send_request_frames(request, upper, path, body)
        except Exception as exc:
            should_cancel = request.mark_local_failure(str(exc))
            self._remove_request(rid)
            if should_cancel:
                self.send_cancel_async(request)
            if isinstance(exc, ProxyError):
                raise
            raise ProxyError(f"发送加密请求失败：{exc}") from exc
        if request.terminal:
            self._remove_request(rid)
            raise ProxyError(request.error_message or "模型请求已中止")
        return RelayExchange(self, request)

    def _send_request_frames(
        self,
        request: RelayRequest,
        method: str,
        path: str,
        body: Optional[bytes],
    ) -> None:
        header_obj = {"content-type": "application/json"}
        control = {"type": "request", "method": method, "path": path, "headers": header_obj}
        self._send_plaintext(request, make_control_frame(control))
        if body is not None:
            offset = 0
            while offset < len(body):
                if request.terminal:
                    raise ProxyError(request.error_message or "模型请求已中止")
                end = min(len(body), offset + CHUNK_BYTES)
                self._send_plaintext(
                    request,
                    make_body_frame(FT_REQ_BODY, body[offset:end]),
                )
                offset = end
        if request.terminal:
            raise ProxyError(request.error_message or "模型请求已中止")
        self._send_plaintext(request, make_control_frame({"type": "end"}))

    def _send_plaintext(self, request: RelayRequest, plaintext: bytes) -> None:
        if request.terminal:
            raise ProxyError(request.error_message or "模型请求已中止")
        seq = request.next_out_seq()
        frame = self.crypto.encrypt_frame(
            DIR_C2H,
            self.device_id,
            request.rid,
            seq,
            plaintext,
        )
        self._post_frame_retry(frame, attempts=3)
        request.mark_frame_sent()

    def send_cancel_async(self, request: RelayRequest) -> None:
        plaintext = make_control_frame({"type": "cancel"})

        def worker() -> None:
            try:
                seq = request.next_out_seq()
                frame = self.crypto.encrypt_frame(
                    DIR_C2H,
                    self.device_id,
                    request.rid,
                    seq,
                    plaintext,
                )
                self._post_frame(frame)
            except Exception:
                pass

        threading.Thread(target=worker, name="wmobile-local-relay-cancel", daemon=True).start()

    def remove_active(self, request: RelayRequest) -> None:
        self._remove_request(request.rid)

    def _remove_request(self, rid: str) -> None:
        with self.cond:
            self.requests.pop(rid, None)
            self.cond.notify_all()

    def _fail_all_locked(self, message: str) -> None:
        items = list(self.requests.values())
        self.requests.clear()
        for req in items:
            req.emit_terminal("error", message, error_message=message)
        self.cond.notify_all()

    # ------------------------------------------------------------- receiver

    def _receiver_loop(self) -> None:
        init_failure_since: Optional[float] = None
        poll_failure_since: Optional[float] = None
        poll_attempts = 0
        try:
            while True:
                with self.cond:
                    if self.stopping:
                        self._reset_receiver_locked()
                        return
                    if not self.requests:
                        self._reset_receiver_locked()
                        return
                    initialized = self.initialized
                    cursor = self.cursor if self.cursor is not None else 0
                if not initialized:
                    try:
                        data = self._relay_get(
                            f"/api/client/recv?device={self.device_query}&after=latest&wait=0",
                            timeout=RELAY_GET_TIMEOUT,
                        )
                        init_failure_since = None
                        online = data.get("hostOnline")
                        head = data.get("head", 0)
                        if not isinstance(head, int) or isinstance(head, bool):
                            head = 0
                        if online is False:
                            with self.cond:
                                self.host_online = False
                                self._fail_all_locked("电脑端模型宿主未连接，请确认 Mac 端模型宿主已启动")
                                self.initialized = False
                                self.cursor = None
                            continue
                        with self.cond:
                            self.host_online = online if isinstance(online, bool) else None
                            self.cursor = head
                            self.initialized = True
                            self.cond.notify_all()
                        continue
                    except RelayAuthError as exc:
                        with self.cond:
                            self._fail_all_locked(str(exc))
                            self.initialized = False
                            self.cursor = None
                        continue
                    except Exception as exc:
                        now = time.monotonic()
                        if init_failure_since is None:
                            init_failure_since = now
                        if now - init_failure_since >= INIT_RETRY_WINDOW:
                            with self.cond:
                                self._fail_all_locked(f"无法连接模型中继服务器：{exc}")
                                self.initialized = False
                                self.cursor = None
                            init_failure_since = None
                            continue
                        time.sleep(0.3)
                        continue

                try:
                    data = self._relay_get(
                        f"/api/client/recv?device={self.device_query}&after={cursor}&wait={RELAY_WAIT_SECONDS}",
                        timeout=RELAY_GET_TIMEOUT,
                    )
                    poll_failure_since = None
                    poll_attempts = 0
                except RelayAuthError as exc:
                    with self.cond:
                        self._fail_all_locked(str(exc))
                        self.initialized = False
                        self.cursor = None
                    continue
                except Exception as exc:
                    now = time.monotonic()
                    if poll_failure_since is None:
                        poll_failure_since = now
                    if now - poll_failure_since >= POLL_FAILURE_WINDOW:
                        with self.cond:
                            self._fail_all_locked(f"与模型中继服务器的连接已中断：{exc}")
                            self.initialized = False
                            self.cursor = None
                        poll_failure_since = None
                        poll_attempts = 0
                        continue
                    poll_attempts += 1
                    time.sleep(min(1.5, 0.3 * poll_attempts))
                    continue

                online = data.get("hostOnline")
                head = data.get("head")
                if isinstance(head, int) and not isinstance(head, bool):
                    with self.cond:
                        self.cursor = head
                if online is False:
                    with self.cond:
                        self.host_online = False
                        self._fail_all_locked("电脑端模型宿主未连接，请确认 Mac 端模型宿主已启动")
                        self.initialized = False
                        self.cursor = None
                        self.cond.notify_all()
                    continue
                if data.get("gap") is True:
                    with self.cond:
                        self._fail_all_locked("模型中继消息队列出现缺口，请重试")
                        self.initialized = False
                        self.cursor = None
                        self.cond.notify_all()
                    continue
                messages = data.get("messages")
                if isinstance(messages, list):
                    for msg in messages:
                        if self.stopping:
                            break
                        if isinstance(msg, dict):
                            payload = msg.get("payload")
                            if isinstance(payload, dict):
                                try:
                                    self._handle_incoming(payload)
                                except Exception as exc:
                                    self._log_debug(f"incoming frame error: {exc}")
                with self.cond:
                    if isinstance(head, int) and not isinstance(head, bool):
                        self.cursor = head
        finally:
            with self.cond:
                self._reset_receiver_locked()

    def _reset_receiver_locked(self) -> None:
        self.initialized = False
        self.cursor = None
        if self.thread is threading.current_thread():
            self.thread = None
        self.cond.notify_all()

    def _lookup_request(self, rid: str) -> Optional[RelayRequest]:
        with self.cond:
            return self.requests.get(rid)

    def _finish_request(self, request: RelayRequest, kind: str, payload: Any, error_message: Optional[str] = None) -> None:
        request.emit_terminal(kind, payload, error_message=error_message)
        self._remove_request(request.rid)

    def _handle_incoming(self, payload: Dict[str, Any]) -> None:
        control = payload.get("control")
        if control is not None:
            if control == "key_mismatch":
                rid = payload.get("rid")
                if isinstance(rid, str):
                    request = self._lookup_request(rid)
                    if request is not None:
                        host_kid = payload.get("kid") or "未知"
                        msg = f"端到端密钥不匹配（Mac 端指纹：{host_kid}）"
                        self._finish_request(request, "error", msg, error_message=msg)
            return
        rid = payload.get("rid")
        if not isinstance(rid, str):
            return
        request = self._lookup_request(rid)
        if request is None:
            return
        raw_size = len(json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))
        if raw_size > MAX_OUTER_FRAME_BYTES:
            self._finish_request(request, "error", "电脑端响应密文帧超过大小限制")
            return
        version = payload.get("v")
        if version != 1 or isinstance(version, bool):
            self._finish_request(request, "error", "端到端加密响应帧版本不受支持")
            return
        frame_kid = payload.get("kid")
        if frame_kid != self.crypto.kid:
            msg = f"端到端密钥不匹配（Mac 端指纹：{frame_kid or '未知'}）"
            self._finish_request(request, "error", msg, error_message=msg)
            return
        seq = payload.get("seq")
        if not isinstance(seq, int) or isinstance(seq, bool):
            self._finish_request(request, "error", "端到端响应帧序号无效")
            return
        with request.lock:
            if request.terminal:
                return
            expected = request.in_expected
        if seq < expected:
            return
        if seq > expected:
            self._finish_request(
                request,
                "error",
                f"端到端响应帧序号不连续（期望 {expected}，收到 {seq}）",
            )
            return
        try:
            plaintext = self.crypto.decrypt_frame(
                DIR_H2C,
                self.device_id,
                rid,
                expected,
                payload,
            )
        except CryptoError as exc:
            self._finish_request(request, "error", str(exc), error_message=str(exc))
            return
        with request.lock:
            if request.terminal:
                return
            request.in_expected = expected + 1
        try:
            kind, value = parse_plaintext_frame(plaintext)
        except CryptoError as exc:
            self._finish_request(request, "error", str(exc), error_message=str(exc))
            return
        if kind == "control":
            control_obj = value
            ctype = control_obj.get("type")
            if ctype == "response":
                status = control_obj.get("status")
                if not isinstance(status, int) or isinstance(status, bool):
                    self._finish_request(request, "error", "电脑端响应缺少 HTTP 状态码")
                    return
                with request.lock:
                    already_seen = request.response_seen
                    if not already_seen:
                        request.response_seen = True
                if already_seen:
                    self._finish_request(request, "error", "收到重复的响应头控制帧")
                    return
                headers_obj = control_obj.get("headers")
                headers: Dict[str, str] = {}
                if isinstance(headers_obj, dict):
                    for k, v in headers_obj.items():
                        if isinstance(k, str) and isinstance(v, str):
                            headers[k.lower()] = v
                if not request.emit(("head", RelayHead(status=status, headers=headers))):
                    self._remove_request(rid)
                return
            if ctype == "end":
                self._finish_request(request, "end", None)
                return
            if ctype == "error":
                code = control_obj.get("code") or ""
                message = control_obj.get("message") or ""
                detail = message if isinstance(message, str) and message else str(code or "未知错误")
                msg = f"电脑端模型宿主返回错误：{detail}"
                self._finish_request(request, "error", msg, error_message=msg)
                return
            self._finish_request(request, "error", f"电脑端返回了未知的响应控制帧：{ctype or 'unknown'}")
            return
        frame_type, body = value
        if frame_type != FT_RESP_BODY:
            self._finish_request(request, "error", "端到端响应帧类型不受支持")
            return
        if not request.emit(("body", body)):
            self._remove_request(rid)

    def _log_debug(self, message: str) -> None:
        try:
            sys.stderr.write(f"[local-proxy] {message}\n")
            sys.stderr.flush()
        except Exception:
            pass

    def stop(self) -> None:
        with self.cond:
            self.stopping = True
            items = list(self.requests.values())
            self.requests.clear()
            for req in items:
                req.emit_terminal("error", "本地代理正在关闭", error_message="本地代理正在关闭")
            self.cond.notify_all()
            t = self.thread
        if t is not None and t is not threading.current_thread():
            t.join(timeout=1.0)


# ===========================================================================
# Local OpenAI-compatible HTTP server
# ===========================================================================

def _openai_error_body(message: str, error_type: str = "proxy_error", code: Any = None) -> bytes:
    obj = {
        "error": {
            "message": message,
            "type": error_type,
            "param": None,
            "code": code,
        }
    }
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def _is_client_disconnect_error(exc: BaseException) -> bool:
    if isinstance(exc, (ConnectionError, TimeoutError)):
        return True
    if isinstance(exc, OSError):
        winerror = getattr(exc, "winerror", None)
        if winerror in (10053, 10054, 10058, 10060):
            return True
        if getattr(exc, "errno", None) in (32, 54, 60, 104):
            return True
    return False


class ProxyHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(
        self,
        server_address: Tuple[str, int],
        config: ProxyConfig,
        relay: Optional[RelayConnection],
    ) -> None:
        self.config = config
        self.relay = relay
        super().__init__(server_address, ProxyHandler)

    def handle_error(self, request: Any, client_address: Any) -> None:
        exc = sys.exc_info()[1]
        if exc is not None and _is_client_disconnect_error(exc):
            # Harnesses frequently open a TCP probe connection and reset it
            # before sending a request line.  On Windows this surfaces as
            # ConnectionResetError [WinError 10054]; ignore it quietly.
            return
        super().handle_error(request, client_address)


class ProxyHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "WMobileLocalProxy/1.0"
    sys_version = ""

    @property
    def cfg(self) -> ProxyConfig:
        return self.server.config  # type: ignore[attr-defined]

    @property
    def relay(self) -> RelayConnection:
        return self.server.relay  # type: ignore[attr-defined]

    def log_message(self, fmt: str, *args: Any) -> None:
        # Keep stdout/stderr clean; never log request bodies or credentials.
        return

    def handle(self) -> None:
        try:
            super().handle()
        except Exception as exc:
            if _is_client_disconnect_error(exc):
                self.close_connection = True
                return
            raise

    def _send_json_bytes(self, status: int, body: bytes, *, close: bool = False) -> None:
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            if close:
                self.close_connection = True
                self.send_header("Connection", "close")
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            self.close_connection = True

    def _send_error_json(
        self,
        status: int,
        message: str,
        *,
        error_type: str = "proxy_error",
        code: Any = None,
        close: bool = False,
    ) -> None:
        self._send_json_bytes(status, _openai_error_body(message, error_type, code), close=close)

    def _client_disconnected(self) -> bool:
        sock = getattr(self, "connection", None)
        if sock is None:
            return False
        try:
            readable, _, _ = select.select([sock], [], [], 0)
            if not readable:
                return False
            data = sock.recv(1, socket.MSG_PEEK)
            return data == b""
        except (BlockingIOError, InterruptedError):
            return False
        except OSError:
            return True

    def _authorized(self) -> bool:
        header = self.headers.get("Authorization") or ""
        token = ""
        if header.lower().startswith("bearer "):
            token = header[7:].strip()
        if not token:
            token = (self.headers.get("X-API-Key") or "").strip()
        expected = self.cfg.local_api_key
        if not token or not expected:
            return False
        return hmac.compare_digest(token.encode("utf-8"), expected.encode("utf-8"))

    def _path_only(self) -> str:
        return urllib.parse.urlsplit(self.path).path.rstrip("/") or "/"

    def _read_body(self) -> bytes:
        transfer_encoding = (self.headers.get("Transfer-Encoding") or "").lower()
        if "chunked" in transfer_encoding:
            chunks: List[bytes] = []
            total = 0
            while True:
                line = self.rfile.readline(128)
                if not line:
                    raise ConnectionError("incomplete chunked body")
                size_text = line.split(b";", 1)[0].strip()
                try:
                    size = int(size_text, 16)
                except ValueError:
                    raise ValueError("invalid chunked encoding")
                if size == 0:
                    while True:
                        trailer = self.rfile.readline(4096)
                        if trailer in (b"\r\n", b"\n", b""):
                            break
                    break
                total += size
                if total > MAX_REQUEST_BYTES:
                    raise OverflowError("payload too large")
                data = self.rfile.read(size)
                if len(data) != size:
                    raise ConnectionError("incomplete chunk")
                chunks.append(data)
                crlf = self.rfile.read(2)
                if len(crlf) != 2:
                    raise ConnectionError("incomplete chunk terminator")
            return b"".join(chunks)
        raw_length = self.headers.get("Content-Length")
        if raw_length is None:
            return b""
        try:
            length = int(raw_length.strip())
        except ValueError:
            raise ValueError("invalid Content-Length")
        if length < 0:
            raise ValueError("invalid Content-Length")
        if length > MAX_REQUEST_BYTES:
            raise OverflowError("payload too large")
        data = self.rfile.read(length)
        if len(data) != length:
            raise ConnectionError("incomplete request body")
        return data

    def do_GET(self) -> None:
        self._headers_sent = False
        path = self._path_only()
        if path in ("/health", "/healthz"):
            body = json.dumps(
                {"ok": True, "service": "wmobile-local-openai-proxy", "version": 1},
                separators=(",", ":"),
            ).encode("ascii")
            self._send_json_bytes(200, body)
            return
        if path in ("/v1/models", "/models"):
            if not self._authorized():
                self._send_error_json(401, "Incorrect API key provided", error_type="invalid_request_error", code="invalid_api_key")
                return
            self._handle_models()
            return
        if path in ("/v1/chat/completions", "/chat/completions", "/v1/models/"):
            self._send_error_json(405, "Method not allowed", close=True)
            return
        self._send_error_json(404, "Not found", error_type="invalid_request_error", code="not_found")

    def do_HEAD(self) -> None:
        self.do_GET()

    def do_POST(self) -> None:
        self._headers_sent = False
        path = self._path_only()
        if path not in ("/v1/chat/completions", "/chat/completions"):
            self._send_error_json(404, "Not found", error_type="invalid_request_error", code="not_found", close=True)
            return
        if not self._authorized():
            self._send_error_json(
                401,
                "Incorrect API key provided",
                error_type="invalid_request_error",
                code="invalid_api_key",
                close=True,
            )
            return
        try:
            body = self._read_body()
        except OverflowError:
            self._send_error_json(
                413,
                "请求体超过 8 MiB 大小限制",
                error_type="invalid_request_error",
                code="request_too_large",
                close=True,
            )
            return
        except (ValueError, ConnectionError) as exc:
            self._send_error_json(
                400,
                f"读取请求体失败：{exc}",
                error_type="invalid_request_error",
                code="invalid_request",
                close=True,
            )
            return
        if not body:
            self._send_error_json(400, "请求体不能为空", error_type="invalid_request_error", code="invalid_request")
            return
        self._handle_chat(body)

    def _handle_models(self) -> None:
        try:
            exchange = self.relay.open("GET", "/models")
        except ProxyError as exc:
            self._send_error_json(502, str(exc))
            return
        try:
            head = exchange.await_head(timeout=RESPONSE_IDLE_TIMEOUT)
            body = exchange.collect_body(timeout=RESPONSE_IDLE_TIMEOUT)
        except ProxyError as exc:
            exchange.cancel()
            self._send_error_json(502, str(exc))
            return
        except Exception:
            exchange.cancel()
            self._send_error_json(502, "获取模型列表失败")
            return
        content_type = head.headers.get("content-type") or "application/json; charset=utf-8"
        try:
            self.send_response(head.status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            if self.command == "HEAD":
                self.end_headers()
                return
            self.end_headers()
            self.wfile.write(body)
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            self.close_connection = True

    def _handle_chat(self, body: bytes) -> None:
        try:
            exchange = self.relay.open("POST", "/chat/completions", body)
        except RelayAuthError as exc:
            self._send_error_json(502, str(exc))
            return
        except ProxyError as exc:
            self._send_error_json(502, str(exc))
            return
        except Exception as exc:
            self._send_error_json(502, f"模型中转请求失败：{exc}")
            return

        try:
            # While waiting for the upstream response head, detect a harness
            # disconnect by peeking at the local socket with short timeouts.
            head: Optional[RelayHead] = None
            deadline = time.monotonic() + RESPONSE_IDLE_TIMEOUT
            while head is None:
                if self._client_disconnected():
                    exchange.cancel()
                    self.close_connection = True
                    return
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    exchange.cancel()
                    self._send_error_json(502, "等待电脑端模型响应超时，请重试")
                    return
                event = exchange.poll_event(min(0.25, remaining))
                if event is None:
                    continue
                kind, payload = event
                if kind == "head":
                    head = payload
                elif kind == "body":
                    exchange.cancel()
                    raise ProxyError("端到端响应协议错误：响应数据出现在状态码之前")
                elif kind == "end":
                    exchange.cancel()
                    raise ProxyError("端到端响应协议错误：响应在状态码之前结束")
                elif kind == "error":
                    raise ProxyError(str(payload))
            content_type = head.headers.get("content-type") or "application/json; charset=utf-8"
            is_sse = "text/event-stream" in content_type.lower()
            if is_sse:
                self._stream_sse_response(exchange, head, content_type)
            else:
                data = exchange.collect_body(timeout=RESPONSE_IDLE_TIMEOUT)
                self._send_fixed_response(head.status, content_type, data)
        except ProxyError as exc:
            exchange.cancel()
            if not getattr(self, "_headers_sent", False):
                self._send_error_json(502, str(exc))
            else:
                self.close_connection = True
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            exchange.cancel()
            self.close_connection = True
        except Exception as exc:
            exchange.cancel()
            if not getattr(self, "_headers_sent", False):
                self._send_error_json(502, f"模型中转代理异常：{exc}")
            else:
                self.close_connection = True

    def _send_fixed_response(self, status: int, content_type: str, body: bytes) -> None:
        self._headers_sent = True
        try:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            self.wfile.write(body)
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            self.close_connection = True

    def _stream_sse_response(self, exchange: RelayExchange, head: RelayHead, content_type: str) -> None:
        self._headers_sent = True
        try:
            self.send_response(head.status)
            self.send_header("Content-Type", content_type)
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Accel-Buffering", "no")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Transfer-Encoding", "chunked")
            self.end_headers()
            last_activity = time.monotonic()
            while True:
                if self._client_disconnected():
                    exchange.cancel()
                    self.close_connection = True
                    return
                event = exchange.poll_event(0.25)
                if event is None:
                    if time.monotonic() - last_activity > RESPONSE_IDLE_TIMEOUT:
                        exchange.cancel()
                        raise ProxyError("等待电脑端模型响应超时，请重试")
                    continue
                last_activity = time.monotonic()
                kind, payload = event
                if kind == "body":
                    if not payload:
                        continue
                    self.wfile.write(f"{len(payload):X}\r\n".encode("ascii") + payload + b"\r\n")
                    self.wfile.flush()
                elif kind == "end":
                    break
                elif kind == "error":
                    raise ProxyError(str(payload))
                elif kind == "head":
                    continue
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            exchange.cancel()
            self.close_connection = True
            raise


def print_harness_info(config: ProxyConfig, actual_port: int, print_fn: Callable[..., None] = print) -> None:
    display_host = config.local_host
    if display_host in ("0.0.0.0", "::", ""):
        display_host = "127.0.0.1"
    if ":" in display_host and not display_host.startswith("["):
        display_host = "[" + display_host + "]"
    base_url = f"http://{display_host}:{actual_port}/v1"
    models_url = f"{base_url}/models"
    print_fn("")
    print_fn("本地 OpenAI 兼容模型中转服务已启动")
    print_fn("")
    print_fn(f"模型提供商地址 (Base URL): {base_url}")
    print_fn(f"模型列表地址 (Models URL): {models_url}")
    print_fn(f"API Key: {config.local_api_key}")
    print_fn("")
    print_fn(f"中继服务器: {config.relay_url}（设备 ID: {config.device_id}）")
    print_fn("按 Ctrl+C 停止本地服务。")
    print_fn("")
    sys.stdout.flush()


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="WMobileAgent 本地 OpenAI 兼容代理（端到端加密模型中转）",
    )
    parser.add_argument(
        "--config",
        default=str(default_config_path()),
        help="配置文件路径（默认 ~/.config/wmobile-model-local-proxy/config.json）",
    )
    parser.add_argument("--host", default=None, help="本地监听地址（默认 127.0.0.1）")
    parser.add_argument("--port", type=int, default=None, help="本地监听端口（默认 18090）")
    parser.add_argument("--device-id", default=None, help="中继设备 ID（默认 pc）")
    parser.add_argument("--reset", action="store_true", help="忽略已保存配置并重新引导输入")
    return parser


def main(argv: Optional[List[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    try:
        config = load_or_init_config(
            Path(args.config),
            reset=args.reset,
            host_override=args.host,
            port_override=args.port,
            device_override=args.device_id,
        )
    except KeyboardInterrupt:
        print("\n已取消。")
        return 1
    except Exception as exc:
        sys.stderr.write(f"配置失败：{exc}\n")
        return 1

    try:
        crypto = ModelRelayCrypto(config.e2e_key)
        relay = RelayConnection(config, crypto)
        server = ProxyHTTPServer((config.local_host, config.local_port), config, relay)
    except Exception as exc:
        sys.stderr.write(f"启动失败：{exc}\n")
        return 1

    actual_host, actual_port = server.server_address[:2]
    print_harness_info(config, int(actual_port))

    def _on_signal(signum: int, _frame: Any) -> None:
        threading.Thread(target=server.shutdown, daemon=True).start()

    try:
        signal.signal(signal.SIGTERM, _on_signal)
    except Exception:
        pass

    try:
        server.serve_forever(poll_interval=0.2)
    except KeyboardInterrupt:
        print("\n正在停止本地中转服务…")
    finally:
        relay.stop()
        try:
            server.server_close()
        except Exception:
            pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
