# QuickPDF APK signing

QuickPDF debug APKs distributed from GitHub Actions use one persistent PKCS#12 signing identity. The keystore is deliberately not stored in this repository.

## Required repository Actions secrets

- `ANDROID_KEYSTORE_BASE64` — Base64-encoded `quickpdf-release.p12`
- `ANDROID_KEYSTORE_PASSWORD` — PKCS#12 store password
- `ANDROID_KEY_ALIAS` — `quickpdf`
- `ANDROID_KEY_PASSWORD` — key password (same as the PKCS#12 store password)

Configure these under **Settings → Secrets and variables → Actions** before running the build workflow.

## Certificate fingerprint

SHA-256: `50:20:40:B2:BA:DF:4F:6F:80:71:40:ED:B9:52:FE:80:20:E1:8E:EC:3C:C5:9E:81:8B:C3:1B:02:57:4D:66:37`

Keep at least two secure backups of the `.p12` keystore and its password. Anyone who obtains both can sign updates as QuickPDF. Never commit the keystore or passwords.

The first release signed with this permanent key cannot update installations signed by the previous ephemeral GitHub Actions debug keys. Those installations need one final uninstall/reinstall. Subsequent builds using this key can update in place.