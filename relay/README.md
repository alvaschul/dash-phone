# Dash Phone relay

Single-file Python stdlib-only relay on Alva's Linode. Source of truth lives
here; deployed copy runs from `/opt/dash-phone-relay/` as systemd service
`dash-phone-relay` (user `dashphone`).

## Topology

- Phone → `wss://agentring.alvaschul.cloud/phone/ws` → Caddy
  `handle_path /phone/*` strips the prefix → relay `127.0.0.1:8791` (`/ws`,
  plus `GET /healthz`).
- Admin API `127.0.0.1:8792` — localhost only, **never proxied by Caddy**.
  Dash reaches it over SSH (`~/.local/bin/bigserver-ssh`).

## Protocol

Phone connects with headers `Authorization: Bearer <token>`, or for pairing
`X-Pair-Code: <6 digits>` + `X-Device: <model>`.

- Relay → phone: `{"type":"hello","paired":true}` (token auth),
  `{"type":"paired","token":"..."}` (after pairing approval),
  `{"type":"error","error":"unauthorized"}` + close (bad auth),
  `{"type":"cmd","id":"<uuid>","cmd":"<name>","args":{...}}`.
- Phone → relay: `{"type":"result","id":"...","ok":bool,"data":{...}}` or
  `{"type":"result","id":"...","ok":false,"error":"..."}`,
  `{"type":"status",...}` anytime.
- Allowed commands only (validated server-side): `ping`, `status`, `tap`,
  `swipe`, `long_press`, `type_text`, `key`, `launch_app`, `screenshot`,
  `ui_dump`, `click_text`, `notifications`, `push_file`.
- `POST /push` (admin, v1.1): `{filename, mime_type?, data_base64,
  timeout_s?}` → validated (basename, image/video extension + matching
  mime, magic bytes, ≤25 MiB; 400/413 on refusal) and forwarded as a
  `push_file` command; the app saves via MediaStore to
  `Pictures/DashPhone` and returns `{name, uri, size, mime_type,
  relative_path}`. Command log records `push_file` name+size only.

One phone connection at a time; a new authenticated connection replaces the
old. Pairing codes expire in 10 minutes, one pending connection per code,
pairing attempts rate-limited per IP (10 / 10 min). Only the token's SHA-256
hash is stored (`/opt/dash-phone-relay/state.json`, mode 600). Command log
`/opt/dash-phone-relay/commands.log` records timestamp/cmd/ok/duration only —
never args (typed text) or screenshot data; rotated at 1 MB × 3.

## Admin API (via SSH)

```sh
SSH=~/.local/bin/bigserver-ssh

# status: phone connected?, last status payload, pending pairings
$SSH 'curl -s http://127.0.0.1:8792/status'

# send a command, wait for the phone's result (timeout_s default 30, max 120;
# 504 on timeout, 503 if no phone, 400 if command not allowlisted)
$SSH 'curl -s -X POST http://127.0.0.1:8792/cmd -H "Content-Type: application/json" \
  -d "{\"cmd\":\"ping\",\"args\":{},\"timeout_s\":10}"'
$SSH 'curl -s -X POST http://127.0.0.1:8792/cmd -H "Content-Type: application/json" \
  -d "{\"cmd\":\"tap\",\"args\":{\"x\":540,\"y\":1200},\"timeout_s\":10}"'
$SSH 'curl -s -X POST http://127.0.0.1:8792/cmd -H "Content-Type: application/json" \
  -d "{\"cmd\":\"screenshot\",\"args\":{},\"timeout_s\":30}"'   # data.image_base64

# pairing: phone shows a 6-digit code; list pending, then approve
$SSH 'curl -s http://127.0.0.1:8792/pair/pending'
$SSH 'curl -s -X POST http://127.0.0.1:8792/pair/approve -H "Content-Type: application/json" \
  -d "{\"code\":\"123456\"}"'

# push a photo into the phone gallery (Pictures/DashPhone); python one-liner
# builds the JSON so the base64 never sits in shell history as a giant arg:
$SSH 'python3 -c "
import base64, json, urllib.request
data = open(\"/path/on/server/photo.jpg\", \"rb\").read()
body = json.dumps({\"filename\": \"photo.jpg\",
                   \"data_base64\": base64.b64encode(data).decode(),
                   \"timeout_s\": 180}).encode()
req = urllib.request.Request(\"http://127.0.0.1:8792/push\", data=body,
                             headers={\"Content-Type\": \"application/json\"})
print(urllib.request.urlopen(req, timeout=200).read().decode())
"'
# (photo must already be on the server — scp it there first, or generate the
#  JSON locally and POST it through the SSH tunnel the same way.)

# revoke: disconnect phone, clear stored token hash (phone must re-pair)
$SSH 'curl -s -X POST http://127.0.0.1:8792/token/revoke -d "{}"'
```

Approval flow: Alva opens the Dash Phone app, it connects with a fresh
6-digit code; Dash checks `/pair/pending` (device + code), confirms with
Alva, approves; the phone receives its token over the same connection and
stores it. The token value never appears in admin responses or logs.

## Service ops

```sh
$SSH 'systemctl status dash-phone-relay --no-pager'
$SSH 'journalctl -u dash-phone-relay -n 50 --no-pager'
$SSH 'tail -20 /opt/dash-phone-relay/commands.log'
```

Caddy: `/var/lib/omniroute/Caddyfile`, `agentring.alvaschul.cloud` block,
`handle_path /phone/* { reverse_proxy 127.0.0.1:8791 }` before the catch-all.
Caddy runs as the `omniroute` user's systemd user service; reload gracefully
(never hard-restart): validate with the caddy binary + env from
`/var/lib/omniroute/caddy.env`, then
`systemctl --user -M omniroute@ reload caddy`.

## Testing

`mock_phone.py` pairs fresh each run (no stored token, never prints one):

```sh
# WARNING: proof revokes any paired token — NEVER run it against the live
# relay while Alva's phone is paired. Use a throwaway local relay:
DASH_PHONE_DIR=$(mktemp -d) python3 relay.py &
python3 mock_phone.py proof --ws ws://127.0.0.1:8791/ws \
                            --admin http://127.0.0.1:8792
# 23 checks incl. push_file round-trip / rejections / PAUSE refusal;
# ends by revoking the mock token, leaving that relay unpaired
```
