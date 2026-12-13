#!/usr/bin/env python3
"""Dash Phone relay v1.1 — single-file, Python stdlib only.

Two localhost listeners:
  127.0.0.1:8791  public phone side (Caddy proxies /phone/* -> here, prefix stripped)
                   GET /healthz, WebSocket /ws
  127.0.0.1:8792  admin API (NEVER proxied; Dash reaches it over SSH)

Protocol (fixed):
  Phone connects WSS with headers:
    Authorization: Bearer <token>                      (paired phone), or
    X-Pair-Code: <6 digits> + X-Device: <model>        (pairing)
  Relay -> phone: {"type":"hello","paired":true}
                  {"type":"paired","token":"..."}      (after pairing approval)
                  {"type":"error","error":"unauthorized"} + close (bad auth)
                  {"type":"cmd","id":"<uuid>","cmd":"<name>","args":{...}}
  Phone -> relay: {"type":"result","id":"...","ok":bool,"data":{...}|"error":"..."}
                  {"type":"status",...} anytime
  Allowed commands only: ping, status, tap, swipe, long_press, type_text, key,
  launch_app, screenshot, ui_dump, click_text, notifications, push_file.

  File push (v1.1): POST /push on the admin API with
  {"filename": "...", "mime_type": "image/jpeg" (optional, derived from the
   extension), "data_base64": "...", "timeout_s": 120}. The relay validates
  name/mime/magic/size (<=25 MiB, image/video only), then forwards it to the
  phone as a push_file command; the app saves it via MediaStore into
  Pictures/DashPhone and returns {name, uri, size, mime_type, relative_path}.
  Command log records push_file name+size only — never the payload.

Only the SHA-256 hash of the phone token is stored (state.json, mode 600).
Command log records timestamp/cmd/ok/duration only — never args or payloads.
"""

import base64
import hashlib
import hmac
import json
import logging
import logging.handlers
import os
import re
import secrets
import struct
import sys
import threading
import time
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PHONE_HOST, PHONE_PORT = "127.0.0.1", 8791
ADMIN_HOST, ADMIN_PORT = "127.0.0.1", 8792

BASE_DIR = os.environ.get("DASH_PHONE_DIR", os.path.dirname(os.path.abspath(__file__)))
STATE_PATH = os.path.join(BASE_DIR, "state.json")
CMD_LOG_PATH = os.path.join(BASE_DIR, "commands.log")

ALLOWED_COMMANDS = {
    "ping", "status", "tap", "swipe", "long_press", "type_text", "key",
    "launch_app", "screenshot", "ui_dump", "click_text", "notifications",
    "push_file",
}

# push_file limits / allowlist (validated here AND again in the app)
MAX_PUSH_FILE_BYTES = 25 * 1024 * 1024          # 25 MiB decoded
PUSH_MIME_BY_EXT = {
    ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png",
    ".webp": "image/webp", ".gif": "image/gif",
    ".mp4": "video/mp4", ".mov": "video/quicktime", ".webm": "video/webm",
}
PUSH_FILENAME_RE = re.compile(
    r"^[A-Za-z0-9][A-Za-z0-9._ \-]{0,100}\.(?:jpg|jpeg|png|webp|gif|mp4|mov|webm)$",
    re.IGNORECASE)

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
MAX_MESSAGE_BYTES = 40 * 1024 * 1024   # push_file: 25 MiB file as base64 JSON (~33 MiB)
MAX_ADMIN_BODY = 1024 * 1024
MAX_PUSH_BODY = 40 * 1024 * 1024       # /push only: base64 of a 25 MiB file + JSON
PAIR_TTL_S = 600                       # pairing code expires after 10 min
PAIR_RATE_MAX = 10                     # pairing attempts per IP per window
PAIR_RATE_WINDOW_S = 600
MAX_PENDING = 5
PING_EVERY_S = 25
DEAD_AFTER_S = 90                      # no frame (incl. pong) for this long -> close

