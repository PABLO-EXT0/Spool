# Spool Security Model

Spool is designed to operate strictly inside a trusted local network or direct nearby Wi-Fi link. It rejects public internet exposure and minimizes attack surface by design.

## Core Privacy Guarantees

- **Zero cloud relays**: Traffic flows directly between paired devices and `spoold`.
- **Zero accounts**: No sign-up, OAuth, or external identity provider.
- **Zero telemetry**: No analytics, crash reporting, or background phone-home requests.
- **Zero AI features**: No external inference APIs or on-device indexing uploads.

## Threat Model & Controls

### 1. Host & Device Identities (Ed25519)

- On first launch, `spoold` generates a persistent **Ed25519** host identity stored in `identity.json` inside `SPOOL_DATA_DIR`.
- Each paired Android client generates its own Ed25519 keypair and submits `device_public_key_b64` during `/v1/pair/claim`.
- Device records persist in SQLite with `id`, `name`, `public_key_b64`, `paired_at`, `last_seen_at`, and `revoked`.

### 2. Transport Security (Pinned TLS 1.3)

- `spoold` serves the client API exclusively over **TLS 1.3** using a self-signed certificate bound to the host's Ed25519 identity.
- The certificate's SHA-256 fingerprint (`cert_fingerprint_sha256`) is embedded in the pairing QR URI (`fp=...`) and returned in `/v1/info` and `PairClaimResponse`.
- Clients **pin** this fingerprint and reject any TLS connection presenting a different certificate, mitigating LAN MITM attacks even without a public CA.

### 3. Pairing Security (QR + 6-Digit SAS)

- Pairing starts only when initiated locally on the desktop via IPC (`/ipc/pair/start`).
- Each session issues:
  - A cryptographically random single-use `one_time_token`.
  - A 6-digit Short Authentication String (`sas_code`) displayed on both the desktop dashboard and the phone so the user can verify no active attacker is relaying the handshake.
- Sessions are **single-use** and expire automatically after **2 minutes** (`expires_at`).
- `/v1/pair/claim` is **rate-limited** to prevent brute-force guessing of the token or SAS code.
- Users can abort an open session at any time via `/ipc/pair/cancel`.

### 4. Per-Device Bearer Token Revocation

- Successful pairing issues a unique random `bearer_token` scoped to that `device_id`.
- Every authenticated HTTPS v1 endpoint validates the token against the device registry and verifies `revoked == false`.
- Revoking a device via `/ipc/devices/revoke` takes effect **immediately**, terminating future API, thumbnail, and streaming requests from that device without affecting other paired devices.

### 5. Canonicalized Folder-Jail Enforcement

- Clients never supply arbitrary filesystem paths. All media requests reference an opaque `video_id` resolved internally to `(root_id, rel_path)`.
- `crates/spool-media` canonicalizes both the registered `MediaRoot.path` and the resolved target path, asserting that the target resides strictly inside the root directory.
- Path traversal attempts (`..`), null bytes, or symlinks escaping a registered `MediaRoot` are rejected before opening any file descriptor.

### 6. Private-LAN-Only Bind Enforcement

`crates/spool-net` validates every listener address before binding and **refuses to bind to public WAN addresses**:

| Allowed Ranges | Examples |
|---|---|
| IPv4 RFC 1918 private | `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16` |
| IPv4 link-local | `169.254.0.0/16` |
| IPv4 loopback | `127.0.0.0/8` |
| IPv6 ULA | `fc00::/7` |
| IPv6 link-local | `fe80::/10` |
| IPv6 loopback | `::1` |

Any non-private, globally routable address (and wildcard binds that would expose public interfaces) is rejected.

### 7. Local Control IPC Boundary

- Administrative operations (adding/removing media roots, starting/canceling pairing, revoking devices, toggling autostart or Direct Wi-Fi, reading logs) exist only on the local IPC transport (`/ipc/*`), never on the HTTPS listener.
- On Unix, the IPC socket lives under `$XDG_RUNTIME_DIR/spool/spoold.sock` (or `data_dir/spoold.sock`), protected by per-user filesystem permissions.

### 8. Direct Wi-Fi Safety

- Router-free Direct Wi-Fi mode probes wireless interface capabilities (`DirectWifiStatus`) before activation.
- It must never disrupt an active Ethernet connection.
- If the wireless interface is currently connected to a Wi-Fi AP (`wifi_connected_to_ap == true`), activation is blocked unless the user explicitly sets `user_consented_wifi_disruption: true` in `SetDirectWifiRequest`.

### 9. Phone-to-PC Archive Verification

- When archiving videos from Android to a desktop PC, Spool **never deletes phone originals automatically**.
- Before offering deletion, the transfer must verify both **exact byte count** and **SHA-256 checksum** of the destination copy on the PC.
- Only after verification passes and the user confirms the backup prompt does Android invoke `MediaStore.createDeleteRequest` to let the OS confirm removal.

## Secret Handling

- Never commit personal media, SQLite databases (`library.db`), cached thumbnails, `identity.json`, or signing keys.
- Production release signing keys are stored exclusively in the protected GitHub `release` environment and offline backup. See [RELEASE.md](RELEASE.md).
