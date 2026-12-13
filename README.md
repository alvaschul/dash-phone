# Dash Phone

A companion Android app + relay that lets Dash (Alva's personal AI agent)
drive Alva's own phone — tap, swipe, type, screenshot, read the screen —
through a fixed, auditable command set. Built 2026-12-13; first real task
was switching Facebook to the "Nara wears" Page profile and scheduling
posts from the phone app.

![Dash Phone v1.1 main screen](main-screen-render-v1.1.png)

## Architecture

```
Dash ──SSH──▶ relay admin API (127.0.0.1:8792, localhost only)
                    │
              relay (Python stdlib, RFC 6455 WebSocket)
                    │  WSS, token-authenticated
              phone dials out — nothing listens on the phone
                    │
              Dash Phone APK (accessibility service + MediaProjection)
```

- **APK** (`android/`, package `cloud.alvaschul.dashphone`, minSdk 26,
  targetSdk 34): Jetpack Compose + Material3 liquid-glass UI (AGSL aurora
  shader, Haze backdrop blur, spring motion). Accessibility service for
  gestures/UI tree, MediaProjection for screenshots, foreground service
  holding the outbound WSS connection, persistent notification showing
  connection state, in-app command log (last 50).
- **Relay** (`relay/`): single-file Python stdlib WebSocket relay. The
  phone port sits behind Caddy (WSS); the admin API binds localhost only
  and is reachable solely via SSH. Token is stored as a SHA-256 hash;
  command log records name/outcome/duration only — never typed text or
  screenshots.

## Safety model

- **Fixed command set, nothing else exists:** `ping`, `status`, `tap`,
  `swipe`, `long_press`, `type_text`, `key` (back/home/recents/
  notifications/enter), `launch_app`, `screenshot`, `ui_dump`,
  `click_text`, `notifications`, `push_file` (image/video into
  `Pictures/DashPhone`, ≤25 MiB, validated both sides). No shell, no
  arbitrary intents, no general file access. See [PROTOCOL.md](PROTOCOL.md).
- **PAUSE kill switch:** big red button in the app instantly refuses
  every command except `status`; persisted, visible in the app and the
  persistent notification.
- **Pairing without token typing:** app shows a 6-digit code, the owner
  approves it on the relay admin side, token is delivered over that
  connection and stored app-private. Pairing can be revoked server-side.
- **Transparency:** every command appears in the app's log with a
  timestamp; the foreground notification always shows
  connected/paused/disconnected.
- Minimal permissions (7): internet, foreground service (+ data-sync and
  media-projection types), notifications, boot completed, ignore battery
  optimizations. No contacts/SMS/location/storage.

## Install

Grab the APK from [Releases](../../releases) and follow
[INSTALL.md](INSTALL.md) — sideload, pair with the 6-digit code, grant
accessibility + screen capture, set battery unrestricted.

## Build

Android app (Gradle wrapper included; JDK 17 + Android SDK 34):

```sh
cd android
./gradlew assembleRelease   # unsigned unless signing props are provided
```

Signing is conditional: provide `DASH_PHONE_KEYSTORE`,
`DASH_PHONE_KEYSTORE_PASSWORD`, `DASH_PHONE_KEY_ALIAS`,
`DASH_PHONE_KEY_PASSWORD` (env or `gradle.properties`, never committed)
to produce a signed APK; without them the build is unsigned and you sign
with `apksigner` yourself. `android/build.sh` is the original
dependency-free v1 build path (aapt2 → javac → d8 → zipalign).

Relay: `relay/relay.py` is stdlib-only Python 3; `relay/README.md`
covers deployment (systemd unit in `relay/dash-phone-relay.service`,
Caddy `handle_path` for the phone WebSocket). `relay/mock_phone.py` is
the protocol test suite — run it against a throwaway relay, never a
live paired one (it revokes pairing).

## Honest limits

- Cannot bypass the lock screen PIN/fingerprint.
- Banking/finance apps often block screenshots and accessibility —
  commands error there; there are no workarounds.
- Screen-capture consent must be re-granted after each reboot
  (Android rule).
- Aggressive OEM battery managers (e.g. Infinix XOS) may kill the
  background service occasionally; opening the app revives it.
- One paired phone at a time; a new pairing replaces the old.
- This is personal infrastructure for one owner and one agent, not a
  general remote-control product. If you fork it, keep the fixed
  command set and the kill switch.

## License

MIT — see [LICENSE](LICENSE).
