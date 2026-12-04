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
- [ ] Request remote assistance; confirm it remains disabled until the sender separately approves it.
- [ ] Verify Back, Home, tap, and swipe only work after remote-assistance approval.
- [ ] Disable remote assistance from the sender notification and verify commands stop immediately.
- [ ] Stop screen sharing from the persistent Android notification and verify the viewer loses the stream.
- [ ] Repeat with the sender app backgrounded, screen locked/unlocked, and viewer browser closed/reopened.
- [ ] Test a Wi-Fi-to-mobile-data or other network change and reconnect behavior.
- [ ] Test on a network where direct peer-to-peer WebRTC is blocked; verify QunView reports that a direct connection could not be established. The free-only release remains STUN-only and does not add TURN or paid relay services.
- [ ] Disable the QunView Accessibility service in Android Settings and verify remote commands are revoked.

Do not mark the release ready based on CI or APK creation alone.

## Signed Android release APK

The Android build check also runs a signed-release preflight with a temporary, disposable CI key. It verifies that the Release variant builds and that Android's APK signature verifier accepts it. The temporary key is deleted and the resulting Release APK is not uploaded; this does not replace the permanent release keystore or verify its identity.

The signed release workflow is available under GitHub Actions as **Signed Android release APK**. It can be started manually or by pushing a version tag beginning with `v`. Before running it, create a release keystore and keep a secure offline backup. The [Android-only Codespaces guide](RELEASE_SIGNING_ANDROID.md) provides a no-Termux path. Never commit the keystore or its passwords to this repository.

### Current one-time signing setup

The current repository uses the **Create encrypted QunView release key** workflow; do not follow older instructions that ask for four separate signing secrets.

1. In GitHub, open **Settings → Secrets and variables → Actions** and add only `QUNVIEW_KEYSTORE_PASSWORD` with a strong, unique password. Keep a secure offline copy of that password.
2. Open **Actions → Create encrypted QunView release key → Run workflow** on `main`.
3. Confirm the `create-key` job succeeds and creates the `qunview-encrypted-release-key` artifact.
4. Download and securely retain the encrypted artifact before its 7-day GitHub Actions retention expires. Do not share the artifact or password.
5. Open **Actions → Signed Android release APK → Run workflow**. It finds the latest successful key-generation artifact, decrypts it on the runner, signs the APK, verifies the signature, uploads the APK artifact, and publishes a GitHub Release download.

The key alias is `qunview-release`; the key password and keystore password are both the value in `QUNVIEW_KEYSTORE_PASSWORD`. Never regenerate the key after using it to sign a distributed APK: a different key cannot update an installation signed by the original key.

**Repeat-release limitation:** the current signing workflow retrieves the key from a GitHub Actions artifact with only 7-day retention. An offline backup is important, but the workflow does not currently restore that backup automatically. Therefore, long-term repeat signing is not yet solved after the artifact expires. Do not distribute a public release until durable, tested key recovery/storage is in place.

## Live deployment smoke check

After the Render services are deployed, run the GitHub Actions workflow **Live deployment smoke check** manually. It retries the signaling health endpoint and verifies the hosted viewer page. A successful smoke check verifies that both public web endpoints respond; it does not prove that WebRTC connects between two phones or that Android capture/notifications behave correctly.

## Protecting the main branch

The repository has no confirmed active protection rule for `main`. In GitHub, open Settings → Branches → Add branch protection rule (or Settings → Rules → Rulesets → New branch ruleset) and target `main`. Enable **Require a pull request before merging**, **Require status checks to pass before merging**, and **Block force pushes**. Select the exact job checks `signaling-tests` and `debug-apk` as required checks, then save and verify the rule is active. The workflows run on every pull request so these checks are available even for documentation-only changes. Do not require an approval count that prevents the repository owner from merging their own changes if no second reviewer is available.
