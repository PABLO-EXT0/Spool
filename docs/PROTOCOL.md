# Spool Protocol Specification

All wire DTOs and constants are defined in `crates/spool-core/src/types.rs`.

## Constants & Discovery

| Constant | Value |
|---|---|
| `PROTOCOL_VERSION` | `1` |
| `DEFAULT_HTTPS_PORT` | `7433` |
| `MDNS_SERVICE_TYPE` | `_spool._tcp.local.` |

### Shared Enums

Serialized in `snake_case`:

- `ConnectionMode`: `"home_lan"` | `"direct_wifi"` | `"offline"`
- `VideoAvailability`: `"available"` | `"root_offline"` | `"missing"`

### Error Envelope

Error responses return JSON matching `ApiErrorBody`:

```json
{
  "error": "human-readable description",
  "code": "stable_error_code"
}
```

## Pairing QR URI Format

When a pairing session is started via IPC (`/ipc/pair/start`), `spoold` generates a `PairingSessionInfo` containing a `qr_uri` in the format:

```text
spool://pair?v=1&token=<one_time_token>&sas=<6_digit_sas>&host=<lan_ip>&port=7433&fp=<cert_fingerprint_sha256>&name=<url_encoded_host_name>
```

| Parameter | Description |
|---|---|
| `v` | Protocol version (`1`) |
| `token` | Single-use one-time pairing token (`one_time_token`) |
| `sas` | 6-digit Short Authentication String (`sas_code`) shown on both screens |
| `host` | Private LAN / Direct Wi-Fi address of `spoold` |
| `port` | HTTPS port (default `7433`) |
| `fp` | SHA-256 fingerprint of the daemon's self-signed TLS 1.3 certificate (`cert_fingerprint_sha256`) |
| `name` | Human-readable host name (`host_name`) |

The Android client pins `fp` for all subsequent TLS connections to that host before completing pairing.

## HTTPS v1 Client API

Served over TLS 1.3 on private-LAN interfaces only (default port `7433`). All endpoints except `/v1/info` and `/v1/pair/claim` require a valid, non-revoked per-device bearer token:

```http
Authorization: Bearer <bearer_token>
```

### `GET /v1/info`

Public host metadata used for discovery and pinned-certificate verification.

- **Response**: `ServerInfoResponse`
  - `host_id`, `host_name`, `version`, `protocol_version`, `cert_fingerprint_sha256`, `total_videos`, `roots_online`, `roots_total`.

### `POST /v1/pair/claim`

Exchanges a single-use pairing token and user-verified 6-digit SAS code for a per-device bearer token. Pairing sessions expire after 2 minutes and are rate-limited.

- **Request**: `PairClaimRequest`
  - `one_time_token`, `sas_code`, `device_name`, `device_public_key_b64`
- **Response**: `PairClaimResponse`
  - `device_id`, `host_id`, `host_name`, `bearer_token`, `cert_fingerprint_sha256`, `protocol_version`

### `GET /v1/sync`

Incremental or filtered library listing for Room FTS sync.

- **Query parameters** (`LibraryQuery`):
  - `since` (`Option<i64>`): Unix timestamp for incremental delta sync.
  - `root_id` (`Option<String>`): Filter by `MediaRoot.id`.
  - `folder` (`Option<String>`): Filter by relative folder.
  - `q` (`Option<String>`): Search query.
  - `favorite` (`Option<bool>`): Filter favorites only.
  - `sort` (`Option<String>`): Sort ordering.
  - `limit` (`Option<u32>`): Page size.
  - `offset` (`Option<u32>`): Pagination offset.
- **Response**: `LibrarySyncResponse`
  - `server_time`, `roots: Vec<MediaRoot>`, `videos: Vec<VideoRecord>`, `total_matching`

### `GET /v1/folders`

Returns aggregated folder summaries across registered roots.

- **Response**: `Vec<FolderSummary>`
  - `root_id`, `folder`, `video_count`, `total_bytes`, `online`

