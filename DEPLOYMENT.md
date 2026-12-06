# QunView deployment guide

This repository contains two separate deployable parts:

1. `signaling/` — Node.js WebSocket signaling service.
2. `viewer/` — static browser viewer website.

## 1. Signaling service

A Render blueprint is included in `render.yaml`. Connect this repository to Render and create the service from the blueprint. The service health endpoint is `/health`.

After deployment, copy the public service hostname and use its secure WebSocket URL:

`wss://YOUR-SERVICE-HOST`

Important: a free hosting instance may sleep when idle, so the first connection can be delayed. WebRTC video travels peer-to-peer when possible; the signaling service only exchanges connection messages.

## 2. Viewer website

Deploy the `viewer/` directory as a static site using a static hosting provider that supports HTTPS. Copy its public HTTPS base URL.

## 3. Configure the Android sender

In `android/app/src/main/java/com/qunking/qunview/WebRtcScreenStreamer.kt`, replace:

- `SIGNALING_URL` with the deployed `wss://` URL.
- `VIEWER_BASE_URL` with the deployed viewer `https://` URL.
- In `viewer/viewer.js`, set its fixed `signalingUrl` constant to the same trusted `wss://` host. The viewer intentionally does not accept a signaling host from the share link, so a crafted link cannot redirect the private viewer token to an attacker-controlled WebSocket server.

Then build and test the Android app.

## 4. Important before public use

- The included free deployment uses Google STUN only. No paid TURN provider or billing credentials are configured. Direct peer-to-peer video works on many networks, but some restrictive networks require a TURN relay and may not connect in this free-only setup. Do not enable a service that can incur charges; if a genuinely no-cost TURN option is not available, treat those networks as unsupported rather than risking a bill.
- The signaling service uses random private session/viewer/resume tokens, timing-safe token comparison, a viewer-origin allowlist, a 64 KB WebSocket payload limit, an 80-message-per-10-second per-socket limit, a 60-connection-per-minute per-client-IP handshake limit, and a 10-session-per-10-minute per-client-IP creation limit. The IP limits use Cloudflare’s `CF-Connecting-IP` header only when `TRUST_CF_CONNECTING_IP=true`; otherwise the server falls back to the direct peer address. The Render blueprint enables this setting because Render routes public traffic through Cloudflare. These in-memory limits apply per running instance and are not a substitute for a distributed limiter when scaling to multiple instances.
- Use only HTTPS/WSS. Do not put long-lived secrets in the Android app or viewer URL.
- Verify Android MediaProjection consent, foreground notification behavior, stop/revoke handling, and app uninstall behavior on real devices.
- Do not treat a successful APK build as proof that live screen sharing works. Test on two separate Android phones and different networks.
- If audio is enabled, verify the per-session **Allow audio / Screen only** choice, Android RECORD_AUDIO permission, live microphone and internal playback audio on the viewer, denial behavior, and that ending sharing stops both captures. Internal playback capture is limited by Android: only media/game usages from apps that permit capture can be heard; protected or opted-out app audio remains unavailable. Audio is streamed live and is not recorded or saved.

QunView does not record or save screen video. Optional remote assistance (Back, Home, tap, and swipe) is supported only when the device owner separately enables the QunView Accessibility service in Android settings. Screen viewing does not require enabling remote assistance.

## Consent and operational notes

- Android MediaProjection consent is shown for each new capture session; it cannot be silently reused for a new session.
- While the same viewer WebSocket remains connected, a temporary sender signaling interruption can recover without restarting screen capture or asking for viewing approval again. If the viewer browser connection itself closes and rejoins, the owner must approve that new viewer connection.
- The sender receives a single Allow/Deny notification for a pending viewer request and a separate ongoing Stop sharing notification.
- Android notification permission, channel settings, Do Not Disturb, and manufacturer battery restrictions can affect notification delivery.
- The free-only configuration is STUN-only. Network compatibility is therefore not guaranteed on mobile carriers, corporate Wi-Fi, VPNs, or firewalls that block direct peer-to-peer WebRTC. Do not configure a provider with usage-based or possible overage charges.
- Do not distribute as production-ready until two-device testing covers approval, denial, background notifications, stop, reconnect, and optional remote assistance.

## Two-device release checklist

Complete this checklist on two physical Android phones before calling a release ready. Record the Android version and device model for each phone.

