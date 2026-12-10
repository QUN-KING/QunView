# QunView permanent Android release key

QunView signs release APKs with one permanent Android keystore. The repository Actions secret required for signing is:
- `QUNVIEW_KEYSTORE_PASSWORD`: the keystore password.

If `QUNVIEW_KEYSTORE_BASE64` is configured, the release workflow uses it directly. If it is absent, the workflow restores the existing encrypted backup artifact (ID `15865334627`) from GitHub Actions and decrypts it inside the temporary GitHub-hosted runner using `QUNVIEW_KEYSTORE_PASSWORD`. This avoids manually copying the Base64 key into another repository secret.

Never send the password, JKS file, or Base64 contents in chat, issues, commits, or public files.

## One-time key setup

1. Confirm the repository Actions secret `QUNVIEW_KEYSTORE_PASSWORD` exists and is the same strong password used when the permanent key was created.
2. The existing encrypted artifact is named `qunview-encrypted-release-key`. Its outer ZIP contains `qunview-release-key-AES256.tar.gz.gpg`, an AES-256 GPG encrypted tar archive.
3. Keep a private offline backup of the JKS and store its password separately. Do not regenerate the key after any APK has been distributed.
4. The encrypted artifact is retained for 90 days. If it expires, create and safely archive a new encrypted backup before it is needed.

## Create a signed release APK

Open **Actions → Signed Android release APK → Run workflow** on `main` to build a signed test APK artifact without publishing a public release.

The workflow:
- checks `QUNVIEW_KEYSTORE_PASSWORD`;
- restores the permanent JKS from `QUNVIEW_KEYSTORE_BASE64` when configured, otherwise downloads and decrypts the existing encrypted backup artifact;
- validates the `qunview-release` alias and password;
- builds and signs the release APK;
- verifies the APK signature with `apksigner`;
- uploads `qunview-signed-release-apk` for 90 days;
- publishes a GitHub Release only for a pushed `v*` tag, never for a manual workflow run;
- removes temporary signing material from the runner.

If the password is missing or invalid, signing fails. The workflow does not generate or replace the permanent key.

## Security and release readiness

- GitHub-hosted runners temporarily handle the decoded key during signing; this means trusting GitHub Actions as the key-handling environment.
- Never publish the APK until the two-Android-device checklist in `DEPLOYMENT.md` has passed and the Play Protect warning has been reviewed.
- A successful CI build or signature check does not prove screen sharing, viewer approval, notifications, Accessibility controls, or WebRTC work on real phones.
