# Spool Release Engineering

Spool's release signing and update-feed publishing are gated on GitHub (`https://github.com/PABLO-EXT0/Spool`) so unsigned builds or unreviewed commits cannot push updates to users.

> [!IMPORTANT]
> Never commit, paste, or document private signing keys, keystores, or passwords anywhere in the repository or docs.

## Protected GitHub Configuration

### `release` Environment

All signing secrets live exclusively in the protected `release` GitHub Actions environment:
- **Required reviewer**: `PABLO-EXT0`
- **Admin bypass**: disabled (`can_admins_bypass: false`)
- **Branch policy**: `main` only

### Locked `update feed` Ruleset (`refs/heads/feed`)

The update manifest branch `refs/heads/feed` is protected by the `update feed` ruleset:
- Restricted rules: `creation`, `update`, `deletion`, `non_fast_forward`
- Bypass actor: dedicated **DeployKey** (`FEED_DEPLOY_KEY`) only

## Environment-Scoped Secrets

The following 7 secrets are configured inside the `release` environment:

| Secret Name | Purpose |
|---|---|
| `TAURI_SIGNING_PRIVATE_KEY` | Independent Ed25519 private key for signing desktop Tauri updater artifacts |
| `TAURI_SIGNING_PRIVATE_KEY_PASSWORD` | Passphrase protecting `TAURI_SIGNING_PRIVATE_KEY` |
| `ANDROID_KEYSTORE_BASE64` | Base64-encoded independent RSA-4096 PKCS12 Android release keystore |
| `ANDROID_KEYSTORE_PASSWORD` | Store password for the Android PKCS12 keystore |
| `ANDROID_KEY_ALIAS` | Key alias inside the keystore (`spool-release`) |
| `ANDROID_KEY_PASSWORD` | Key password for `ANDROID_KEY_ALIAS` |
| `FEED_DEPLOY_KEY` | Dedicated read-write SSH deploy key authorized to bypass the `refs/heads/feed` ruleset |

## Public Verification Values

These public values are safe to embed in client configurations and verify published builds:

- **Tauri updater public key (Ed25519 / minisign)**:
  ```text
  dW50cnVzdGVkIGNvbW1lbnQ6IG1pbmlzaWduIHB1YmxpYyBrZXk6IERFRTU3NURCNjVGNEUzQTIKUldTaTQvUmwyM1hsM2xEdVlHMEFZdit6L1piSlQ0Y0w2VWFIZ2JOa2poQUJvLy9KUzI1cmdDNHMK
  ```
- **Android signing certificate SHA-256**:
  ```text
  71ac32604d7846238a73e9bd0ecfec3c11593068e27395484602bc2c029ce891
  ```
- **Desktop update feed URL**:
  ```text
  https://raw.githubusercontent.com/PABLO-EXT0/Spool/refs/heads/feed/latest.json
  ```

## Offline Key Backup

Independent cold backups of the Spool signing keys are stored offline at:

```text
MYUSB/signing-keys-2026-12-26/spool/
```

If a key must be rotated or recovered:
1. Retrieve the backup only on a trusted offline or single-user machine.
2. Never place extracted key files inside the git working tree.
3. Update the corresponding secret inside the `release` GitHub environment.
4. For updater or Android signing key rotations, document the new public key / SHA-256 fingerprint here and plan a migration path for existing installations.

## Release Checklist

1. Ensure `main` is green (`cargo fmt --all --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, `node --check ui/app.js`).
2. Tag the release commit on `main`.
3. Approve the pending `release` environment deployment gate as `PABLO-EXT0`.
4. Verify signed desktop artifacts (Linux AppImage/`.deb`, Windows installer) and signed Android APK against the public values above.
5. Confirm `refs/heads/feed/latest.json` updated cleanly via `FEED_DEPLOY_KEY`.