### `GET /v1/videos/:id`

Returns metadata for a single video.

- **Response**: `VideoRecord`
  - `id`, `root_id`, `rel_path`, `folder`, `title`, `file_name`, `file_size`, `mtime_secs`, `duration_ms`, `width`, `height`, `container`, `video_codec`, `audio_codec`, `needs_remux`, `thumb_ready`, `favorite`, `resume_ms`, `last_played_at`, `availability`, `added_at`, `updated_at`

### `GET /v1/videos/:id/thumb`

Serves the cached WebP thumbnail (`{thumbs_dir}/{video_id}.webp`) with `Content-Type: image/webp`. Returns `404` if not yet generated.

### `GET /v1/videos/:id/stream`

Direct byte-range streaming of the original source file using RFC 9110 `Range` semantics:

- Without `Range`: `200 OK` with full file body and `Accept-Ranges: bytes`.
- With valid `Range`: `206 Partial Content`, `Content-Range: bytes <start>-<end>/<total>`, `Content-Length`, and `Accept-Ranges: bytes`.
- With unsatisfiable `Range`: `416 Range Not Satisfiable` with `Content-Range: bytes */<total>`.
- Requests for offline roots or missing files return an appropriate `ApiErrorBody`.

### `GET /v1/videos/:id/remux`

Lightweight, zero-video-quality-loss remux stream (`ffmpeg -c:v copy`) for files where `needs_remux` is `true` (e.g., containers or audio codecs that Android Media3 cannot decode natively). Tracked in `DaemonStatus.active_streams` with `mode = "remux"`.

### `PATCH /v1/videos/:id/state` (or `POST`)

Updates user-controlled playback and curation state for a video.

- **Request**: `UpdateVideoStateRequest`
  - `favorite: Option<bool>`
  - `resume_ms: Option<u64>`
  - `last_played_at: Option<i64>`
- **Response**: Updated `VideoRecord`.

## Local Control IPC API

Served strictly on the local IPC transport (`$XDG_RUNTIME_DIR/spool/spoold.sock` or `data_dir/spoold.sock` on Unix; `data_dir/spoold-ipc.port` on Windows). Never exposed on LAN interfaces.

| Endpoint | Method | Request DTO | Response DTO | Purpose |
|---|---|---|---|---|
| `/ipc/status` | `GET` | — | `DaemonStatus` | Full daemon snapshot (roots, devices, streams, Direct Wi-Fi, active pairing, metrics) |
| `/ipc/roots` | `GET` / `POST` | `AddRootRequest` (`path`, `label`) | `MediaRoot` / `Vec<MediaRoot>` | List or register a media root folder |
| `/ipc/roots/remove` | `POST` | `RemoveRootRequest` (`root_id`) | status JSON | Remove a media root from the index (never deletes user media files) |
| `/ipc/roots/rescan` | `POST` | `RescanRootRequest` (`root_id?`) | status JSON | Trigger incremental rescan for one root or all roots |
| `/ipc/pair/start` | `POST` | — | `PairingSessionInfo` | Start a 2-minute one-time pairing session and generate QR SVG + URI + SAS |
| `/ipc/pair/cancel` | `POST` | — | status JSON | Cancel any active pairing session immediately |
| `/ipc/devices/revoke` | `POST` | `RevokeDeviceRequest` (`device_id`) | status JSON | Immediately revoke a paired device's bearer token |
| `/ipc/autostart` | `POST` | `SetAutostartRequest` (`enabled`) | status JSON | Enable or disable OS background autostart (`systemd --user` on Linux) |
| `/ipc/direct-wifi` | `POST` | `SetDirectWifiRequest` (`enabled`, `user_consented_wifi_disruption`) | `DirectWifiStatus` | Toggle router-free Direct Wi-Fi mode with explicit disruption consent |
| `/ipc/logs` | `GET` | — | `LogsResponse` (`entries: Vec<LogEntry>`) | Retrieve recent structured daemon log entries |
