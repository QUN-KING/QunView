# QunView

QunView is an Android screen-sharing and optional remote-assistance project.

## Main behavior

- The Android owner starts sharing and approves Android's system screen-capture prompt.
- The owner approves each viewer separately; each viewer gets an independent WebRTC connection and can be denied or disconnected without affecting other viewers.
- The signaling service initially allows up to four concurrent viewers per session (configurable up to eight); actual performance depends on the phone's upload bandwidth, CPU, battery and network.
- There is no fixed active-session duration cap. Sender heartbeats refresh the session while sharing is connected; the 30-minute timeout is inactivity cleanup for disconnected sessions, not a 30-minute sharing limit.
- Remote controls (Back, Home, tap, swipe) require the owner's one-time Android Accessibility enablement. Approving a viewer also permits that approved viewer to use those controls; no second per-viewer control prompt is shown. If Accessibility is off, that viewer is view-only.
- The owner can stop sharing from the persistent Android notification or the app.
- QunView keeps a local audit history. Android-reported foreground app activity for the last 7 days is available only after the owner explicitly enables Usage Access; Android may omit protected/system events.
- Screen recording is off by default. The owner can explicitly start or stop a local MP4 recording from the app; a visible foreground notification indicates when it is active. Videos stay on the phone and are listed in History for playback or deletion.
- Remote control supports multiple independently approved viewers. Commands from all approved viewers are serialized in a shared FIFO queue so gestures do not execute simultaneously; revoking a viewer removes that viewer's pending commands.
- Optional audio is sent live only after the owner chooses **Allow audio** for that session and grants Android's `RECORD_AUDIO` permission; choosing **Screen only** keeps audio off. When Android permits it, viewers can hear both the phone microphone and supported app/game playback audio. QunView does not record or save audio.
- Internal playback capture uses Android MediaProjection and is limited to supported media/game audio usages and source apps that allow capture. Protected or opted-out app audio cannot be captured; if playback capture is unavailable, screen and microphone sharing can continue.
- The viewer invite link is stable for the lifetime of the app's local QunView identity. A separate random owner-authentication secret stays in Android private app storage and is never included in the invite URL; the public owner ID is derived from that secret, preventing a viewer-link holder from claiming the owner's identity. The first app update containing this protection creates a new owner identity/link once. Clearing app data or reinstalling the app creates a new identity.
- A temporary sender signaling interruption can recover without asking the same still-connected viewer to request viewing permission again. A new viewer socket needs fresh approval.
- A viewer's viewing approval is retained only for that same connected viewer socket during a temporary sender signaling interruption; new viewer connections require fresh owner approval.

Android may require a fresh screen-capture approval after the capture service/process stops or the phone restarts. QunView cannot silently bypass that Android security requirement.

## Free deployment

The included Render blueprint uses free service plans. Free hosting may sleep while idle, so initial connections can be delayed. Networking is permanently STUN-only in this free-only plan; no TURN provider, paid relay, or billing integration is included. Some restrictive networks may not establish a direct WebRTC connection.

## Build and test

- Android lint, unit tests, debug APK build, and a signed-release preflight using a disposable CI-only key: GitHub Actions workflow `Android build check`.
- The preflight verifies that the Release variant builds and its APK signature is valid; its temporary key is deleted and no release APK is published from that step.
- Signaling and viewer checks: GitHub Actions workflow `Signaling tests`.
- CI success confirms automated checks and APK compilation, not real-device operation or the final permanent signing key.

See [DEPLOYMENT.md](DEPLOYMENT.md) for setup and the two-Android-device release checklist. The [permanent Android signing guide](RELEASE_SIGNING_ANDROID.md) explains the one-time encrypted-key backup and the required repository secrets for signed releases. Do not call the app release-ready until the physical-device checklist has been performed.
