#!/usr/bin/env bash
set -euo pipefail

export LC_ALL=C
export PATH="${PATH:-/usr/local/bin:/usr/bin:/bin}:/usr/sbin:/sbin"

# Spool isolated relay uninstaller.
# Removes ONLY Spool's spool-relay service, binary, config, and recorded port rule.
# Never touches Backseat or Underpass.

CONFIG_DIR="/etc/spool-relay"
FW_FILE="${CONFIG_DIR}/firewall"
BIN_DEST="/usr/local/bin/spool-relay"
UNIT_PATH="/etc/systemd/system/spool-relay.service"

if [[ "$(id -u)" -ne 0 ]]; then
    echo "fail not_root"
    exit 1
fi

if command -v systemctl >/dev/null 2>&1; then
    systemctl stop spool-relay.service >/dev/null 2>&1 || true
    systemctl disable spool-relay.service >/dev/null 2>&1 || true
    if [[ -f "$UNIT_PATH" ]]; then
        rm -f "$UNIT_PATH"
    fi
    systemctl daemon-reload >/dev/null 2>&1 || true
fi

if [[ -f "$FW_FILE" ]]; then
    FW_RECORD="$(tr -d '[:space:]' < "$FW_FILE" || true)"
    case "$FW_RECORD" in
        ufw:*)
            PORT="${FW_RECORD#ufw:}"
            if [[ "$PORT" =~ ^[0-9]+$ ]] && command -v ufw >/dev/null 2>&1; then
                ufw --force delete allow "${PORT}/tcp" >/dev/null 2>&1 || true
            fi
            ;;
        firewalld:*)
            PORT="${FW_RECORD#firewalld:}"
            if [[ "$PORT" =~ ^[0-9]+$ ]] && command -v firewall-cmd >/dev/null 2>&1; then
                firewall-cmd --permanent --remove-port="${PORT}/tcp" >/dev/null 2>&1 || true
                firewall-cmd --reload >/dev/null 2>&1 || true
            fi
            ;;
    esac
fi

rm -f "$BIN_DEST"
rm -rf "$CONFIG_DIR"

echo "removed"
