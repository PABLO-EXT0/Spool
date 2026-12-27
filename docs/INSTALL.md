# Installing Spool

Spool runs a local background daemon (`spoold`) on your PC, a thin desktop dashboard (`Spool`), and a companion Android app (`dev.pabloext0.spool`). All data, thumbnails, and video streams stay on your local network.

## Linux (CachyOS / Arch / Hyprland)

### 1. Dependencies

Install `ffmpeg` (includes `ffprobe`), WebKitGTK, GTK3, and tray support:

```bash
sudo pacman -S --needed ffmpeg webkit2gtk-4.1 gtk3 libayatana-appindicator librsvg openssl
```

### 2. Install the Desktop App & Daemon

Download the latest release assets from `https://github.com/PABLO-EXT0/Spool/releases/latest`:

- `Spool-<version>-linux-x86_64.AppImage` (portable desktop dashboard)
- `Spool-<version>-linux-x86_64.deb` (for Debian/Ubuntu-based systems)
- `spoold` (background streaming daemon)

Place `spoold` in `~/.local/bin/` and make the AppImage executable:

```bash
mkdir -p ~/.local/bin
cp spoold ~/.local/bin/spoold
chmod +x ~/.local/bin/spoold
chmod +x Spool-*-linux-x86_64.AppImage
```

> **Note for Hyprland / Wayland**: If an AppImage fails to launch with WebKit rendering glitches on Wayland or NVIDIA GPUs, try launching with:
> ```bash
> WEBKIT_DISABLE_DMABUF_RENDERER=1 ./Spool-*-linux-x86_64.AppImage
> ```

### 3. Enable the `systemd --user` Service

Install the bundled unit file from `packaging/systemd/spool-daemon.service`:

```bash
mkdir -p ~/.config/systemd/user
cp packaging/systemd/spool-daemon.service ~/.config/systemd/user/spool-daemon.service
systemctl --user daemon-reload
systemctl --user enable --now spool-daemon.service
```

Verify the daemon is running and inspect logs:

```bash
systemctl --user status spool-daemon.service
journalctl --user -u spool-daemon.service -f
```

To stop or disable autostart:

```bash
systemctl --user disable --now spool-daemon.service
```

### 4. Firewall (if enabled)

Allow Spool's HTTPS port (`7433/tcp`) and mDNS discovery (`5353/udp`) on your **home/private LAN only** — never expose port `7433` to the public internet.

With `ufw`:
```bash
sudo ufw allow from 192.168.0.0/16 to any port 7433 proto tcp
sudo ufw allow from 10.0.0.0/8 to any port 7433 proto tcp
sudo ufw allow 5353/udp
```

### 5. Building from Source (Linux)

```bash
./scripts/build-linux.sh
```

This builds `target/release/spoold`, the AppImage, and the `.deb` bundle into `dist-artifacts/`.

---

## Windows

1. Download `Spool-<version>-windows-x86_64-setup.exe` and `spoold.exe` from the latest GitHub release.
2. Run the setup installer to install the Spool desktop dashboard.
3. Ensure `ffmpeg.exe` and `ffprobe.exe` are available on your `PATH` (for metadata probing, WebP thumbnails, and lossless remuxing).
4. Start `spoold.exe` (or enable background launch from the desktop dashboard). When Windows Defender Firewall prompts, allow access on **Private networks** only (never Public networks).

---

## Android

1. Download `Spool-<version>-android-arm64.apk` from the latest GitHub release (package ID: `dev.pabloext0.spool`).
2. Verify the APK signature SHA-256 matches the pinned release certificate:
   ```text
   71ac32604d7846238a73e9bd0ecfec3c11593068e27395484602bc2c029ce891
   ```
3. Install the APK on your phone (enable "Install unknown apps" for your browser or file manager if prompted).
4. Open Spool on your PC, start a pairing session, and scan the QR code from the Android app. Confirm the 6-digit SAS code matches on both screens before approving.

---

## Home Wi-Fi vs. Direct Wi-Fi Setup

- **Home Wi-Fi (recommended)**: Connect both your PC and phone to the same router/LAN. The phone discovers the PC automatically via mDNS (`_spool._tcp.local.`) and connects over pinned TLS 1.3 on port `7433`.
- **Direct Wi-Fi (nearby fallback)**: When no home router is available, check the Direct Wi-Fi panel in the desktop dashboard to verify whether your Wi-Fi adapter supports AP/Direct mode. Spool never drops your active network interface silently; follow the dashboard status before switching modes.

---

## Data Locations & Backups

| Platform | Persistent Data (`SPOOL_DATA_DIR`) | Disposable Cache (`SPOOL_CACHE_DIR`) |
|---|---|---|
| Linux | `~/.local/share/spool/` (`library.db`, `identity.json`) | `~/.cache/spool/` (`thumbs/*.webp`) |
| Windows | `%LOCALAPPDATA%\pablo-ext0\spool\data\` | `%LOCALAPPDATA%\pablo-ext0\spool\cache\` |

Back up `library.db` and `identity.json` regularly if you want to preserve favorites, resume positions, and paired device trust without re-pairing.
