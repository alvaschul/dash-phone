# Dash Phone — wire protocol v1.1

Shared contract between the Android app (`cloud.alvaschul.dashphone`, this
folder) and the relay. The phone always dials out; nothing listens on the
phone. Transport is a single WebSocket (RFC 6455) carrying JSON text frames.

## Connection

- Default relay URL (editable in the app):
  `wss://agentring.alvaschul.cloud/phone/ws`
- Authenticated connect header: `Authorization: Bearer <token>`
- Pairing connect headers (when the user taps **Pair** in the app):
  `X-Pair-Code: <6 digits>` and `X-Device: <Build.MODEL>`.
  The app shows the code; the relay holds the pairing connection open for
  up to 10 minutes while the code is confirmed on the Dash side.
- Auto-reconnect with backoff (2 s, doubling, 60 s cap) whenever a token is
  stored (or a pairing code is pending). URL/token changes reconnect
  immediately. Ping frames are answered with pong; fragmented messages are
  reassembled.

## Relay → phone messages

```json
{"type":"hello","paired":true}
{"type":"paired","token":"<token>"}
{"type":"error","error":"..."}
{"type":"cmd","id":"<uuid>","cmd":"<name>","args":{...}}
```

- `hello` — authenticated session is live. The phone replies with a
  `status` message.
- `paired` — pairing succeeded. The phone stores `token` in app-private
  storage, drops the pairing connection, and reconnects with
  `Authorization: Bearer <token>`.
- `error` — fatal for this connection; the phone logs it and closes
  (then reconnects on backoff if it has a token / pending pair code).
- `cmd` — run one command from the fixed set below.

## Phone → relay messages

```json
{"type":"result","id":"<uuid>","ok":true,"data":{...}}
{"type":"result","id":"<uuid>","ok":false,"error":"..."}
{"type":"status","paused":false,"accessibility":true,
 "screenshot_ready":true,"notifications":true,"battery":87,
 "model":"...","android":"13"}
```

- `result` — exactly one per `cmd`, echoing its `id`.
- `status` — sent on connect (after `hello`) and whenever state changes
  (pause toggled, accessibility/notification listener connected or lost,
  screen-capture grant gained or ended). `battery` is percent, `-1` if
  unknown. `screenshot_ready` is false until the user grants screen
  capture, and again after each reboot until re-granted (Android rule:
  one MediaProjection consent per boot).

## Pause (kill switch)

When the user pauses in the app (persisted across reboot, shown in the
persistent notification and in `status`), every command except `status`
is refused immediately with `{"ok":false,"error":"paused"}`.

## Commands (fixed set — nothing else exists)

No shell, no arbitrary intents, no file access beyond `push_file` into
`Pictures/DashPhone`. Unknown commands return
`ok:false, error:"unknown command: …"`.

File push entry point (Dash side, admin API): `POST /push` with
`{filename, mime_type?, data_base64, timeout_s?}` — mime is derived from
the extension when omitted. The relay validates (400 bad name/mime/content,
413 over 25 MiB), forwards as a `push_file` command, and returns the
phone's result. Message-size caps on both ends are 40 MiB to fit a 25 MiB
file as base64 JSON.

| cmd | args | result `data` | notes |
|---|---|---|---|
| `ping` | — | `{pong:true, time:<epoch ms>}` | |
| `status` | — | status fields (as above, without `type`) | only command allowed while paused |
| `tap` | `{x, y}` | `{}` | screen pixels; accessibility gesture |
| `swipe` | `{x1, y1, x2, y2, duration_ms?}` | `{}` | default 300 ms, clamped 1–10000 |
| `long_press` | `{x, y, duration_ms?}` | `{}` | default 600 ms |
| `type_text` | `{text}` | `{}` | sets text on the focused editable node; error if none |
| `key` | `{name}` | `{}` | `back` \| `home` \| `recents` \| `notifications` \| `enter` (IME enter on focused field) |
| `launch_app` | `{package}` | `{launched:"<package>"}` | `getLaunchIntentForPackage` only; error if not launchable |
| `screenshot` | — | `{image_base64, format:"jpeg", width, height}` | base64 JPEG, max width 1080, quality ~70; error `"needs screen-capture grant"` if consent missing |
| `ui_dump` | — | `{tree, nodes, truncated}` | node: `text, content_desc, bounds [l,t,r,b], clickable, editable, class, package, children`; capped at depth 30 / 600 nodes, text truncated at 300 chars |
| `click_text` | `{text}` | `{matched_text, matched_desc, bounds}` | first node whose text/content-desc contains `text` (case-insensitive); clicks it or its clickable ancestor, else taps its centre; error if not found |
| `notifications` | — | `{notifications:[{package,title,text,time}], count}` | active notifications, max 50, text truncated at 500 chars; error if listener not granted |
| `push_file` | `{filename, mime_type, size, data_base64}` | `{name, uri, size, mime_type, relative_path}` | v1.1: save image/video to gallery `Pictures/DashPhone` via MediaStore; ≤25 MiB; jpg/jpeg/png/webp/gif/mp4/mov/webm only; basename only; mime must match extension; relay also magic-checks content; refused while paused like every non-status command |

Gesture/type/tree commands error with
`"accessibility service not enabled"` when the accessibility service is
off. Coordinates are raw display pixels (use `ui_dump` bounds /
`screenshot` size to aim).

## App-side facts the relay can rely on

- Package `cloud.alvaschul.dashphone`, versionName `1.1` (versionCode 2), minSdk 26,
  targetSdk 34.
- Permissions: `INTERNET`, `FOREGROUND_SERVICE`,
  `FOREGROUND_SERVICE_DATA_SYNC`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`
  (required by Android 14 before `createVirtualDisplay`),
  `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`,
  `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. No contacts/SMS/location/storage
  (MediaStore insert of own media needs no storage permission on Android 10+;
  `push_file` errors truthfully below that).
- A persistent foreground-service notification always shows
  connected / paused / disconnected.
- The token lives only in app-private storage; it is never logged.
- UI (v1.1): Jetpack Compose + Material3 liquid glass — AGSL aurora shader
  (API 33+, gradient-blob fallback below), Haze backdrop blur through the
  panels, tilt-reactive specular rims, spring motion, reduced-motion and
  backgrounding respected. Control logic unchanged.
