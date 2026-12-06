# QunView permanent Android release key

QunView's release workflow signs APKs with one permanent Android keystore. The repository Actions secrets are:
- `QUNVIEW_KEYSTORE_PASSWORD`: the keystore password.
- `QUNVIEW_KEYSTORE_BASE64`: the complete Base64-encoded JKS file.

Never send either secret, the JKS file, or its Base64 contents in chat, issues, commits, or public files.

## One-time key setup

1. Confirm the repository Actions secret `QUNVIEW_KEYSTORE_PASSWORD` exists. Use the same strong password chosen when creating the key.
2. Run **Actions → Create encrypted QunView release key → Run workflow** once.
3. Download the `qunview-encrypted-release-key` artifact and keep it private. The artifact is retained for 90 days.
4. The downloaded artifact is an outer ZIP. Extract it to find `qunview-release-key-AES256.tar.gz.gpg`. This inner file is a GPG symmetric AES-256 encrypted tar archive, not a ZIP.
5. Decrypt the inner archive locally with the same `QUNVIEW_KEYSTORE_PASSWORD`. The archive contains the JKS and `QUNVIEW_KEYSTORE_BASE64.txt`.
6. Add the complete contents of `QUNVIEW_KEYSTORE_BASE64.txt` as the repository Actions secret named `QUNVIEW_KEYSTORE_BASE64`.
7. Keep a private offline backup of the JKS and store its password separately. Do not regenerate the key after any APK has been distributed.

The key-generation workflow creates the encrypted backup; it does not automatically configure the persistent Base64 repository secret. The repository owner must add that secret once. Do not paste the key or password into ChatGPT.

## Create a signed release APK

After both repository secrets are configured, open **Actions → Signed Android release APK → Run workflow** on `main` to build a signed test APK artifact without publishing a public release. Only after the two-device checklist and release review pass, publish by pushing a version tag beginning with `v`.

The workflow:
- checks both secrets are present;
- decodes the JKS on a temporary GitHub-hosted runner;
- verifies the `qunview-release` alias and password;
- builds and signs the release APK;
- verifies the APK signature with `apksigner`;
- uploads `qunview-signed-release-apk` for 90 days;
- publishes a GitHub Release only for a pushed `v*` tag, never for a manual workflow run;
- removes the temporary JKS from the runner.

If either secret is missing or invalid, signing fails. The workflow does not generate or replace the permanent key.

## Security and release readiness

- The encrypted Actions artifact expires after 90 days. It is not a permanent backup.
- GitHub-hosted runners temporarily handle the decoded key during signing; this means trusting GitHub Actions as the key-handling environment.
- Never publish the APK until the two-Android-device checklist in `DEPLOYMENT.md` has passed and the Play Protect warning has been reviewed.
- A successful CI build or signature check does not prove screen sharing, viewer approval, notifications, Accessibility controls, or WebRTC work on real phones.
