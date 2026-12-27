# Spool Troubleshooting

## Daemon & `systemd --user` (Linux)

### `spoold` is not running or desktop shows disconnected
Check service status and recent logs:
```bash
systemctl --user status spool-daemon.service
journalctl --user -u spool-daemon.service -n 100 --no-pager
```
If the unit is missing or stale:
```bash
systemctl --user daemon-reload
systemctl --user restart spool-daemon.service
```
Confirm `~/.local/bin/spoold` exists and is executable (`chmod +x ~/.local/bin/spoold`).

### Restarting or disabling the background service
```bash
systemctl --user restart spool-daemon.service
systemctl --user disable --now spool-daemon.service
```

### AppImage rendering issues on Hyprland / Wayland
Launch with the DMABUF renderer disabled:
```bash
WEBKIT_DISABLE_DMABUF_RENDERER=1 ./Spool-*-linux-x86_64.AppImage
```

---

## Home Wi-Fi & Direct Wi-Fi

### Phone cannot find the PC on Home Wi-Fi
1. Confirm both devices are on the **same subnet** (no guest Wi-Fi / client isolation).
2. Confirm `spoold` is running and listening on a private LAN IP (it intentionally refuses public WAN addresses).
3. Allow TCP `7433` (private LAN only) and UDP `5353` (mDNS `_spool._tcp.local.`) through your firewall.
4. If mDNS is blocked by your router, enter the PC's local IP address and port `7433` manually in the Android app (TLS certificate pinning still applies).

### Pairing fails or SAS code mismatch
- Pairing sessions are one-time and short-lived. Generate a fresh QR code in the desktop dashboard.
- If the 6-digit SAS code does **not** match on both devices, cancel immediately and do not approve the pairing.
- Revoked devices must be paired again with a new QR session.

### Direct Wi-Fi unavailable or unstable
- Some Wi-Fi cards do not support concurrent STA + AP mode. Check the Direct Wi-Fi capability status in the desktop dashboard.
- On dual-band adapters, prefer 5 GHz for smoother high-bitrate video streaming.
- Switch back to Home Wi-Fi when in range of your router; Spool reconnects automatically.

---

## External Drive Disconnect & Reconnect

When an external drive containing a media root is unplugged:
- Spool marks that root as `online: false` and its videos as **temporarily unavailable** (`RootOffline`).
- **Nothing is deleted**: catalog records, cached WebP thumbnails, favorites, resume positions, and play history remain intact.
- When the drive is plugged back in (even if mounted again after a reboot), Spool detects the volume, restores `online: true`, and videos become playable again.
- If the drive mounts under a different path, update the root path in the dashboard rather than removing and re-adding the root so existing metadata is preserved.

---

## Playback & Thumbnails

### Video buffers or has no audio on Android
- Spool streams the original file over HTTP Range (`206 Partial Content`) whenever Android can decode it natively.
- If the container or audio codec is unsupported, `spoold` falls back to a lossless video remux (`-c:v copy`) using `ffmpeg`.
- Confirm both `ffmpeg` and `ffprobe` are installed and on `PATH` for the `spoold` process (under `systemd --user`, check `journalctl --user -u spool-daemon.service` for `ffmpeg`/`ffprobe` errors).

### Thumbnails missing
- Thumbnails are generated asynchronously with bounded concurrency and stored in `SPOOL_CACHE_DIR/thumbs/`.
- Ensure `ffmpeg` is installed and disk space is available in your cache directory.
- Deleting the `thumbs/` cache is safe; `spoold` regenerates missing WebP thumbnails on the next scan.

---

## Archive & Backup Recovery

### Safe Phone-to-PC Archive
- Spool verifies transferred **byte counts** and **SHA-256 checksums** before marking an archive job complete.
- Spool **never deletes original files** from your phone automatically. If a transfer is interrupted, re-run the archive to resume/verify cleanly.

### Recovering `library.db` or `identity.json`
- **Lost thumbnails (`SPOOL_CACHE_DIR/thumbs/`)**: Disposable. Restarting a scan regenerates them automatically.
- **Corrupted or lost `library.db`**: Stop `spoold`, restore `library.db` from your backup (along with any `-wal`/`-shm` files if present, or delete stale `-wal`/`-shm` only when restoring a clean closed copy), and restart `spoold`.
- **Lost `identity.json`**: Contains the host Ed25519 identity and TLS certificate. If regenerated, all previously paired Android devices will reject the new certificate fingerprint and must be re-paired.