- [ ] Install the same newly built APK on the sender phone; open the viewer URL on the second phone.
- [ ] Start a share and verify Android displays its system MediaProjection consent prompt.
- [ ] Request to view from the viewer phone; verify the sender can Allow and Deny independently.
- [ ] Deny once and confirm no screen frames are shown; request again and Allow.
- [ ] Confirm the viewer sees the live screen only after the sender allows it.
- [ ] Approve at least two viewers in the same session with Remote Assistance enabled; verify both approved viewers can send remote commands.
- [ ] Send overlapping tap and swipe commands from both viewers; verify commands execute one at a time without gesture overlap.
- [ ] Revoke one viewer while commands are pending; verify that viewer's queued commands are discarded while the other approved viewer remains authorized.
- [ ] Start a session with **Allow audio**; play media in an app that permits playback capture and verify the viewer hears it, then speak near the sender phone and verify microphone audio too. Tap the viewer page once if browser autoplay policy requires a gesture. Test an app that blocks capture and verify QunView continues sharing video without claiming protected audio is available.
- [ ] Start a session with Remote Assistance enabled and Accessibility active; verify the viewer's controls become available only after the owner approves that viewer request (the notification explicitly warns that approval also permits Back, Home, Tap and Swipe).
- [ ] Start a separate session with Remote Assistance disabled; verify the approved viewer remains view-only and cannot execute Back, Home, tap, or swipe.
- [ ] While sharing, turn off Remote Assistance or disable the Accessibility service and verify remote commands are revoked immediately.
- [ ] Stop screen sharing from the persistent Android notification and verify the viewer loses the stream.
- [ ] Repeat with the sender app backgrounded, screen locked/unlocked, and viewer browser closed/reopened.
- [ ] Test a Wi-Fi-to-mobile-data or other network change and reconnect behavior.
- [ ] Force the sender's signaling connection to reconnect while an approved viewer stays connected; verify the viewer receives a fresh offer and video resumes without another approval prompt.
- [ ] Repeat with a viewer that was not approved before the reconnect; verify the owner must still approve that viewer.
- [ ] Test on a network where direct peer-to-peer WebRTC is blocked; verify QunView reports that a direct connection could not be established. The free-only release remains STUN-only and does not add TURN or paid relay services.
- [ ] Disable the QunView Accessibility service in Android Settings and verify remote commands are revoked.

Do not mark the release ready based on CI or APK creation alone.

## Permanent Android signing key

The signed-release workflow now reads the permanent JKS key from two repository Actions secrets:

- `QUNVIEW_KEYSTORE_PASSWORD` — strong unique password.
- `QUNVIEW_KEYSTORE_BASE64` — Base64 text of the permanent `qunview-release.jks` file.

The workflow decodes the key on its temporary runner, verifies the alias `qunview-release`, signs the APK, verifies the signature, and deletes the temporary JKS file. The key is no longer fetched from a 90-day Actions artifact during each release. The Base64 secret is persistent until the repository owner changes it.

### One-time setup

1. Add `QUNVIEW_KEYSTORE_PASSWORD` in GitHub **Settings → Secrets and variables → Actions**.
2. Run **Actions → Create encrypted QunView release key → Run workflow** once.
3. Download the `qunview-encrypted-release-key` artifact immediately and keep it private. It is an AES-256 GPG-encrypted backup; it expires after 90 days.
4. Decrypt the backup locally using the same password. From the extracted archive, copy the complete contents of `QUNVIEW_KEYSTORE_BASE64.txt`.
5. Add that complete Base64 text as repository secret `QUNVIEW_KEYSTORE_BASE64`. Never paste the JKS or Base64 text into chat, issues, commits, or public files.
6. Keep a second encrypted offline backup of the JKS and the password stored separately. Do not regenerate the key after any APK has been signed for distribution.

The GitHub release workflow checks both secrets and validates the keystore alias before building. It does not create or replace the signing key. If either secret is missing or incorrect, signing fails safely.

The encrypted artifact is only a backup; it is not required by later signed APK builds once the persistent Base64 secret has been configured. Do not distribute publicly until the two-device checklist and Play Protect review are complete.

## Signed Android release APK

After the one-time signing setup, run **Actions → Signed Android release APK → Run workflow** on `main` to create a signed test APK artifact (90-day retention) without publishing it publicly. Only after the two-device checklist and Play Protect review pass, push a version tag beginning with `v` to publish a GitHub Release. The workflow signs with the permanent key and verifies the APK signature in both cases.

## Live deployment smoke check

After the Render services are deployed, run the GitHub Actions workflow **Live deployment smoke check** manually. It retries the signaling health endpoint and verifies the hosted viewer page. A successful smoke check verifies that both public web endpoints respond; it does not prove that WebRTC connects between two phones or that Android capture/notifications behave correctly.

## Protecting the main branch

The repository currently has no confirmed active protection rule for `main`. In GitHub, open Settings → Branches → Add branch protection rule (or Settings → Rules → Rulesets → New branch ruleset) and target `main`. Enable **Require a pull request before merging**, **Require status checks to pass before merging**, and **Block force pushes**. Select the exact job checks `signaling-tests` and `debug-apk` as required checks, then save and verify the rule is active. The workflows run on every pull request so these checks are available even for documentation-only changes. Do not require an approval count that prevents the repository owner from merging their own changes if no second reviewer is available.


## Stable owner invite link

QunView stores a random owner ID and viewer-link token in the Android app's private preferences. The signaling service maps that owner ID to the currently active session. The same private viewer URL can therefore be reused across later sharing sessions without provisioning a database. A separate random owner-authentication secret is stored only in Android private app preferences and is sent only by the owner app over WSS; it is never placed in the viewer URL. The public owner ID is derived from that secret, so possession of the viewer URL alone cannot create a new owner session. The first app update adding this protection creates a new owner identity and invite link once. It does not keep the screen online when sharing is stopped, and viewers still require owner approval for every session. Clearing app data or reinstalling the app resets the identity and link. The signaling service's active session map remains in memory, so viewers wait/retry while the owner is not sharing or while the service restarts.
