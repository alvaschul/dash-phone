# Dash Phone — install guide for Alva

One action per step. ~5 minutes. You can stop Dash anytime with the big red PAUSE button in the app.

## Updating to v1.1 (already paired)
1. Download `dash-phone-v1.1.apk` (Dash sends it in chat) and tap it.
2. It installs **over** v1 — same signing key, so no uninstall, no
   re-pairing, and permissions/token/paused state all persist.
3. Open the app: new liquid-glass UI, status should show Connected.
   (Screen capture may ask again only if the phone rebooted — normal.)
   v1.1 also lets Dash push photos into your gallery
   (`Pictures/DashPhone`) so they appear in the Facebook photo picker.

## Fresh install
1. Download the APK (Dash sends it in chat) and tap it.
2. Android will warn it's not from the Play Store → tap **More details → Install anyway** (wording varies on Infinix/XOS). If asked, allow "install unknown apps" for your browser/file manager, then go back and tap the APK again.
3. Open **Dash Phone**.

## Pair with Dash (no token to type)
4. Tap **PAIR**. The app shows a 6-digit code and connects to the relay.
5. Tell Dash the code in chat. Dash approves it on the server; the app receives its token automatically and shows **Connected**. (Code expires in 10 minutes — tap PAIR again for a fresh one.)
   - Relay URL is prefilled: `wss://agentring.alvaschul.cloud/phone/ws` — don't change it.

## Grant permissions (buttons in the app jump to the right screen)
6. **Accessibility** (needed for tap/swipe/type/read screen): tap the Accessibility button → Installed apps → **Dash Phone** → turn ON → Allow.
7. **Screen capture** (needed for screenshots): tap the Screen capture button → **Start now**. Android asks this again after every reboot — that's normal, one tap.
8. **Notifications** (optional, lets Dash read your notifications): tap the Notification access button → Dash Phone → Allow.
9. **Battery unrestricted** (stops Infinix killing it): tap the Battery button → Allow. Also in Settings → Apps → Dash Phone → Battery, set **Unrestricted** if XOS shows the option; and allow Auto-start for Dash Phone if XOS offers it (Settings → Apps → Auto-start / Phone Master).

## Verify
10. App status shows **Connected**, and a persistent "Dash Phone" notification sits in your shade showing the state. Tell Dash "ping my phone" — Dash sends ping → screenshot → a test tap, and you watch it happen. Every command Dash sends appears in the app's log with a timestamp.

## The kill switch
- **PAUSE** (big red button): instantly refuses every command except status. Dash sees "paused". Tap RESUME to allow again.
- Closing/killing the app or turning off Accessibility also stops everything.
- Dash can revoke the pairing server-side anytime; then the app must re-pair.

## Honest limits
- Cannot bypass your lock screen PIN/fingerprint. If the phone is locked, Dash can see little and do less.
- Banking/finance apps often block screenshots and accessibility — Dash will get errors there, not workarounds.
- Screenshot permission must be re-granted after each reboot (Android rule).
- Infinix/XOS battery management may still kill the background service occasionally; opening the app revives it. Battery-unrestricted + auto-start minimize this.
- Only one phone can be paired at a time; pairing a new one replaces the old.
- Dash can only run the fixed command set: ping, status, tap, swipe, long-press, type text, back/home/recents/notifications/enter, launch app, screenshot, read screen structure, click by text, read notifications, and (v1.1) push an image/video into `Pictures/DashPhone`. No shell, no other files, no silent installs.
