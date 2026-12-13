#!/usr/bin/env python3
"""Mock Dash Phone client (stdlib only) for testing the relay.

Pairs fresh on every run — contains no real token, and never prints one.

Usage:
  python3 mock_phone.py proof [--ws wss://agentring.alvaschul.cloud/phone/ws]
                              [--admin http://127.0.0.1:8792]
      Runs the full proof suite. WARNING: it starts by revoking any paired
      token and ends unpaired — NEVER run it against the live relay while
      Alva's phone is paired. Run it against a throwaway local relay:
        DASH_PHONE_DIR=$(mktemp -d) python3 relay.py &
        python3 mock_phone.py proof --ws ws://127.0.0.1:8791/ws \
                                    --admin http://127.0.0.1:8792

  python3 mock_phone.py pair [--ws ...] [--admin ...]
      Just pairs, reconnects with the token, answers ping/status cmds until Ctrl-C.
"""

import argparse
import base64
import hashlib
import json
import os
import secrets
import socket
import ssl
import struct
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request


# ------------------------------------------------------------ WS client ----
class WSClient:
    def __init__(self, url, headers=None, timeout=15):
        parts = urllib.parse.urlsplit(url)
        self.host = parts.hostname
        self.port = parts.port or (443 if parts.scheme == "wss" else 80)
        path = parts.path or "/"
        if parts.query:
            path += "?" + parts.query
        raw = socket.create_connection((self.host, self.port), timeout=timeout)
        if parts.scheme == "wss":
            raw = ssl.create_default_context().wrap_socket(raw, server_hostname=self.host)
        self.sock = raw
        self.buf = b""
        key = base64.b64encode(os.urandom(16)).decode()
        lines = [
            f"GET {path} HTTP/1.1",
            f"Host: {self.host}",
            "Upgrade: websocket",
            "Connection: Upgrade",
            f"Sec-WebSocket-Key: {key}",
            "Sec-WebSocket-Version: 13",
        ]
        for k, v in (headers or {}).items():
            lines.append(f"{k}: {v}")
        self.sock.sendall(("\r\n".join(lines) + "\r\n\r\n").encode())
        resp = b""
        while b"\r\n\r\n" not in resp:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("closed during handshake")
            resp += chunk
        head, self.buf = resp.split(b"\r\n\r\n", 1)
        status = head.split(b"\r\n", 1)[0].decode(errors="replace")
        if " 101" not in status:
            raise ConnectionError(f"handshake failed: {status}")
        expect = base64.b64encode(hashlib.sha1(
            (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        if expect.encode() not in head:
            raise ConnectionError("bad Sec-WebSocket-Accept")
        self.closed = False
        self.close_code = None

    def _read_exact(self, n):
        while len(self.buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise ConnectionError("eof")
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def send_frame(self, opcode, payload=b"", fin=True):
        if isinstance(payload, str):
            payload = payload.encode()
        mask = os.urandom(4)
        header = bytearray([(0x80 if fin else 0) | opcode])
        n = len(payload)
        if n < 126:
            header.append(0x80 | n)
        elif n <= 0xFFFF:
            header.append(0x80 | 126)
            header += struct.pack(">H", n)
        else:
            header.append(0x80 | 127)
            header += struct.pack(">Q", n)
        masked = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + mask + masked)

    def send_json(self, obj):
        self.send_frame(0x1, json.dumps(obj))

    def recv_msg(self, timeout=15):
        """Returns (opcode, payload). Answers pings automatically."""
        self.sock.settimeout(timeout)
        frag_op, parts = None, []
        while True:
            b0, b1 = self._read_exact(2)
            fin, opcode = bool(b0 & 0x80), b0 & 0x0F
            length = b1 & 0x7F
            if length == 126:
                length = struct.unpack(">H", self._read_exact(2))[0]
            elif length == 127:
                length = struct.unpack(">Q", self._read_exact(8))[0]
            mask = self._read_exact(4) if (b1 & 0x80) else None
            payload = bytearray(self._read_exact(length)) if length else bytearray()
            if mask:
                for i in range(length):
                    payload[i] ^= mask[i & 3]
            if opcode == 0x9:
                self.send_frame(0xA, bytes(payload))
                continue
            if opcode == 0xA:
                continue
            if opcode == 0x8:
                self.closed = True
                self.close_code = struct.unpack(">H", payload[:2])[0] if len(payload) >= 2 else None
                return opcode, bytes(payload)
            if opcode in (0x1, 0x2):
                if fin:
                    return opcode, bytes(payload)
                frag_op, parts = opcode, [bytes(payload)]
                continue
            if opcode == 0x0:
                parts.append(bytes(payload))
                if fin:
                    return frag_op, b"".join(parts)

    def recv_json(self, timeout=15):
        opcode, payload = self.recv_msg(timeout)
        if opcode == 0x8:
            return {"type": "_close", "code": self.close_code}
        return json.loads(payload.decode())

    def close(self):
        try:
            self.send_frame(0x8, struct.pack(">H", 1000))
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass
        self.closed = True


# --------------------------------------------------------------- helpers ----
def admin(admin_base, method, path, body=None):
    req = urllib.request.Request(
        admin_base + path, method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=130) as r:
            return r.status, json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode())


RESULTS = []


def check(name, cond, evidence=""):
    RESULTS.append((name, bool(cond)))
    print(f"{'PASS' if cond else 'FAIL'}  {name}" + (f"  [{evidence}]" if evidence else ""))
    return bool(cond)


class AutoPhone(threading.Thread):
    """Background mock phone: answers cmds; can ignore one cmd on demand."""

    def __init__(self, ws):
        super().__init__(daemon=True)
        self.ws = ws
        self.ignore_next = False
        self.paused = False      # simulate the app PAUSE kill switch
        self.last_push = None
        self.received = []
        self.stop_flag = False

    def run(self):
        while not self.stop_flag:
            try:
                msg = self.ws.recv_json(timeout=30)
            except (ConnectionError, OSError, socket.timeout):
                return
            self.received.append(msg)
            if msg.get("type") == "_close":
                return
            if msg.get("type") != "cmd":
                continue
            if self.ignore_next:
                self.ignore_next = False
                continue
            cmd, cid = msg.get("cmd"), msg.get("id")
            if self.paused and cmd != "status":
                # mirrors the app: PAUSE refuses everything except status
                self.ws.send_json({"type": "result", "id": cid, "ok": False,
                                   "error": "paused"})
            elif cmd == "push_file":
                args = msg.get("args") or {}
                data = base64.b64decode(args.get("data_base64") or "")
                self.last_push = {"filename": args.get("filename"),
                                  "size": len(data),
                                  "sha256": hashlib.sha256(data).hexdigest()}
                self.ws.send_json({"type": "result", "id": cid, "ok": True, "data": {
                    "name": args.get("filename"),
                    "uri": "content://media/external/images/media/mock",
                    "size": len(data),
                    "mime_type": args.get("mime_type"),
                    "relative_path": "Pictures/DashPhone",
                    "sha256": self.last_push["sha256"]}})
            elif cmd == "screenshot":
                data = {"image_base64": "A" * 500_000, "format": "png"}
                # send fragmented to prove relay reassembly
                payload = json.dumps({"type": "result", "id": cid, "ok": True, "data": data})
                half = len(payload) // 2
                self.ws.send_frame(0x1, payload[:half], fin=False)
                self.ws.send_frame(0x0, payload[half:], fin=True)
            elif cmd == "ping":
                self.ws.send_json({"type": "result", "id": cid, "ok": True,
                                   "data": {"pong": True, "echo": msg.get("args")}})
            else:
                self.ws.send_json({"type": "result", "id": cid, "ok": True,
                                   "data": {"cmd": cmd, "args": msg.get("args")}})


# ----------------------------------------------------------------- proof ----
def proof(ws_url, admin_base):
    print(f"== Dash Phone relay proof ==\nws={ws_url}\nadmin={admin_base}")

    # start clean
    admin(admin_base, "POST", "/token/revoke", {})
    code, st = admin(admin_base, "GET", "/status")
    check("admin /status reachable, unpaired at start",
          code == 200 and st["paired"] is False and st["phone_connected"] is False,
          f"paired={st.get('paired')} phone_connected={st.get('phone_connected')}")

    # 1a. unauthenticated connect -> error + close
    ws = WSClient(ws_url)
    msg = ws.recv_json()
    nxt = ws.recv_json()
    check("unauthenticated WS rejected",
          msg == {"type": "error", "error": "unauthorized"} and nxt["type"] == "_close",
          f"first={msg} close_code={nxt.get('code')}")
    ws.close()

    # 1b. bad token -> error + close
    ws = WSClient(ws_url, {"Authorization": "Bearer definitely-not-the-token"})
    msg = ws.recv_json()
    nxt = ws.recv_json()
    check("bad token rejected",
          msg == {"type": "error", "error": "unauthorized"} and nxt["type"] == "_close",
          f"first={msg} close_code={nxt.get('code')}")
    ws.close()

    # 1c. unknown command via admin -> rejected (validated before phone check)
    code, body = admin(admin_base, "POST", "/cmd", {"cmd": "rm_rf", "args": {}})
    check("unknown command rejected by admin", code == 400, f"http={code} body={body}")

    # 1d. allowed command with no phone -> truthful 503
    code, body = admin(admin_base, "POST", "/cmd", {"cmd": "ping", "args": {}, "timeout_s": 3})
    check("cmd with no phone -> 503", code == 503, f"http={code} body={body}")

    # 2. pairing flow
    pair_code = f"{secrets.randbelow(1_000_000):06d}"
    ws = WSClient(ws_url, {"X-Pair-Code": pair_code, "X-Device": "MockPhone (proof)"})
    time.sleep(0.5)
    code, body = admin(admin_base, "GET", "/pair/pending")
    pend = [p for p in body.get("pending", []) if p["code"] == pair_code]
    check("pairing appears in /pair/pending",
          code == 200 and len(pend) == 1 and pend[0]["device"] == "MockPhone (proof)",
          f"pending={body.get('pending')}")
    code, body = admin(admin_base, "POST", "/pair/approve", {"code": pair_code})
    check("approve via admin", code == 200 and body.get("paired") is True,
          f"http={code} body={body}")
    msg = ws.recv_json()
    token = msg.get("token") or ""
    check("mock receives paired + token",
          msg.get("type") == "paired" and len(token) >= 43,
          f"type={msg.get('type')} token_len={len(token)} (value not printed)")
    ws.close()
    time.sleep(0.5)

    # reconnect with token -> hello
    ws = WSClient(ws_url, {"Authorization": f"Bearer {token}", "X-Device": "MockPhone (proof)"})
    msg = ws.recv_json()
    check("reconnect with token -> hello",
          msg == {"type": "hello", "paired": True}, f"hello={msg}")

    phone = AutoPhone(ws)
    phone.start()
    ws.send_json({"type": "status", "battery": 87, "screen_on": True})
    time.sleep(0.5)
    code, st = admin(admin_base, "GET", "/status")
    check("/status shows phone + last status payload",
          st["phone_connected"] is True and (st["last_status"] or {}).get("battery") == 87,
          f"device={st.get('device')} last_status={st.get('last_status')}")

    # 3a. ping round-trip
    t0 = time.time()
    code, body = admin(admin_base, "POST", "/cmd",
                       {"cmd": "ping", "args": {"n": 1}, "timeout_s": 10})
    check("ping round-trip via admin",
          code == 200 and body.get("ok") is True and body["data"]["pong"] is True,
          f"http={code} rtt_ms={round((time.time()-t0)*1000)} data={body.get('data')}")

    # 3b. screenshot-shaped large result (~500KB base64, fragmented)
    t0 = time.time()
    code, body = admin(admin_base, "POST", "/cmd",
                       {"cmd": "screenshot", "args": {}, "timeout_s": 30})
    img_len = len((body.get("data") or {}).get("image_base64") or "")
    check("~500KB screenshot result round-trips (fragmented)",
          code == 200 and body.get("ok") is True and img_len == 500_000,
          f"http={code} image_base64_len={img_len} rtt_ms={round((time.time()-t0)*1000)}")

    # 3c. timeout -> 504
    phone.ignore_next = True
    t0 = time.time()
    code, body = admin(admin_base, "POST", "/cmd",
                       {"cmd": "status", "args": {}, "timeout_s": 2})
    check("command timeout -> 504",
          code == 504 and body.get("error") == "timeout",
          f"http={code} waited_s={round(time.time()-t0,1)} body={body}")

    # relay still healthy after timeout: another ping
    code, body = admin(admin_base, "POST", "/cmd",
                       {"cmd": "ping", "args": {}, "timeout_s": 10})
    check("ping still works after timeout", code == 200 and body.get("ok") is True,
          f"http={code}")

    # 3d. push_file round-trip (valid 1x1 PNG, bytes intact)
    png = base64.b64decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8Xw8AAwMCAO+ip1sAAAAASUVORK5CYII=")
    code, body = admin(admin_base, "POST", "/push", {
        "filename": "mock-push-test.png", "mime_type": "image/png",
        "data_base64": base64.b64encode(png).decode(), "timeout_s": 30})
    pdata = body.get("data") or {}
    check("push_file round-trip via /push (bytes intact)",
          code == 200 and body.get("ok") is True
          and pdata.get("name") == "mock-push-test.png"
          and pdata.get("size") == len(png)
          and pdata.get("sha256") == hashlib.sha256(png).hexdigest()
          and pdata.get("relative_path") == "Pictures/DashPhone",
          f"http={code} data={ {k: pdata.get(k) for k in ('name','size','mime_type','relative_path')} }")

    # 3e. push validation rejections (relay-side, before reaching phone)
    b64png = base64.b64encode(png).decode()
    code, body = admin(admin_base, "POST", "/push",
                       {"filename": "../evil.png", "data_base64": b64png})
    check("push bad filename (path traversal) rejected", code == 400,
          f"http={code} body={body}")
    code, body = admin(admin_base, "POST", "/push",
                       {"filename": "x.png", "mime_type": "text/plain",
                        "data_base64": b64png})
    check("push bad mime rejected", code == 400, f"http={code} body={body}")
    code, body = admin(admin_base, "POST", "/push",
                       {"filename": "x.jpg", "data_base64": b64png})
    check("push magic/extension mismatch rejected", code == 400,
          f"http={code} body={body}")
    big = base64.b64encode(b"\x89PNG\r\n\x1a\n" + b"\0" * (25 * 1024 * 1024)).decode()
    code, body = admin(admin_base, "POST", "/push",
                       {"filename": "big.png", "data_base64": big})
    check("push oversize (>25 MiB) rejected", code == 413,
          f"http={code} body={body}")
    del big

    # 3f. PAUSE refuses push_file (mock mirrors app kill switch)
    phone.paused = True
    code, body = admin(admin_base, "POST", "/push",
                       {"filename": "mock-push-test.png", "data_base64": b64png,
                        "timeout_s": 10})
    phone.paused = False
    check("push_file refused while paused",
          code == 200 and body.get("ok") is False and body.get("error") == "paused",
          f"http={code} body={body}")

    # 4. revoke -> unpaired, phone disconnected, old token dead
    code, body = admin(admin_base, "POST", "/token/revoke", {})
    check("revoke mock token", code == 200 and body.get("revoked") is True, f"http={code}")
    time.sleep(0.7)
    code, st = admin(admin_base, "GET", "/status")
    check("/status after revoke: no phone, no valid token",
          st["phone_connected"] is False and st["paired"] is False
          and st["pending_pairings"] == 0,
          f"phone_connected={st['phone_connected']} paired={st['paired']} "
          f"pending={st['pending_pairings']}")
    phone.stop_flag = True
    ws.close()

    ws = WSClient(ws_url, {"Authorization": f"Bearer {token}"})
    msg = ws.recv_json()
    check("revoked token no longer authenticates",
          msg == {"type": "error", "error": "unauthorized"}, f"first={msg}")
    ws.close()

    failed = [n for n, ok in RESULTS if not ok]
    print(f"== {len(RESULTS) - len(failed)}/{len(RESULTS)} proofs passed ==")
    return 1 if failed else 0


def pair_and_serve(ws_url, admin_base):
    pair_code = f"{secrets.randbelow(1_000_000):06d}"
    print(f"pair code: {pair_code}  (approve it via admin /pair/approve)")
    ws = WSClient(ws_url, {"X-Pair-Code": pair_code, "X-Device": "MockPhone"})
    msg = ws.recv_json(timeout=600)
    if msg.get("type") != "paired":
        print(f"pairing failed: {msg}")
        return 1
    token = msg["token"]
    print(f"paired (token len {len(token)}, not printed); reconnecting...")
    ws.close()
    ws = WSClient(ws_url, {"Authorization": f"Bearer {token}", "X-Device": "MockPhone"})
    print("hello:", ws.recv_json())
    phone = AutoPhone(ws)
    phone.start()
    print("answering cmds; Ctrl-C to stop (token stays paired — revoke via admin)")
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        return 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("mode", choices=["proof", "pair"])
    ap.add_argument("--ws", default="wss://agentring.alvaschul.cloud/phone/ws")
    ap.add_argument("--admin", default="http://127.0.0.1:8792")
    args = ap.parse_args()
    if args.mode == "proof":
        return proof(args.ws, args.admin)
    return pair_and_serve(args.ws, args.admin)


if __name__ == "__main__":
    sys.exit(main())
