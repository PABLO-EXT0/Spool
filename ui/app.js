(() => {
  'use strict';

  const POLL_INTERVAL_MS = 3000;
  const RELEASES_URL = 'https://github.com/PABLO-EXT0/Spool/releases/latest';

  const state = {
    status: null,
    logs: [],
    connected: false,
    tauriAvailable: false,
    pollTimer: null,
    countdownTimer: null,
    pollingInFlight: false,
    pendingRemoveRoot: null,
    activePairing: null,
    lastError: null,
    checkingUpdates: false,
    installingUpdate: false,
    underpassServers: [],
    selectedServerHost: null,
    relayBusy: false,
    relayInstallError: null,
    enablingLinger: false,
    dupGroups: [],
    dupSelected: new Set(),
    dupKeepRule: 'oldest',
    dupTotalChecked: 0,
    dupBusy: false,
    dupDeleting: false,
    dupError: null,
  };

  // --- DOM Helpers ---

  const $ = (id) => document.getElementById(id);

  function escapeHtml(value) {
    return String(value ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  /**
   * Defense-in-depth sanitizer for the local daemon's inline QR SVG.
   * Strips an optional leading XML declaration, only accepts markup starting
   * with `<svg`, and strips active content.
   */
  function sanitizeQrSvg(rawSvg) {
    if (typeof rawSvg !== 'string') return null;
    const trimmed = rawSvg.trim().replace(/^<\?xml[\s\S]*?\?>\s*/i, '');
    if (!trimmed.toLowerCase().startsWith('<svg')) return null;

    const parser = new DOMParser();
    const doc = parser.parseFromString(trimmed, 'image/svg+xml');
    if (doc.querySelector('parsererror')) return null;

    const root = doc.documentElement;
    if (!root || root.tagName.toLowerCase() !== 'svg') return null;

    const blockedTags = new Set(['script', 'foreignobject', 'iframe', 'object', 'embed', 'link', 'style']);
    const walker = doc.createTreeWalker(root, NodeFilter.SHOW_ELEMENT);
    const toRemove = [];
    while (walker.nextNode()) {
      const el = walker.currentNode;
      if (blockedTags.has(el.tagName.toLowerCase())) {
        toRemove.push(el);
        continue;
      }
      for (const attr of Array.from(el.attributes)) {
        const name = attr.name.toLowerCase();
        const val = attr.value.trim().toLowerCase();
        if (name.startsWith('on') || val.startsWith('javascript:') || val.startsWith('data:text/html')) {
          el.removeAttribute(attr.name);
        }
      }
    }
    for (const el of toRemove) {
      el.remove();
    }

    return new XMLSerializer().serializeToString(root);
  }

  // --- Formatting Helpers ---

  function formatBytes(bytes) {
    const n = Number(bytes) || 0;
    if (n <= 0) return '0 B';
    const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
    let idx = 0;
    let val = n;
    while (val >= 1024 && idx < units.length - 1) {
      val /= 1024;
      idx += 1;
    }
    const digits = idx === 0 ? 0 : val >= 100 ? 0 : val >= 10 ? 1 : 2;
    return `${val.toFixed(digits)} ${units[idx]}`;
  }

  function formatCount(count) {
    return (Number(count) || 0).toLocaleString();
  }

  function formatSasCode(code) {
    const clean = String(code ?? '').replace(/\s+/g, '');
    if (clean.length === 6) {
      return `${clean.slice(0, 3)} · ${clean.slice(3)}`;
    }
    return clean || '— · —';
  }

  function formatShortFingerprint(fp) {
    const s = String(fp ?? '').trim();
    if (!s) return '—';
    if (s.length <= 20) return s;
    return `${s.slice(0, 8)}…${s.slice(-8)}`;
  }

  function formatRelativeTime(unixSecs) {
    if (!unixSecs) return 'never';
    const now = Math.floor(Date.now() / 1000);
    const diff = Math.max(0, now - Number(unixSecs));
    if (diff < 45) return 'just now';
    if (diff < 3600) return `${Math.floor(diff / 60)}m ago`;
    if (diff < 86400) return `${Math.floor(diff / 3600)}h ago`;
    return `${Math.floor(diff / 86400)}d ago`;
  }

  function formatLogTime(unixSecs) {
    if (!unixSecs) return '--:--:--';
    const d = new Date(Number(unixSecs) * 1000);
    if (Number.isNaN(d.getTime())) return '--:--:--';
    return d.toLocaleTimeString([], { hour12: false, hour: '2-digit', minute: '2-digit', second: '2-digit' });
  }

  function formatCountdown(expiresAtSecs) {
    if (!expiresAtSecs) return 'Expires —';
    const remaining = Math.max(0, Math.floor(Number(expiresAtSecs) - Date.now() / 1000));
    if (remaining <= 0) return 'Expired';
    const mins = Math.floor(remaining / 60);
    const secs = remaining % 60;
    return `Expires ${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
  }

  function formatError(err) {
    if (!err) return 'Unknown error';
    if (typeof err === 'string') return err;
    if (typeof err.message === 'string') return err.message;
    if (typeof err.error === 'string') return err.error;
    try {
      return JSON.stringify(err);
    } catch {
      return String(err);
    }
  }

  function showToast(message, kind = 'info') {
    const region = $('toast-region');
    if (!region) return;
    const el = document.createElement('div');
    el.className = `toast ${kind === 'error' ? 'toast-error' : kind === 'success' ? 'toast-success' : ''}`;
    el.textContent = message;
    region.appendChild(el);
    window.setTimeout(() => {
      el.remove();
    }, 4200);
  }

  // --- Tauri IPC Bridge ---

  function hasTauri() {
    return Boolean(window.__TAURI__ && window.__TAURI__.core && typeof window.__TAURI__.core.invoke === 'function');
  }

  async function invoke(cmd, args) {
    if (!hasTauri()) {
      throw new Error('Desktop IPC unavailable (running outside Tauri shell).');
    }
    if (args === undefined) {
      return window.__TAURI__.core.invoke(cmd);
    }
    return window.__TAURI__.core.invoke(cmd, args);
  }

  // --- Controls Enable/Disable ---

  function setControlsEnabled(enabled) {
    const ids = [
      'btn-pair-phone',
      'btn-pair-link',
      'btn-find-duplicates',
      'btn-add-folder',
      'btn-rescan-all',
      'toggle-autostart',
      'toggle-direct-wifi',
      'btn-refresh-logs',
      'btn-relay-install',
      'btn-relay-remove',
      'btn-enable-linger',
    ];
    for (const id of ids) {
      const el = $(id);
      if (el) {
        if (id === 'btn-relay-install' || id === 'btn-relay-remove') {
          el.disabled = !enabled || state.relayBusy;
        } else if (id === 'btn-enable-linger') {
          el.disabled = !enabled || state.enablingLinger;
        } else if (id === 'btn-find-duplicates') {
          el.disabled = !enabled || state.dupBusy;
        } else {
          el.disabled = !enabled;
        }
      }
    }
  }

  // --- Rendering ---

  function renderHeader(status) {
    const daemonPill = $('pill-daemon');
    const daemonText = $('pill-daemon-text');
    const connPill = $('pill-connection');
    const connText = $('pill-connection-text');
    const versionEl = $('daemon-version');

    if (!status) {
      versionEl.textContent = '';
      daemonPill.className = state.tauriAvailable ? 'pill pill-amber mono' : 'pill pill-muted mono';
      daemonText.textContent = state.tauriAvailable ? 'spoold · stopped' : 'spoold · preview';
      connPill.className = 'pill pill-muted';
      connText.textContent = 'Offline';
      return;
    }

    versionEl.textContent = status.version ? `v${status.version}` : '';
    daemonPill.className = 'pill pill-emerald mono';
    daemonText.textContent = `running · PID ${status.pid}`;

    if (status.connection_mode === 'home_lan') {
      connPill.className = 'pill pill-emerald';
      connText.textContent = 'Home Wi-Fi (LAN)';
    } else if (status.connection_mode === 'direct_wifi') {
      connPill.className = 'pill pill-sky';
      connText.textContent = 'Direct Wi-Fi';
    } else {
      connPill.className = 'pill pill-amber';
      connText.textContent = 'Offline';
    }
  }

  function renderBanner() {
    const banner = $('status-banner');
    const text = $('status-banner-text');

    if (state.connected && state.status) {
      banner.hidden = true;
      return;
    }

    banner.hidden = false;
    if (!state.tauriAvailable) {
      text.textContent = 'Standalone browser preview — Tauri IPC is unavailable. Open the Spool desktop app to manage spoold.';
    } else if (state.lastError) {
      text.textContent = `Cannot reach spoold yet: ${state.lastError}`;
    } else {
      text.textContent = 'Waiting for spoold background service to start…';
    }
  }

  function renderKpis(status) {
    const autostartToggle = $('toggle-autostart');

    if (!status) {
      $('kpi-library-value').textContent = '—';
      $('kpi-library-sub').textContent = '0 videos indexed';
      $('kpi-thumbs-value').textContent = '—';
      $('kpi-thumbs-sub').textContent = 'WebP · local cache';
      $('kpi-streams-value').textContent = '0 streams';
      $('kpi-streams-sub').textContent = 'Idle';
      $('kpi-autostart-value').textContent = '—';
      autostartToggle.checked = false;
      return;
    }

    $('kpi-library-value').textContent = formatBytes(status.total_bytes);
    const scanLabel = status.scanning ? ' · scanning…' : '';
    $('kpi-library-sub').textContent = `${formatCount(status.total_videos)} videos${scanLabel}`;

    $('kpi-thumbs-value').textContent = formatBytes(status.thumbs_bytes);
    $('kpi-thumbs-sub').textContent = `${formatCount(status.thumbs_count)} WebP thumbs`;

    const streams = Array.isArray(status.active_streams) ? status.active_streams : [];
    const directCount = streams.filter((s) => s.mode === 'direct').length;
    const remuxCount = streams.filter((s) => s.mode === 'remux').length;
    $('kpi-streams-value').textContent = `${streams.length} ${streams.length === 1 ? 'stream' : 'streams'}`;
    if (streams.length === 0) {
      $('kpi-streams-sub').textContent = 'Idle';
    } else {
      const parts = [];
      if (directCount > 0) parts.push(`${directCount} direct`);
      if (remuxCount > 0) parts.push(`${remuxCount} remux`);
      $('kpi-streams-sub').textContent = parts.join(' · ') || 'Active LAN';
    }

    $('kpi-autostart-value').textContent = status.autostart_enabled ? 'Enabled' : 'Disabled';
    autostartToggle.checked = Boolean(status.autostart_enabled);
  }

  function renderRoots(status) {
    const container = $('roots-list');
    const roots = status && Array.isArray(status.roots) ? status.roots : [];
    const rescanAllBtn = $('btn-rescan-all');
    if (rescanAllBtn) {
      rescanAllBtn.disabled = !state.connected || roots.length === 0;
    }

    if (roots.length === 0) {
      container.innerHTML = `<div class="empty-state">No media folders configured yet. Click <strong>+ Add Folder</strong> to index a local folder or drive.</div>`;
      return;
    }

    container.innerHTML = roots
      .map((root) => {
        const online = Boolean(root.online);
        const lastScan = root.last_scan_at ? `scanned ${formatRelativeTime(root.last_scan_at)}` : 'not scanned yet';
        const statusText = online ? `Mounted · ${lastScan}` : 'Disconnected · records preserved';
        const safeId = escapeHtml(root.id);
        const safePath = escapeHtml(root.path);
        const safeLabel = escapeHtml(root.label || 'Media Folder');
        return `
          <div class="item-row ${online ? '' : 'is-offline'}">
            <div class="item-main">
              <div class="item-title-line">
                <span class="dot ${online ? 'dot-online' : 'dot-offline'}" title="${online ? 'Mounted' : 'Disconnected'}" aria-hidden="true"></span>
                <span class="item-path" title="${safePath}">${safePath}</span>
              </div>
              <div class="item-meta ${online ? '' : 'is-warning'}">
                ${safeLabel} · ${escapeHtml(statusText)}
              </div>
            </div>
            <div class="item-side">
              <div class="item-stats mono tabular">
                <div class="item-stats-primary">${escapeHtml(formatCount(root.video_count))} videos</div>
                <div>${escapeHtml(formatBytes(root.total_bytes))}</div>
              </div>
              <div class="item-actions">
                <button type="button" class="btn btn-ghost btn-xs" data-action="rescan-root" data-root-id="${safeId}" ${online ? '' : 'disabled'}>Rescan</button>
                <button type="button" class="btn btn-danger-ghost btn-xs" data-action="remove-root" data-root-id="${safeId}">Remove</button>
              </div>
            </div>
          </div>
        `;
      })
      .join('');
  }

  function renderConnection(status) {
    const headline = $('conn-mode-headline');
    const details = $('conn-mode-details');
    const reasonEl = $('direct-wifi-reason');
    const wifiToggle = $('toggle-direct-wifi');

    if (!status) {
      headline.className = 'conn-headline';
      headline.textContent = state.tauriAvailable ? 'Waiting for spoold' : 'Preview mode (no daemon)';
      details.textContent = 'LAN discovery and HTTPS port details appear once spoold connects.';
      reasonEl.textContent = 'Direct Wi-Fi capability check runs when connected to spoold.';
      wifiToggle.checked = false;
      wifiToggle.disabled = true;
      return;
    }

    const addrs = Array.isArray(status.listen_addresses) && status.listen_addresses.length > 0
      ? status.listen_addresses.join(', ')
      : 'no LAN address';
    const mdnsText = status.mdns_active ? `mDNS active (${status.host_name}.local)` : 'mDNS inactive';
    const fpShort = formatShortFingerprint(status.cert_fingerprint_sha256);

    if (status.connection_mode === 'home_lan') {
      headline.className = 'conn-headline is-lan';
      headline.textContent = 'Home Wi-Fi (LAN) · Active';
    } else if (status.connection_mode === 'direct_wifi') {
      headline.className = 'conn-headline is-direct';
      headline.textContent = 'Direct Wi-Fi · Active';
    } else {
      headline.className = 'conn-headline is-offline';
      headline.textContent = 'Listening Locally · Offline';
    }

    details.textContent = `${addrs} : ${status.https_port} · ${mdnsText} · FP ${fpShort}`;

    const dw = status.direct_wifi || {};
    wifiToggle.checked = Boolean(dw.active);
    wifiToggle.disabled = !state.connected || (!dw.supported && !dw.active);

    const statusBits = [];
    if (dw.wifi_interface) statusBits.push(dw.wifi_interface);
    if (dw.ethernet_active) statusBits.push('Ethernet active (internet untouched)');
    else if (dw.wifi_connected_to_ap) statusBits.push(`Wi-Fi connected${dw.ssid ? ` (${dw.ssid})` : ''}`);
    if (dw.reason) statusBits.push(dw.reason);

    reasonEl.textContent = statusBits.length > 0
      ? statusBits.join(' · ')
      : dw.supported
        ? 'Supported on this machine.'
        : 'Not supported on this interface.';
  }

  function renderDevices(status) {
    const container = $('devices-list');
    const devices = status && Array.isArray(status.paired_devices) ? status.paired_devices : [];
    const streams = status && Array.isArray(status.active_streams) ? status.active_streams : [];

    const streamByDevice = new Map();
    for (const s of streams) {
      streamByDevice.set(s.device_id, s);
    }

    if (devices.length === 0) {
      container.innerHTML = `<div class="empty-state">No paired devices. Click <strong>Pair Phone</strong> to generate a one-time QR code.</div>`;
      return;
    }

    container.innerHTML = devices
      .map((dev) => {
        const active = streamByDevice.get(dev.id);
        const safeId = escapeHtml(dev.id);
        const shortId = escapeHtml(String(dev.id).slice(0, 8));
        const safeName = escapeHtml(dev.name || 'Android Device');

        let metaHtml;
        if (dev.revoked) {
          metaHtml = `<div class="item-meta">Revoked · last seen ${escapeHtml(formatRelativeTime(dev.last_seen_at))}</div>`;
        } else if (active) {
          const modeLabel = active.mode === 'remux' ? 'Remux' : 'Direct';
          metaHtml = `<div class="item-meta is-stream">${escapeHtml(modeLabel)}: ${escapeHtml(active.video_title)} · ${escapeHtml(formatBytes(active.bytes_sent))}</div>`;
        } else {
          metaHtml = `<div class="item-meta">Last seen ${escapeHtml(formatRelativeTime(dev.last_seen_at))}</div>`;
        }

        const badgeHtml = dev.revoked
          ? `<span class="chip chip-rose">revoked</span>`
          : active
            ? `<span class="chip chip-emerald">streaming</span>`
            : `<span class="chip">${shortId}</span>`;

        return `
          <div class="item-row">
            <div class="item-main">
              <div class="item-title-line">
                <span class="item-title">${safeName}</span>
                ${badgeHtml}
              </div>
              ${metaHtml}
            </div>
            ${dev.revoked
              ? ''
              : `<button type="button" class="btn btn-danger-ghost btn-xs" data-action="revoke-device" data-device-id="${safeId}">Revoke</button>`}
          </div>
        `;
      })
      .join('');
  }

  function renderLogs() {
    const countEl = $('logs-count');
    const listEl = $('logs-list');
    const entries = Array.isArray(state.logs) ? state.logs : [];

    countEl.textContent = `${entries.length} ${entries.length === 1 ? 'entry' : 'entries'}`;

    if (entries.length === 0) {
      listEl.innerHTML = `<div class="logs-empty">${state.connected ? 'No daemon log entries yet.' : 'Logs appear once connected to spoold.'}</div>`;
      return;
    }

    listEl.innerHTML = entries
      .slice()
      .reverse()
      .map((entry) => {
        const levelRaw = String(entry.level || 'INFO').toUpperCase();
        const levelCls =
          levelRaw === 'ERROR'
            ? 'log-level-error'
            : levelRaw === 'WARN' || levelRaw === 'WARNING'
              ? 'log-level-warn'
              : levelRaw === 'DEBUG' || levelRaw === 'TRACE'
                ? 'log-level-debug'
                : 'log-level-info';
        const target = entry.target ? `<span class="log-target">[${escapeHtml(entry.target)}]</span>` : '';
        return `
          <div class="log-line">
            <span class="log-time tabular">${escapeHtml(formatLogTime(entry.timestamp))}</span>
            <span class="log-level ${levelCls}">${escapeHtml(levelRaw)}</span>
            <span class="log-msg">${target}${escapeHtml(entry.message)}</span>
          </div>
        `;
      })
      .join('');
  }

  function renderLingerBanner(status) {
    const banner = $('linger-banner');
    const btn = $('btn-enable-linger');
    if (!banner) return;

    const show = Boolean(
      state.connected && status && status.autostart_enabled && !status.linger_enabled
    );
    banner.hidden = !show;
    if (btn) {
      btn.disabled = !state.connected || state.enablingLinger;
      btn.textContent = state.enablingLinger ? 'Enabling…' : 'Enable Cold-Boot';
    }
  }

  function renderRelayServerChips() {
    const container = $('relay-server-chips');
    const customRow = $('relay-custom-host-row');
    if (!container || !customRow) return;

    const servers = Array.isArray(state.underpassServers) ? state.underpassServers : [];
    const chipsHtml = servers
      .map((srv) => {
        const selected = state.selectedServerHost === srv.host;
        const safeHost = escapeHtml(srv.host);
        const safeName = escapeHtml(srv.name || srv.host);
        const label = srv.name && srv.name !== srv.host ? `${safeName} · ${safeHost}` : safeHost;
        return `<button type="button" class="server-chip ${selected ? 'is-selected' : ''}" data-action="select-relay-server" data-host="${safeHost}">${label}</button>`;
      })
      .join('');

    const isCustom = state.selectedServerHost === null;
    container.innerHTML = `${chipsHtml}<button id="btn-relay-custom" type="button" class="server-chip ${isCustom ? 'is-selected' : ''}" data-action="select-relay-custom">Custom server…</button>`;
    customRow.hidden = !isCustom;
  }

  function renderRelay(status) {
    const pill = $('relay-status-pill');
    const pillText = $('relay-status-text');
    const unconfigured = $('relay-unconfigured');
    const configured = $('relay-configured');
    const installBtn = $('btn-relay-install');
    const removeBtn = $('btn-relay-remove');
    const installErr = $('relay-install-error');
    const lastErrEl = $('relay-last-error');

    if (!pill || !pillText || !unconfigured || !configured) return;

    const relay = (status && status.relay) || {};
    const isConfigured = Boolean(relay.configured);

    if (state.relayBusy) {
      pill.className = 'pill pill-amber mono';
      pillText.textContent = 'Connecting…';
    } else if (!isConfigured) {
      pill.className = 'pill pill-muted mono';
      pillText.textContent = 'Not configured';
    } else if (relay.connected) {
      pill.className = 'pill pill-emerald mono';
      pillText.textContent = relay.port ? `Connected · Port ${relay.port}` : 'Connected';
    } else if (relay.last_error) {
      pill.className = 'pill pill-rose mono';
      pillText.textContent = 'Error';
    } else {
      pill.className = 'pill pill-amber mono';
      pillText.textContent = 'Connecting…';
    }

    unconfigured.hidden = isConfigured;
    configured.hidden = !isConfigured;

    if (!isConfigured) {
      renderRelayServerChips();
      if (installErr) {
        if (state.relayInstallError) {
          installErr.textContent = state.relayInstallError;
          installErr.hidden = false;
        } else {
          installErr.textContent = '';
          installErr.hidden = true;
        }
      }
      if (installBtn) {
        installBtn.disabled = !state.connected || state.relayBusy;
        installBtn.textContent = state.relayBusy ? 'Installing…' : 'Install Spool Relay';
      }
    } else {
      const endpoint = relay.host
        ? relay.port
          ? `${relay.host}:${relay.port}`
          : relay.host
        : '—';
      $('relay-endpoint').textContent = endpoint;

      const stateTextEl = $('relay-state-text');
      if (relay.connected) {
        stateTextEl.textContent = 'Connected';
        stateTextEl.className = 'relay-stat-value is-connected';
      } else {
        stateTextEl.textContent = 'Reconnecting';
        stateTextEl.className = 'relay-stat-value is-reconnecting';
      }

      $('relay-bytes').textContent = formatBytes(relay.relayed_bytes);

      if (lastErrEl) {
        if (relay.last_error) {
          lastErrEl.textContent = relay.last_error;
          lastErrEl.hidden = false;
        } else {
          lastErrEl.textContent = '';
          lastErrEl.hidden = true;
        }
      }

      if (removeBtn) {
        removeBtn.disabled = !state.connected || state.relayBusy;
        removeBtn.textContent = state.relayBusy ? 'Removing…' : 'Remove Relay';
      }
    }
  }

  function renderAll() {
    setControlsEnabled(state.connected);
    renderHeader(state.status);
    renderBanner();
    renderLingerBanner(state.status);
    renderKpis(state.status);
    renderRoots(state.status);
    renderConnection(state.status);
    renderRelay(state.status);
    renderDevices(state.status);
    renderLogs();
  }

  // --- Pairing Modal ---

  function stopCountdown() {
    if (state.countdownTimer !== null) {
      window.clearInterval(state.countdownTimer);
      state.countdownTimer = null;
    }
  }

  function openPairingModal(session) {
    state.activePairing = session;
    const modal = $('qr-modal');
    const frame = $('qr-svg-frame');
    const safeSvg = sanitizeQrSvg(session.qr_svg);

    if (safeSvg) {
      frame.innerHTML = safeSvg;
    } else {
      frame.innerHTML = `<div style="color:#14120c;font-size:12px;text-align:center;padding:12px;">QR code unavailable.</div>`;
    }

    $('qr-sas-code').textContent = formatSasCode(session.sas_code);
    $('qr-address').textContent = `${session.address}:${session.port}`;
    $('qr-fingerprint').textContent = formatShortFingerprint(session.cert_fingerprint_sha256);

    const updateTimer = () => {
      $('qr-countdown').textContent = formatCountdown(session.expires_at);
    };
    updateTimer();
    stopCountdown();
    state.countdownTimer = window.setInterval(updateTimer, 1000);

    modal.hidden = false;
  }

  function closePairingModal() {
    stopCountdown();
    $('qr-modal').hidden = true;
    state.activePairing = null;
  }

  // --- Remove Root Modal ---

  function openRemoveRootModal(root) {
    state.pendingRemoveRoot = root;
    $('remove-root-label').textContent = root.label || 'Media Folder';
    $('remove-root-path').textContent = root.path || '';
    $('remove-root-modal').hidden = false;
  }

  function closeRemoveRootModal() {
    state.pendingRemoveRoot = null;
    $('remove-root-modal').hidden = true;
  }

  // --- Direct Wi-Fi Consent Modal ---

  function openWifiConsentModal(reasonText) {
    $('wifi-consent-reason').textContent = reasonText;
    const cb = $('wifi-consent-checkbox');
    cb.checked = false;
    $('btn-wifi-confirm').disabled = true;
    $('wifi-consent-modal').hidden = false;
  }

  function closeWifiConsentModal() {
    $('wifi-consent-modal').hidden = true;
    // Restore toggle state to match daemon truth
    const dw = state.status && state.status.direct_wifi;
    $('toggle-direct-wifi').checked = Boolean(dw && dw.active);
  }

  // --- Duplicate Finder Modal ---

  function formatDuration(durationMs) {
    const ms = Number(durationMs);
    if (!Number.isFinite(ms) || ms <= 0) return '—';
    const totalSecs = Math.round(ms / 1000);
    const hrs = Math.floor(totalSecs / 3600);
    const mins = Math.floor((totalSecs % 3600) / 60);
    const secs = totalSecs % 60;
    if (hrs > 0) {
      return `${hrs}:${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
    }
    return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
  }

  function formatShortDate(unixSecs) {
    const secs = Number(unixSecs);
    if (!Number.isFinite(secs) || secs <= 0) return '—';
    const d = new Date(secs * 1000);
    if (Number.isNaN(d.getTime())) return '—';
    const y = d.getFullYear();
    const m = String(d.getMonth() + 1).padStart(2, '0');
    const day = String(d.getDate()).padStart(2, '0');
    return `${y}-${m}-${day}`;
  }

  function formatShortHash(hex) {
    const s = String(hex ?? '').trim();
    if (!s) return '—';
    if (s.length <= 14) return s;
    return `${s.slice(0, 8)}…${s.slice(-4)}`;
  }

  function pickDupKeeperId(group) {
    const items = Array.isArray(group.items) ? group.items : [];
    if (items.length === 0) return null;
    const rule = state.dupKeepRule;
    const sorted = items.slice().sort((a, b) => {
      if (rule === 'newest') return (Number(b.mtime_secs) || 0) - (Number(a.mtime_secs) || 0);
      if (rule === 'shortest') {
        const diff = String(a.full_path || '').length - String(b.full_path || '').length;
        if (diff !== 0) return diff;
      }
      return (Number(a.mtime_secs) || 0) - (Number(b.mtime_secs) || 0);
    });
    return sorted[0].video_id;
  }

  function setDupPanelMode(mode) {
    const scanningEl = $('dup-scanning');
    const errorEl = $('dup-error');
    const emptyEl = $('dup-empty');
    const resultsEl = $('dup-results');
    const bulkEl = $('dup-bulk-bar');
    const footerEl = $('dup-footer');

    if (scanningEl) scanningEl.hidden = mode !== 'scanning';
    if (errorEl) errorEl.hidden = mode !== 'error';
    if (emptyEl) emptyEl.hidden = mode !== 'empty';
    if (resultsEl) resultsEl.hidden = mode !== 'results';
    if (bulkEl) bulkEl.hidden = mode !== 'results';
    if (footerEl) footerEl.hidden = mode !== 'results';
  }

  function updateDupActionState() {
    const rescanBtn = $('btn-dup-rescan');
    const closeBtn = $('btn-dup-close');
    const cancelBtn = $('btn-dup-cancel');
    const selectAllBtn = $('btn-dup-select-all');
    const clearBtn = $('btn-dup-clear');
    const ruleSelect = $('dup-keep-rule');
    const trashOpt = $('dup-opt-trash');
    const confirmCancelBtn = $('btn-dup-confirm-cancel');
    const confirmGoBtn = $('btn-dup-confirm-go');
    const deleteBtn = $('btn-dup-delete');

    const busy = state.dupBusy || state.dupDeleting;
    if (rescanBtn) rescanBtn.disabled = busy || !state.connected;
    if (closeBtn) closeBtn.disabled = state.dupDeleting;
    if (cancelBtn) cancelBtn.disabled = state.dupDeleting;
    if (selectAllBtn) selectAllBtn.disabled = busy;
    if (clearBtn) clearBtn.disabled = busy;
    if (ruleSelect) ruleSelect.disabled = busy;
    if (trashOpt) trashOpt.disabled = busy;
    if (confirmCancelBtn) confirmCancelBtn.disabled = state.dupDeleting;
    if (confirmGoBtn) {
      confirmGoBtn.disabled = state.dupDeleting;
      confirmGoBtn.textContent = state.dupDeleting ? 'Deleting…' : 'Confirm Delete';
    }
    if (deleteBtn) {
      deleteBtn.disabled = busy || state.dupSelected.size === 0;
      deleteBtn.textContent = `Delete Selected (${state.dupSelected.size})`;
    }
  }

  function renderDuplicates() {
    const groups = state.dupGroups;
    const badge = $('dup-badge-summary');
    const counter = $('dup-selected-counter');
    const container = $('dup-results');
    const emptySub = $('dup-empty-sub');

    const totalExtra = groups.reduce((acc, g) => acc + Math.max(0, (g.items || []).length - 1), 0);
    const totalExtraBytes = groups.reduce(
      (acc, g) => acc + Math.max(0, (g.items || []).length - 1) * (Number(g.file_size) || 0),
      0
    );

    if (badge) {
      if (groups.length > 0) {
        badge.textContent = `${groups.length} ${groups.length === 1 ? 'group' : 'groups'} · ${totalExtra} extra ${totalExtra === 1 ? 'copy' : 'copies'} · ${formatBytes(totalExtraBytes)}`;
        badge.hidden = false;
      } else {
        badge.hidden = true;
      }
    }

    let selBytes = 0;
    for (const g of groups) {
      const size = Number(g.file_size) || 0;
      for (const it of g.items || []) {
        if (state.dupSelected.has(it.video_id)) {
          selBytes += size;
        }
      }
    }

    if (counter) {
      counter.textContent = `${state.dupSelected.size} selected · ${formatBytes(selBytes)} to free`;
    }

    if (emptySub) {
      emptySub.textContent =
        state.dupTotalChecked > 0
          ? `All ${formatCount(state.dupTotalChecked)} indexed videos across your mounted folders are unique.`
          : 'All indexed videos across your mounted folders are unique.';
    }

    if (groups.length === 0) {
      if (container) container.innerHTML = '';
      setDupPanelMode('empty');
      updateDupActionState();
      return;
    }

    setDupPanelMode('results');

    if (container) {
      container.innerHTML = groups
        .map((g) => {
          const items = Array.isArray(g.items) ? g.items : [];
          const keeperId = pickDupKeeperId(g);
          const allSelected = items.length > 0 && items.every((it) => state.dupSelected.has(it.video_id));
          const resolution =
            g.width && g.height ? `${Number(g.width)}×${Number(g.height)}` : 'Unknown res';
          const duration = formatDuration(g.duration_ms);
          const sizeEach = formatBytes(g.file_size);
          const shortHash = formatShortHash(g.sha256_hex);

          const warningHtml = allSelected
            ? `<div class="dup-group-warning">Warning: every copy in this group is selected — no copy will remain.</div>`
            : '';

          const rowsHtml = items
            .map((it) => {
              const isKeep = it.video_id === keeperId;
              const checked = state.dupSelected.has(it.video_id);
              const safeId = escapeHtml(it.video_id);
              const safeTitle = escapeHtml(it.title || it.file_name || 'Untitled');
              const safePath = escapeHtml(it.full_path || it.rel_path || '');
              const pillHtml = isKeep
                ? `<span class="dup-pill-keep">Keep</span>`
                : `<span class="dup-pill-dup">Duplicate</span>`;
              const safeDate = escapeHtml(formatShortDate(it.mtime_secs));

              return `
                <label class="dup-item-row">
                  <input type="checkbox" data-video-id="${safeId}" ${checked ? 'checked' : ''} />
                  <div class="dup-item-main">
                    <div class="dup-item-title-line">
                      <span class="dup-item-title" title="${safeTitle}">${safeTitle}</span>
                      ${pillHtml}
                    </div>
                    <div class="dup-item-path mono" title="${safePath}">${safePath}</div>
                  </div>
                  <span class="dup-item-date mono tabular">${safeDate}</span>
                </label>
              `;
            })
            .join('');

          return `
            <div class="dup-group">
              <div class="dup-group-header">
                <div class="dup-group-meta">
                  <span class="dup-group-count">${items.length} identical copies</span>
                  <span class="dup-group-specs mono tabular">${escapeHtml(resolution)} · ${escapeHtml(duration)} · ${escapeHtml(sizeEach)} each</span>
                </div>
                <span class="dup-group-hash mono">SHA-256 ${escapeHtml(shortHash)}</span>
              </div>
              ${warningHtml}
              <div class="dup-group-items">
                ${rowsHtml}
              </div>
            </div>
          `;
        })
        .join('');
    }

    updateDupActionState();
  }

  function hideDupConfirmBar() {
    const bar = $('dup-confirm-bar');
    if (bar) bar.hidden = true;
  }

  function selectAllDuplicates() {
    state.dupSelected.clear();
    for (const g of state.dupGroups) {
      const keeperId = pickDupKeeperId(g);
      for (const it of g.items || []) {
        if (it.video_id !== keeperId) {
          state.dupSelected.add(it.video_id);
        }
      }
    }
    hideDupConfirmBar();
    renderDuplicates();
  }

  function clearDuplicateSelection() {
    state.dupSelected.clear();
    hideDupConfirmBar();
    renderDuplicates();
  }

  function openDuplicatesModal() {
    const modal = $('modal-duplicates');
    if (!modal) return;
    hideDupConfirmBar();
    const ruleSelect = $('dup-keep-rule');
    if (ruleSelect) ruleSelect.value = state.dupKeepRule;
    modal.hidden = false;
    scanDuplicates();
  }

  function closeDuplicatesModal() {
    if (state.dupDeleting) return;
    hideDupConfirmBar();
    const modal = $('modal-duplicates');
    if (modal) modal.hidden = true;
  }

  async function scanDuplicates() {
    if (state.dupBusy || state.dupDeleting) return;
    state.dupBusy = true;
    state.dupError = null;
    state.dupSelected.clear();
    hideDupConfirmBar();
    const badge = $('dup-badge-summary');
    if (badge) badge.hidden = true;
    setDupPanelMode('scanning');
    setControlsEnabled(state.connected);
    updateDupActionState();

    try {
      const resp = await invoke('scan_duplicates');
      const groups = resp && Array.isArray(resp.groups) ? resp.groups : [];
      state.dupGroups = groups;
      state.dupTotalChecked = Number(resp && resp.total_videos_checked) || 0;

      if (groups.length > 0) {
        selectAllDuplicates();
      } else {
        renderDuplicates();
      }
    } catch (err) {
      const msg = formatError(err);
      state.dupError = msg;
      const errEl = $('dup-error');
      if (errEl) {
        errEl.innerHTML = `<strong>Scan failed:</strong> ${escapeHtml(msg)}`;
      }
      setDupPanelMode('error');
    } finally {
      state.dupBusy = false;
      setControlsEnabled(state.connected);
      updateDupActionState();
    }
  }

  function promptDeleteDuplicates() {
    if (state.dupSelected.size === 0 || state.dupBusy || state.dupDeleting) return;
    const useTrash = Boolean($('dup-opt-trash') && $('dup-opt-trash').checked);
    let selBytes = 0;
    for (const g of state.dupGroups) {
      const size = Number(g.file_size) || 0;
      for (const it of g.items || []) {
        if (state.dupSelected.has(it.video_id)) selBytes += size;
      }
    }
    const textEl = $('dup-confirm-text');
    if (textEl) {
      textEl.textContent = `${useTrash ? 'Move' : 'Permanently delete'} ${state.dupSelected.size} file(s) (${formatBytes(selBytes)}) ${useTrash ? 'to Trash' : 'from disk'}?`;
    }
    const bar = $('dup-confirm-bar');
    if (bar) bar.hidden = false;
  }

  async function deleteSelectedDuplicates() {
    if (state.dupSelected.size === 0 || state.dupDeleting) return;
    const videoIds = Array.from(state.dupSelected);
    const moveToTrash = Boolean($('dup-opt-trash') && $('dup-opt-trash').checked);

    state.dupDeleting = true;
    state.dupBusy = true;
    setControlsEnabled(state.connected);
    updateDupActionState();

    try {
      const resp = await invoke('delete_duplicates', { videoIds, moveToTrash });
      const deletedIds = new Set(resp && Array.isArray(resp.deleted_ids) ? resp.deleted_ids : []);
      const freedBytes = Number(resp && resp.freed_bytes) || 0;
      const usedTrash = Boolean(resp && resp.used_trash);
      const failed = resp && Array.isArray(resp.failed) ? resp.failed : [];

      for (const id of deletedIds) {
        state.dupSelected.delete(id);
      }

      state.dupGroups = state.dupGroups
        .map((g) => ({
          ...g,
          items: (g.items || []).filter((it) => !deletedIds.has(it.video_id)),
        }))
        .filter((g) => g.items.length > 1);

      hideDupConfirmBar();
      renderDuplicates();

      if (failed.length > 0 && deletedIds.size === 0) {
        const firstErr = failed[0] && failed[0].error ? failed[0].error : 'Unknown error';
        showToast(`Failed to delete ${failed.length} file(s): ${firstErr}`, 'error');
      } else if (failed.length > 0) {
        const firstErr = failed[0] && failed[0].error ? failed[0].error : 'Unknown error';
        showToast(
          `${usedTrash ? 'Moved' : 'Deleted'} ${deletedIds.size} file(s) (${formatBytes(freedBytes)}); ${failed.length} failed: ${firstErr}`,
          'error'
        );
      } else {
        showToast(
          `${usedTrash ? 'Moved' : 'Deleted'} ${deletedIds.size} duplicate file(s) (${formatBytes(freedBytes)}) ${usedTrash ? 'to Trash' : 'from disk'}.`,
          'success'
        );
      }

      await fetchStatus();
    } catch (err) {
      showToast(`Delete failed: ${formatError(err)}`, 'error');
    } finally {
      state.dupDeleting = false;
      state.dupBusy = false;
      setControlsEnabled(state.connected);
      updateDupActionState();
    }
  }

  // --- Data Fetching & Polling ---

  async function refreshLogs() {
    if (!state.connected) return;
    try {
      const resp = await invoke('get_logs');
      state.logs = resp && Array.isArray(resp.entries) ? resp.entries : [];
      renderLogs();
    } catch (err) {
      showToast(`Failed to load logs: ${formatError(err)}`, 'error');
    }
  }

  async function fetchStatus() {
    if (state.pollingInFlight || !state.tauriAvailable) return;
    state.pollingInFlight = true;
    try {
      const status = await invoke('get_status');
      state.status = status;
      state.connected = true;
      state.lastError = null;
      renderAll();

      if ($('logs-details').open) {
        try {
          const resp = await invoke('get_logs');
          state.logs = resp && Array.isArray(resp.entries) ? resp.entries : [];
          renderLogs();
        } catch {
          // Keep existing logs if transient fetch fails
        }
      }
    } catch (err) {
      state.connected = false;
      state.lastError = formatError(err);
      renderAll();
    } finally {
      state.pollingInFlight = false;
    }
  }

  function scheduleNextPoll() {
    if (state.pollTimer !== null) {
      window.clearTimeout(state.pollTimer);
    }
    if (!state.tauriAvailable) return;
    state.pollTimer = window.setTimeout(async () => {
      await fetchStatus();
      scheduleNextPoll();
    }, POLL_INTERVAL_MS);
  }

  // --- Actions ---

  async function handleStartPairing() {
    try {
      const session = await invoke('start_pairing');
      if (!session) throw new Error('Daemon returned no pairing session.');
      openPairingModal(session);
      await fetchStatus();
    } catch (err) {
      showToast(`Could not start pairing: ${formatError(err)}`, 'error');
    }
  }

  async function copyTextToClipboard(text) {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      try {
        await navigator.clipboard.writeText(text);
        return;
      } catch (_err) {
        // Fall through to legacy textarea fallback.
      }
    }

    const textarea = document.createElement('textarea');
    textarea.value = text;
    textarea.setAttribute('readonly', '');
    textarea.style.position = 'fixed';
    textarea.style.top = '-9999px';
    textarea.style.left = '-9999px';
    document.body.appendChild(textarea);
    try {
      textarea.select();
      textarea.setSelectionRange(0, text.length);
      const ok = document.execCommand('copy');
      if (!ok) throw new Error('Clipboard copy was rejected.');
    } finally {
      textarea.remove();
    }
  }

  async function handleCopyPairingLink() {
    const uri = state.activePairing && state.activePairing.qr_uri;
    if (!uri) {
      showToast('No active pairing link to copy.', 'error');
      return;
    }
    try {
      await copyTextToClipboard(uri);
      showToast('Pairing link copied', 'success');
    } catch (err) {
      showToast(`Could not copy pairing link: ${formatError(err)}`, 'error');
    }
  }

  async function handleCancelPairing() {
    try {
      await invoke('cancel_pairing');
      closePairingModal();
      showToast('Pairing session cancelled.');
      await fetchStatus();
    } catch (err) {
      showToast(`Could not cancel pairing: ${formatError(err)}`, 'error');
    }
  }

  async function handleAddFolder() {
    try {
      const pickedPath = await invoke('pick_folder');
      if (!pickedPath) return;
      const parts = String(pickedPath).replace(/\/+$/, '').split('/');
      const defaultLabel = parts[parts.length - 1] || null;
      await invoke('add_root', { path: pickedPath, label: defaultLabel });
      showToast('Folder added. Scanning in background…', 'success');
      await fetchStatus();
    } catch (err) {
      showToast(`Could not add folder: ${formatError(err)}`, 'error');
    }
  }

  async function handleRescanRoot(rootId) {
    try {
      await invoke('rescan_root', { rootId: rootId ?? null });
      showToast(rootId ? 'Folder rescan started.' : 'Library rescan started.', 'success');
      await fetchStatus();
    } catch (err) {
      showToast(`Rescan failed: ${formatError(err)}`, 'error');
    }
  }

  async function handleConfirmRemoveRoot() {
    const root = state.pendingRemoveRoot;
    if (!root) return;
    closeRemoveRootModal();
    try {
      await invoke('remove_root', { rootId: root.id });
      showToast('Folder removed from index. Files on disk were not deleted.', 'success');
      await fetchStatus();
    } catch (err) {
      showToast(`Could not remove folder: ${formatError(err)}`, 'error');
    }
  }

  async function handleRevokeDevice(deviceId) {
    try {
      await invoke('revoke_device', { deviceId });
      showToast('Device revoked.', 'success');
      await fetchStatus();
    } catch (err) {
      showToast(`Could not revoke device: ${formatError(err)}`, 'error');
    }
  }

  async function handleToggleAutostart(event) {
    const enabled = Boolean(event.target.checked);
    try {
      await invoke('set_autostart', { enabled });
      showToast(enabled ? 'Autostart enabled.' : 'Autostart disabled.', 'success');
      await fetchStatus();
    } catch (err) {
      event.target.checked = !enabled;
      showToast(`Could not update autostart: ${formatError(err)}`, 'error');
    }
  }

  async function handleToggleDirectWifi(event) {
    const wantEnable = Boolean(event.target.checked);
    const dw = state.status && state.status.direct_wifi;

    if (wantEnable && dw && dw.wifi_connected_to_ap && !dw.ethernet_active) {
      const ssidNote = dw.ssid ? ` (${dw.ssid})` : '';
      openWifiConsentModal(
        `Your PC is currently connected to Wi-Fi${ssidNote} with no active Ethernet uplink. Switching the Wi-Fi adapter to Direct Wi-Fi mode may temporarily disconnect your internet access.`
      );
      return;
    }

    await applyDirectWifi(wantEnable, false, event.target);
  }

  async function applyDirectWifi(enabled, userConsentedWifiDisruption, toggleEl) {
    try {
      await invoke('set_direct_wifi', { enabled, userConsentedWifiDisruption });
      showToast(enabled ? 'Direct Wi-Fi enabled.' : 'Direct Wi-Fi disabled.', 'success');
      await fetchStatus();
    } catch (err) {
      if (toggleEl) toggleEl.checked = !enabled;
      const msg = formatError(err);
      if (enabled && !userConsentedWifiDisruption && /consent|disrupt|wi-fi/i.test(msg)) {
        openWifiConsentModal(msg);
      } else {
        showToast(`Direct Wi-Fi error: ${msg}`, 'error');
      }
    }
  }

  async function loadUnderpassServers() {
    if (!state.tauriAvailable) return;
    try {
      const servers = await invoke('list_underpass_servers');
      state.underpassServers = Array.isArray(servers) ? servers : [];
      if (state.underpassServers.length > 0 && state.selectedServerHost === null) {
        state.selectedServerHost = state.underpassServers[0].host;
      }
      renderRelay(state.status);
    } catch {
      state.underpassServers = [];
      renderRelay(state.status);
    }
  }

  async function handleInstallRelay() {
    if (state.relayBusy) return;
    const hostInput = $('relay-host');
    const userInput = $('relay-user');
    const portInput = $('relay-port');
    const passwordInput = $('relay-password');

    const host = (state.selectedServerHost || (hostInput && hostInput.value) || '').trim();
    const user = ((userInput && userInput.value) || 'root').trim() || 'root';
    const port = Number.parseInt((portInput && portInput.value) || '22', 10);
    const rawPassword = passwordInput ? passwordInput.value : '';
    const password = rawPassword.length > 0 ? rawPassword : null;

    if (!host) {
      state.relayInstallError = 'Enter a server host or select an Underpass VPS.';
      renderRelay(state.status);
      return;
    }
    if (!Number.isFinite(port) || port < 1 || port > 65535) {
      state.relayInstallError = 'SSH port must be between 1 and 65535.';
      renderRelay(state.status);
      return;
    }

    if (passwordInput) passwordInput.value = '';
    state.relayBusy = true;
    state.relayInstallError = null;
    renderRelay(state.status);

    try {
      await invoke('install_remote_relay', { host, port, user, password });
      showToast('Spool relay installed and configured.', 'success');
      await fetchStatus();
    } catch (err) {
      const msg = formatError(err);
      state.relayInstallError = msg;
      showToast(`Relay install failed: ${msg}`, 'error');
    } finally {
      state.relayBusy = false;
      renderRelay(state.status);
    }
  }

  async function handleRemoveRelay() {
    if (state.relayBusy) return;
    const relay = (state.status && state.status.relay) || {};
    const host = relay.host || null;
    const userInput = $('relay-user');
    const portInput = $('relay-port');
    const passwordInput = $('relay-password');

    const user = ((userInput && userInput.value) || 'root').trim() || 'root';
    const parsedPort = Number.parseInt((portInput && portInput.value) || '22', 10);
    const port = Number.isFinite(parsedPort) && parsedPort >= 1 && parsedPort <= 65535 ? parsedPort : 22;
    const rawPassword = passwordInput ? passwordInput.value : '';
    const password = rawPassword.length > 0 ? rawPassword : null;

    if (passwordInput) passwordInput.value = '';
    state.relayBusy = true;
    renderRelay(state.status);

    try {
      await invoke('remove_remote_relay', { host, port, user, password });
      showToast('Relay removed.', 'success');
      await fetchStatus();
    } catch (err) {
      showToast(`Relay removal notice: ${formatError(err)}`, 'error');
      await fetchStatus();
    } finally {
      state.relayBusy = false;
      renderRelay(state.status);
    }
  }

  async function handleEnableBootLinger() {
    if (state.enablingLinger) return;
    state.enablingLinger = true;
    renderLingerBanner(state.status);

    try {
      await invoke('enable_boot_linger');
      showToast('Cold-boot lingering enabled.', 'success');
      await fetchStatus();
    } catch (err) {
      showToast(`Could not enable cold-boot lingering: ${formatError(err)}`, 'error');
    } finally {
      state.enablingLinger = false;
      renderLingerBanner(state.status);
    }
  }

  // --- Updates ---

  function showUpdateBanner(result) {
    const banner = $('update-banner');
    const title = $('update-banner-title');
    const notes = $('update-banner-notes');
    const installBtn = $('btn-install-update');
    if (!banner || !title || !notes || !installBtn) return;

    title.textContent = `Spool v${result.available_version} is available`;

    const noteParts = [];
    if (result.notes) {
      const shortNotes = result.notes.length > 220
        ? `${result.notes.slice(0, 220).trimEnd()}…`
        : result.notes;
      noteParts.push(escapeHtml(shortNotes));
    }
    if (!result.can_self_install) {
      noteParts.push(`Download from <a href="${escapeHtml(RELEASES_URL)}" target="_blank" rel="noopener noreferrer">${escapeHtml(RELEASES_URL)}</a>`);
    }

    if (noteParts.length > 0) {
      notes.innerHTML = noteParts.join(' · ');
      notes.hidden = false;
    } else {
      notes.innerHTML = '';
      notes.hidden = true;
    }

    installBtn.disabled = !result.can_self_install;
    installBtn.textContent = 'Install & Restart';
    banner.hidden = false;
  }

  function hideUpdateBanner() {
    const banner = $('update-banner');
    if (banner) banner.hidden = true;
  }

  async function handleCheckUpdates() {
    if (state.checkingUpdates || state.installingUpdate) return;
    const btn = $('btn-check-updates');
    if (!btn) return;

    state.checkingUpdates = true;
    const originalLabel = btn.textContent;
    btn.textContent = 'Checking…';
    btn.disabled = true;

    try {
      const result = await invoke('check_update');
      if (!result || !result.available_version) {
        hideUpdateBanner();
        const ver = (result && result.current_version) || '';
        showToast(ver ? `Spool v${ver} is up to date` : 'Spool is up to date', 'success');
      } else {
        showUpdateBanner(result);
      }
    } catch (err) {
      showToast(`Could not check for updates: ${formatError(err)}`, 'error');
    } finally {
      state.checkingUpdates = false;
      btn.textContent = originalLabel;
      btn.disabled = false;
    }
  }

  async function handleInstallUpdate() {
    if (state.installingUpdate) return;
    const btn = $('btn-install-update');
    if (!btn) return;

    state.installingUpdate = true;
    const originalLabel = btn.textContent;
    btn.textContent = 'Installing…';
    btn.disabled = true;

    try {
      await invoke('install_update');
    } catch (err) {
      state.installingUpdate = false;
      btn.textContent = originalLabel;
      btn.disabled = false;
      showToast(`Update failed: ${formatError(err)}`, 'error');
    }
  }

  // --- Wire Events ---

  function bindEvents() {
    $('btn-check-updates').addEventListener('click', handleCheckUpdates);
    $('btn-dismiss-update').addEventListener('click', hideUpdateBanner);
    $('btn-install-update').addEventListener('click', handleInstallUpdate);

    $('btn-refresh').addEventListener('click', () => {
      if (state.tauriAvailable) {
        fetchStatus();
      } else {
        state.tauriAvailable = hasTauri();
        if (state.tauriAvailable) {
          fetchStatus().then(scheduleNextPoll);
        }
      }
    });

    $('btn-pair-phone').addEventListener('click', handleStartPairing);
    $('btn-pair-link').addEventListener('click', handleStartPairing);
    $('btn-find-duplicates').addEventListener('click', openDuplicatesModal);
    $('btn-add-folder').addEventListener('click', handleAddFolder);
    $('btn-rescan-all').addEventListener('click', () => handleRescanRoot(null));
    $('toggle-autostart').addEventListener('change', handleToggleAutostart);
    $('toggle-direct-wifi').addEventListener('change', handleToggleDirectWifi);
    $('btn-refresh-logs').addEventListener('click', refreshLogs);
    $('btn-enable-linger').addEventListener('click', handleEnableBootLinger);
    $('btn-relay-install').addEventListener('click', handleInstallRelay);
    $('btn-relay-remove').addEventListener('click', handleRemoveRelay);

    $('relay-server-chips').addEventListener('click', (event) => {
      const btn = event.target.closest('button[data-action]');
      if (!btn) return;
      const action = btn.getAttribute('data-action');
      if (action === 'select-relay-server') {
        state.selectedServerHost = btn.getAttribute('data-host') || null;
        state.relayInstallError = null;
        renderRelay(state.status);
      } else if (action === 'select-relay-custom') {
        state.selectedServerHost = null;
        state.relayInstallError = null;
        renderRelay(state.status);
        const hostInput = $('relay-host');
        if (hostInput) hostInput.focus();
      }
    });

    $('logs-details').addEventListener('toggle', (event) => {
      if (event.target.open && state.connected) {
        refreshLogs();
      }
    });

    // Delegated clicks for roots list
    $('roots-list').addEventListener('click', (event) => {
      const btn = event.target.closest('button[data-action]');
      if (!btn) return;
      const action = btn.getAttribute('data-action');
      const rootId = btn.getAttribute('data-root-id');
      if (!rootId) return;

      if (action === 'rescan-root') {
        handleRescanRoot(rootId);
      } else if (action === 'remove-root') {
        const roots = state.status && Array.isArray(state.status.roots) ? state.status.roots : [];
        const root = roots.find((r) => r.id === rootId);
        if (root) openRemoveRootModal(root);
      }
    });

    // Delegated clicks for devices list
    $('devices-list').addEventListener('click', (event) => {
      const btn = event.target.closest('button[data-action="revoke-device"]');
      if (!btn) return;
      const deviceId = btn.getAttribute('data-device-id');
      if (deviceId) handleRevokeDevice(deviceId);
    });

    // Pairing modal controls
    $('btn-copy-pair-link').addEventListener('click', handleCopyPairingLink);
    $('btn-qr-close').addEventListener('click', closePairingModal);
    $('btn-qr-close-x').addEventListener('click', closePairingModal);
    $('btn-qr-cancel').addEventListener('click', handleCancelPairing);
    $('qr-modal').addEventListener('click', (event) => {
      if (event.target === event.currentTarget) closePairingModal();
    });

    // Remove root modal controls
    $('btn-remove-close-x').addEventListener('click', closeRemoveRootModal);
    $('btn-remove-cancel').addEventListener('click', closeRemoveRootModal);
    $('btn-remove-confirm').addEventListener('click', handleConfirmRemoveRoot);
    $('remove-root-modal').addEventListener('click', (event) => {
      if (event.target === event.currentTarget) closeRemoveRootModal();
    });

    // Direct Wi-Fi consent modal controls
    $('btn-wifi-close-x').addEventListener('click', closeWifiConsentModal);
    $('btn-wifi-cancel').addEventListener('click', closeWifiConsentModal);
    $('wifi-consent-checkbox').addEventListener('change', (event) => {
      $('btn-wifi-confirm').disabled = !event.target.checked;
    });
    $('btn-wifi-confirm').addEventListener('click', async () => {
      if (!$('wifi-consent-checkbox').checked) return;
      $('wifi-consent-modal').hidden = true;
      await applyDirectWifi(true, true, $('toggle-direct-wifi'));
    });
    $('wifi-consent-modal').addEventListener('click', (event) => {
      if (event.target === event.currentTarget) closeWifiConsentModal();
    });

    // Duplicate finder modal controls
    $('btn-dup-close').addEventListener('click', closeDuplicatesModal);
    $('btn-dup-cancel').addEventListener('click', closeDuplicatesModal);
    $('btn-dup-rescan').addEventListener('click', scanDuplicates);
    $('btn-dup-select-all').addEventListener('click', selectAllDuplicates);
    $('btn-dup-clear').addEventListener('click', clearDuplicateSelection);
    $('dup-keep-rule').addEventListener('change', (event) => {
      state.dupKeepRule = event.target.value || 'oldest';
      if (state.dupSelected.size > 0) selectAllDuplicates();
      else renderDuplicates();
    });
    $('dup-results').addEventListener('change', (event) => {
      const cb = event.target;
      if (!cb || cb.tagName !== 'INPUT' || cb.type !== 'checkbox') return;
      const videoId = cb.getAttribute('data-video-id');
      if (!videoId) return;
      if (cb.checked) state.dupSelected.add(videoId);
      else state.dupSelected.delete(videoId);
      hideDupConfirmBar();
      renderDuplicates();
    });
    $('btn-dup-delete').addEventListener('click', promptDeleteDuplicates);
    $('btn-dup-confirm-cancel').addEventListener('click', hideDupConfirmBar);
    $('btn-dup-confirm-go').addEventListener('click', deleteSelectedDuplicates);
    $('modal-duplicates').addEventListener('click', (event) => {
      if (event.target === event.currentTarget && !state.dupDeleting) {
        closeDuplicatesModal();
      }
    });

    // Escape closes top open modal
    document.addEventListener('keydown', (event) => {
      if (event.key !== 'Escape') return;
      if (!$('modal-duplicates').hidden) {
        if (!state.dupDeleting) closeDuplicatesModal();
      } else if (!$('wifi-consent-modal').hidden) closeWifiConsentModal();
      else if (!$('remove-root-modal').hidden) closeRemoveRootModal();
      else if (!$('qr-modal').hidden) closePairingModal();
    });
  }

  // --- Init ---

  function init() {
    state.tauriAvailable = hasTauri();
    bindEvents();
    renderAll();

    if (state.tauriAvailable) {
      loadUnderpassServers();
      fetchStatus().then(scheduleNextPoll);
    }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