log = logging.getLogger("dash-phone-relay")
cmd_log = logging.getLogger("dash-phone-commands")


def iso(ts=None):
    return datetime.fromtimestamp(ts or time.time(), tz=timezone.utc).isoformat()


def _push_magic_ok(ext, data):
    """Cheap signature check so a renamed non-media file is refused."""
    if ext in (".jpg", ".jpeg"):
        return data[:3] == b"\xff\xd8\xff"
    if ext == ".png":
        return data[:8] == b"\x89PNG\r\n\x1a\n"
    if ext == ".gif":
        return data[:6] in (b"GIF87a", b"GIF89a")
    if ext == ".webp":
        return len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP"
    if ext in (".mp4", ".mov"):
        return len(data) >= 8 and data[4:8] == b"ftyp"
    if ext == ".webm":
        return data[:4] == b"\x1a\x45\xdf\xa3"  # EBML header
    return False


def validate_push_args(args):
    """Validate push_file args. Returns (clean_args, error, http_status).
    Exactly one of clean_args / error is set."""
    if not isinstance(args, dict):
        return None, "push args must be an object", 400
    filename = args.get("filename")
    if not isinstance(filename, str) or not PUSH_FILENAME_RE.fullmatch(filename) \
            or ".." in filename or filename != filename.strip():
        return None, f"invalid filename: {filename!r}", 400
    ext = "." + filename.rsplit(".", 1)[1].lower()
    mime = PUSH_MIME_BY_EXT[ext]
    given_mime = args.get("mime_type")
    if given_mime is not None and given_mime != mime:
        return None, f"mime_type {given_mime!r} not allowed for {ext} (expected {mime})", 400
    b64 = args.get("data_base64")
    if not isinstance(b64, str) or not b64:
        return None, "data_base64 required", 400
    b64 = re.sub(r"\s+", "", b64)
    # Reject oversize before decoding: base64 expands 3 bytes -> 4 chars.
    if len(b64) > ((MAX_PUSH_FILE_BYTES + 2) // 3) * 4 + 4:
        return None, f"file too large (max {MAX_PUSH_FILE_BYTES} bytes)", 413
    try:
        data = base64.b64decode(b64, validate=True)
    except ValueError:  # binascii.Error is a ValueError
        return None, "data_base64 is not valid base64", 400
    if not data:
        return None, "file is empty", 400
    if len(data) > MAX_PUSH_FILE_BYTES:
        return None, f"file too large: {len(data)} bytes (max {MAX_PUSH_FILE_BYTES})", 413
    if not _push_magic_ok(ext, data):
        return None, f"file content does not look like {mime}", 400
    clean = {"filename": filename, "mime_type": mime,
             "size": len(data), "data_base64": b64}
    return clean, None, 200


# ---------------------------------------------------------------- state ----
class Relay:
    def __init__(self):
        self.lock = threading.Lock()
        self.phone = None              # authenticated PhoneConn or None
        self.pending = {}              # code -> PhoneConn (awaiting approval)
        self.waiters = {}              # cmd id -> {"event": Event, "result": dict}
        self.last_status = None
        self.last_status_at = None
        self.pair_attempts = {}        # ip -> [timestamps]
        self.token_hash = None
        self.token_created_at = None
        self.token_device = None
        self.started_at = time.time()
        self._load_state()

    def _load_state(self):
        try:
            with open(STATE_PATH, "r", encoding="utf-8") as f:
                st = json.load(f)
            self.token_hash = st.get("token_hash") or None
            self.token_created_at = st.get("created_at")
            self.token_device = st.get("device")
        except FileNotFoundError:
            pass
        except Exception as e:  # corrupt state must not crash-loop the service
            log.error("state load failed: %s", e)

    def _save_state_locked(self):
        st = {
            "token_hash": self.token_hash,
            "created_at": self.token_created_at,
            "device": self.token_device,
        }
        tmp = STATE_PATH + ".tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            os.write(fd, (json.dumps(st) + "\n").encode())
        finally:
            os.close(fd)
        os.chmod(tmp, 0o600)
        os.replace(tmp, STATE_PATH)

    def token_ok(self, token):
        if not token or not self.token_hash:
            return False
        digest = hashlib.sha256(token.encode()).hexdigest()
        return hmac.compare_digest(digest, self.token_hash)

    def pair_rate_ok(self, ip):
        now = time.time()
        with self.lock:
            hits = [t for t in self.pair_attempts.get(ip, [])
                    if now - t < PAIR_RATE_WINDOW_S]
            if len(hits) >= PAIR_RATE_MAX:
                self.pair_attempts[ip] = hits
                return False
            hits.append(now)
            self.pair_attempts[ip] = hits
            return True


relay = Relay()


# ------------------------------------------------------------- websocket ----
def ws_accept_key(key):
    digest = hashlib.sha1((key + WS_GUID).encode()).digest()
    return base64.b64encode(digest).decode()


def encode_frame(opcode, payload=b""):
    if isinstance(payload, str):
        payload = payload.encode()
    header = bytearray([0x80 | opcode])
    n = len(payload)
    if n < 126:
        header.append(n)
    elif n <= 0xFFFF:
        header.append(126)
        header += struct.pack(">H", n)
    else:
        header.append(127)
        header += struct.pack(">Q", n)
    return bytes(header) + payload


class PhoneConn:
    """One phone WebSocket connection (authenticated or pairing-pending)."""

    def __init__(self, handler, ip, device):
        self.handler = handler
        self.sock = handler.connection
        self.rfile = handler.rfile
        self.ip = ip
        self.device = device or "unknown"
        self.authed = False
        self.pair_code = None
        self.connected_at = time.time()
        self.last_activity = time.time()
        self.last_ping_sent = 0.0
        self.alive = True
        self.send_lock = threading.Lock()

    def send_raw(self, frame):
        with self.send_lock:
            self.sock.sendall(frame)

    def send_json(self, obj):
        self.send_raw(encode_frame(0x1, json.dumps(obj)))

    def send_ping(self):
        self.last_ping_sent = time.time()
        self.send_raw(encode_frame(0x9, b"dash"))

    def close(self, code=1000, reason=""):
        if not self.alive:
            return
        self.alive = False
        try:
            self.send_raw(encode_frame(0x8, struct.pack(">H", code) + reason.encode()[:100]))
        except OSError:
            pass
        try:
            self.sock.shutdown(2)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass

    def _read_exact(self, n):
        data = self.rfile.read(n)
        if data is None or len(data) < n:
            raise ConnectionError("eof")
        return data

    def read_message(self):
        """Read one complete message. Returns (opcode, payload bytes).
        Handles fragmentation and control frames inline; returns None on close."""
        frag_opcode = None
        frag_parts = []
        frag_size = 0
        while True:
            b0, b1 = self._read_exact(2)
            fin = bool(b0 & 0x80)
            rsv = b0 & 0x70
            opcode = b0 & 0x0F
            masked = bool(b1 & 0x80)
            length = b1 & 0x7F
            if rsv:
                self.close(1002, "rsv")
                return None
            if not masked:  # RFC6455: client frames MUST be masked
                self.close(1002, "unmasked")
                return None
            if length == 126:
                length = struct.unpack(">H", self._read_exact(2))[0]
            elif length == 127:
                length = struct.unpack(">Q", self._read_exact(8))[0]
            if opcode >= 0x8 and (not fin or length > 125):
                self.close(1002, "bad control frame")
                return None
            if length > MAX_MESSAGE_BYTES:
                self.close(1009, "too big")
                return None
            mask = self._read_exact(4)
            payload = bytearray(self._read_exact(length)) if length else bytearray()
            for i in range(length):
                payload[i] ^= mask[i & 3]
            self.last_activity = time.time()

            if opcode == 0x8:  # close
                self.close(1000)
                return None
            if opcode == 0x9:  # ping -> pong
                try:
                    self.send_raw(encode_frame(0xA, bytes(payload)))
                except OSError:
                    return None
                continue
            if opcode == 0xA:  # pong
                continue
            if opcode in (0x1, 0x2):  # text / binary
                if frag_opcode is not None:
                    self.close(1002, "interleaved data frame")
                    return None
                if fin:
                    return opcode, bytes(payload)
                frag_opcode, frag_parts, frag_size = opcode, [bytes(payload)], length
                continue
            if opcode == 0x0:  # continuation
                if frag_opcode is None:
                    self.close(1002, "unexpected continuation")
                    return None
                frag_parts.append(bytes(payload))
                frag_size += length
                if frag_size > MAX_MESSAGE_BYTES:
                    self.close(1009, "too big")
                    return None
                if fin:
                    return frag_opcode, b"".join(frag_parts)
                continue
            self.close(1002, "bad opcode")
            return None


def detach_conn(conn):
    """Remove conn from relay registries if present."""
    with relay.lock:
        if relay.phone is conn:
            relay.phone = None
        if conn.pair_code and relay.pending.get(conn.pair_code) is conn:
            del relay.pending[conn.pair_code]


def become_phone(conn):
    """Make conn the single authenticated phone, replacing any previous one."""
    old = None
    with relay.lock:
        old = relay.phone if relay.phone is not conn else None
        relay.phone = conn
        conn.authed = True
        if conn.pair_code and relay.pending.get(conn.pair_code) is conn:
            del relay.pending[conn.pair_code]
        conn.pair_code = None
    if old is not None:
        log.info("replacing previous phone connection (%s)", old.device)
        old.close(1000, "replaced")


def handle_phone_message(conn, opcode, payload):
    if opcode != 0x1:
        return  # protocol is JSON text only; ignore binary
    try:
        msg = json.loads(payload.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        log.warning("ignoring non-JSON message from %s", conn.device)
        return
    if not isinstance(msg, dict):
        return
    mtype = msg.get("type")
    if mtype == "status":
        with relay.lock:
            relay.last_status = msg
            relay.last_status_at = time.time()
    elif mtype == "result" and conn.authed:
        rid = msg.get("id")
        with relay.lock:
            waiter = relay.waiters.get(rid)
        if waiter is not None:
            waiter["result"] = msg
            waiter["event"].set()
        else:
            log.warning("result for unknown id from %s", conn.device)
    # anything else: ignore


# -------------------------------------------------------------- handlers ----
class JsonHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "dash-phone-relay"
    sys_version = ""

    def log_message(self, fmt, *args):  # keep journal clean; we log what matters
        pass

    def send_json(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def read_json_body(self, max_bytes=MAX_ADMIN_BODY):
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = 0
        if length <= 0 or length > max_bytes:
            return None
        try:
            return json.loads(self.rfile.read(length).decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            return None

    @property
    def path_only(self):
        return self.path.split("?", 1)[0]


class PhoneHandler(JsonHandler):
    def do_GET(self):
        if self.path_only == "/healthz":
            self.send_json(200, {"ok": True, "service": "dash-phone-relay"})
            return
        if self.path_only != "/ws":
            self.send_json(404, {"ok": False, "error": "not found"})
            return
        if (self.headers.get("Upgrade") or "").lower() != "websocket" or \
                not self.headers.get("Sec-WebSocket-Key"):
            self.send_json(400, {"ok": False, "error": "websocket upgrade required"})
            return
        self.serve_ws()

    def do_POST(self):
        self.send_json(404, {"ok": False, "error": "not found"})

    def client_ip(self):
        # Listener is localhost-only behind Caddy, which sets X-Forwarded-For.
        xff = self.headers.get("X-Forwarded-For")
        if xff:
            return xff.split(",")[0].strip()
        return self.client_address[0]

    def serve_ws(self):
        ip = self.client_ip()
        device = (self.headers.get("X-Device") or "unknown")[:80]
        accept = ws_accept_key(self.headers["Sec-WebSocket-Key"].strip())
        self.wfile.write((
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
        ).encode())
        self.wfile.flush()
        self.close_connection = True

        conn = PhoneConn(self, ip, device)
        auth = self.headers.get("Authorization") or ""
        pair_code = (self.headers.get("X-Pair-Code") or "").strip()

        try:
            if auth.lower().startswith("bearer "):
                if relay.token_ok(auth[7:].strip()):
                    become_phone(conn)
                    conn.send_json({"type": "hello", "paired": True})
                    log.info("phone connected: %s from %s", device, ip)
                else:
                    log.warning("bad token from %s (%s)", ip, device)
                    conn.send_json({"type": "error", "error": "unauthorized"})
                    conn.close(1008, "unauthorized")
                    return
            elif pair_code:
                if not re.fullmatch(r"\d{6}", pair_code):
                    conn.send_json({"type": "error", "error": "unauthorized"})
                    conn.close(1008, "unauthorized")
                    return
                if not relay.pair_rate_ok(ip):
                    log.warning("pairing rate limit hit for %s", ip)
                    conn.send_json({"type": "error", "error": "rate_limited"})
                    conn.close(1008, "rate limited")
                    return
                old = None
                with relay.lock:
                    # prune expired first so the cap counts only live pendings
                    now = time.time()
                    for code in [c for c, p in relay.pending.items()
                                 if now - p.connected_at > PAIR_TTL_S]:
                        relay.pending.pop(code).close(1008, "expired")
                    old = relay.pending.get(pair_code)
                    if old is None and len(relay.pending) >= MAX_PENDING:
                        conn.send_json({"type": "error", "error": "too_many_pending"})
                        conn.close(1008, "too many pending")
                        return
                    conn.pair_code = pair_code
                    relay.pending[pair_code] = conn
                if old is not None and old is not conn:
                    old.close(1000, "replaced")
                log.info("pairing pending: %s from %s", device, ip)
            else:
                conn.send_json({"type": "error", "error": "unauthorized"})
                conn.close(1008, "unauthorized")
                return

            while conn.alive:
                got = conn.read_message()
                if got is None:
                    break
                handle_phone_message(conn, got[0], got[1])
        except (ConnectionError, OSError) as e:
            log.info("phone connection ended (%s): %s", device, e)
        finally:
            was_phone = relay.phone is conn
            detach_conn(conn)
            conn.close()
            if was_phone:
                log.info("phone disconnected: %s", device)


class AdminHandler(JsonHandler):
    def do_GET(self):
        if self.path_only == "/healthz":
            self.send_json(200, {"ok": True, "service": "dash-phone-relay-admin"})
        elif self.path_only == "/status":
            with relay.lock:
                phone = relay.phone
                self.send_json(200, {
                    "ok": True,
                    "phone_connected": phone is not None and phone.alive,
                    "device": phone.device if phone else None,
                    "connected_since": iso(phone.connected_at) if phone else None,
                    "paired": relay.token_hash is not None,
                    "token_created_at": relay.token_created_at,
                    "token_device": relay.token_device,
                    "last_status": relay.last_status,
                    "last_status_at": iso(relay.last_status_at) if relay.last_status_at else None,
                    "pending_pairings": len(relay.pending),
                    "uptime_s": round(time.time() - relay.started_at),
                })
        elif self.path_only == "/pair/pending":
            now = time.time()
            with relay.lock:
                items = [{
                    "code": code,
                    "device": conn.device,
                    "ip": conn.ip,
                    "age_s": round(now - conn.connected_at),
                    "expires_in_s": max(0, round(PAIR_TTL_S - (now - conn.connected_at))),
                } for code, conn in relay.pending.items()]
            self.send_json(200, {"ok": True, "pending": items})
        else:
            self.send_json(404, {"ok": False, "error": "not found"})

    def do_POST(self):
        if self.path_only == "/cmd":
            self.handle_cmd()
        elif self.path_only == "/push":
            self.handle_push()
        elif self.path_only == "/pair/approve":
            self.handle_approve()
        elif self.path_only == "/token/revoke":
            with relay.lock:
                relay.token_hash = None
                relay.token_created_at = None
                relay.token_device = None
                relay._save_state_locked()
                phone = relay.phone
                relay.phone = None
            if phone is not None:
                phone.authed = False
                phone.close(1008, "revoked")
            log.info("token revoked; phone disconnected")
            self.send_json(200, {"ok": True, "revoked": True})
        else:
            self.send_json(404, {"ok": False, "error": "not found"})

    def handle_approve(self):
        body = self.read_json_body() or {}
        code = str(body.get("code") or "").strip()
        with relay.lock:
            conn = relay.pending.get(code)
            if conn is not None and time.time() - conn.connected_at > PAIR_TTL_S:
                relay.pending.pop(code, None)
                conn.close(1008, "expired")
                conn = None
        if conn is None or not conn.alive:
            self.send_json(404, {"ok": False, "error": "no pending pairing for code"})
            return
        token = secrets.token_urlsafe(32)  # 32 random bytes, urlsafe
        with relay.lock:
            relay.token_hash = hashlib.sha256(token.encode()).hexdigest()
            relay.token_created_at = iso()
            relay.token_device = conn.device
            relay._save_state_locked()
        become_phone(conn)
        try:
            conn.send_json({"type": "paired", "token": token})
        except OSError:
            self.send_json(502, {"ok": False, "error": "phone connection lost"})
            return
        log.info("paired: %s (%s)", conn.device, conn.ip)
        self.send_json(200, {"ok": True, "paired": True, "device": conn.device})

    def handle_cmd(self):
        body = self.read_json_body()
        if not isinstance(body, dict):
            self.send_json(400, {"ok": False, "error": "JSON body required"})
            return
        cmd = body.get("cmd")
        args = body.get("args") or {}
        if cmd not in ALLOWED_COMMANDS:
            self.send_json(400, {"ok": False, "error": f"command not allowed: {cmd!r}"})
            return
        if not isinstance(args, dict):
            self.send_json(400, {"ok": False, "error": "args must be an object"})
            return
        log_extra = ""
        if cmd == "push_file":
            args, error, status = validate_push_args(args)
            if error:
                self.send_json(status, {"ok": False, "error": error})
                return
            log_extra = f" file={args['filename']} size={args['size']}"
        try:
            timeout_s = float(body.get("timeout_s") or 30)
        except (TypeError, ValueError):
            timeout_s = 30.0
        timeout_s = max(1.0, min(timeout_s, 300.0 if cmd == "push_file" else 120.0))
        self.dispatch_to_phone(cmd, args, timeout_s, log_extra)

    def handle_push(self):
        """POST /push {filename, mime_type?, data_base64, timeout_s?}
        -> push_file command to the phone; returns the phone's result."""
        body = self.read_json_body(MAX_PUSH_BODY)
        if not isinstance(body, dict):
            self.send_json(400, {"ok": False, "error": "JSON body required (max 40 MiB)"})
            return
        args, error, status = validate_push_args(body)
        if error:
            self.send_json(status, {"ok": False, "error": error})
            return
        try:
            timeout_s = float(body.get("timeout_s") or 120)
        except (TypeError, ValueError):
            timeout_s = 120.0
        timeout_s = max(1.0, min(timeout_s, 300.0))
        self.dispatch_to_phone(
            "push_file", args, timeout_s,
            f" file={args['filename']} size={args['size']}")

    def dispatch_to_phone(self, cmd, args, timeout_s, log_extra=""):
        with relay.lock:
            phone = relay.phone
        if phone is None or not phone.alive:
            cmd_log.info("%s cmd=%s outcome=no_phone duration_ms=0%s",
                         iso(), cmd, log_extra)
            self.send_json(503, {"ok": False, "error": "phone not connected"})
            return

        cmd_id = str(uuid.uuid4())
        waiter = {"event": threading.Event(), "result": None}
        with relay.lock:
            relay.waiters[cmd_id] = waiter
        started = time.time()
        try:
            phone.send_json({"type": "cmd", "id": cmd_id, "cmd": cmd, "args": args})
        except OSError:
            with relay.lock:
                relay.waiters.pop(cmd_id, None)
            cmd_log.info("%s cmd=%s outcome=send_failed duration_ms=%d%s",
                         iso(), cmd, round((time.time() - started) * 1000), log_extra)
            self.send_json(502, {"ok": False, "error": "failed to reach phone"})
            return

        finished = waiter["event"].wait(timeout_s)
        with relay.lock:
            relay.waiters.pop(cmd_id, None)
        duration_ms = round((time.time() - started) * 1000)
        if not finished:
            cmd_log.info("%s cmd=%s outcome=timeout duration_ms=%d%s",
                         iso(), cmd, duration_ms, log_extra)
            self.send_json(504, {"ok": False, "error": "timeout", "id": cmd_id,
                                 "cmd": cmd, "timeout_s": timeout_s})
            return
        result = waiter["result"] or {}
        cmd_log.info("%s cmd=%s outcome=%s duration_ms=%d%s", iso(), cmd,
                     "ok" if result.get("ok") else "error", duration_ms, log_extra)
        self.send_json(200, result)

# --------------------------------------------------------------- sweeper ----
def sweeper():
    while True:
        time.sleep(5)
        now = time.time()
        with relay.lock:
            conns = list(relay.pending.values())
            if relay.phone is not None:
                conns.append(relay.phone)
            expired = [c for c in relay.pending.values()
                       if now - c.connected_at > PAIR_TTL_S]
        for conn in expired:
            log.info("pairing expired: %s", conn.device)
            try:
                conn.send_json({"type": "error", "error": "pairing_expired"})
            except OSError:
                pass
            detach_conn(conn)
            conn.close(1008, "expired")
        for conn in conns:
            if not conn.alive:
                continue
            if now - conn.last_activity > DEAD_AFTER_S:
                log.info("closing dead connection: %s", conn.device)
                detach_conn(conn)
                conn.close(1001, "timeout")
            elif now - conn.last_ping_sent > PING_EVERY_S:
                try:
                    conn.send_ping()
                except OSError:
                    detach_conn(conn)
                    conn.close()


def main():
    logging.basicConfig(level=logging.INFO, stream=sys.stdout,
                        format="%(asctime)s %(levelname)s %(message)s")
    handler = logging.handlers.RotatingFileHandler(
        CMD_LOG_PATH, maxBytes=1024 * 1024, backupCount=3, encoding="utf-8")
    handler.setFormatter(logging.Formatter("%(message)s"))
    cmd_log.addHandler(handler)
    cmd_log.setLevel(logging.INFO)
    cmd_log.propagate = False

    phone_server = ThreadingHTTPServer((PHONE_HOST, PHONE_PORT), PhoneHandler)
    admin_server = ThreadingHTTPServer((ADMIN_HOST, ADMIN_PORT), AdminHandler)
    phone_server.daemon_threads = True
    admin_server.daemon_threads = True
    threading.Thread(target=sweeper, daemon=True).start()
    threading.Thread(target=admin_server.serve_forever, daemon=True).start()
    log.info("dash-phone-relay up: phone %s:%d admin %s:%d paired=%s",
             PHONE_HOST, PHONE_PORT, ADMIN_HOST, ADMIN_PORT,
             relay.token_hash is not None)
    try:
        phone_server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
