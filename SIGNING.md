# QuickPDF APK signing

QuickPDF debug APKs distributed from GitHub Actions use one persistent PKCS#12 signing identity. The keystore is deliberately not stored in this repository.

## Required repository Actions secrets

- `ANDROID_KEYSTORE_BASE64` — Base64-encoded `quickpdf-release.p12`
- `ANDROID_KEYSTORE_PASSWORD` — PKCS#12 store password
- `ANDROID_KEY_ALIAS` — `quickpdf`
- `ANDROID_KEY_PASSWORD` — key password (same as the PKCS#12 store password)

Configure these under **Settings → Secrets and variables → Actions** before running the build workflow.

## Certificate fingerprint

SHA-256: `A5:E8:C0:ED:0F:42:DD:BF:BB:5E:14:C3:4A:04:89:02:EB:0F:A1:2C:90:F7:BB:CD:4A:95:4F:83:81:B1:A0:C3`

Keep at least two secure backups of the `.p12` keystore and its password. Anyone who obtains both can sign updates as QuickPDF. Never commit the keystore or passwords.

The first release signed with this permanent key cannot update installations signed by the previous ephemeral GitHub Actions debug keys. Those installations need one final uninstall/reinstall. Subsequent builds using this key can update in place.