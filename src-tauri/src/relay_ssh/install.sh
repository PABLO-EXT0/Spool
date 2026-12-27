#!/usr/bin/env bash
set -euo pipefail

export LC_ALL=C
export PATH="${PATH:-/usr/local/bin:/usr/bin:/bin}:/usr/sbin:/sbin"

# Spool isolated relay installer.
# Installs ONLY Spool's own spool-relay user, config, binary, systemd unit, and
# single TCP firewall rule (47821..47830). Never touches Backseat or Underpass.

SERVICE_USER="spool-relay"
CONFIG_DIR="/etc/spool-relay"
KEY_FILE="${CONFIG_DIR}/key"
PORT_FILE="${CONFIG_DIR}/port"
FW_FILE="${CONFIG_DIR}/firewall"
BIN_DEST="/usr/local/bin/spool-relay"
UNIT_PATH="/etc/systemd/system/spool-relay.service"
PORT_START=47821
PORT_END=47830

BIN_SRC="${1:-}"
KEY_SRC="${2:-}"

UNIT_CREATED=0
BIN_INSTALLED=0
CONFIG_CREATED=0
FW_ADDED_KIND=""
FW_ADDED_PORT=""

fail() {
    local reason="${1:-unknown}"
    echo "fail ${reason}"
    exit 1
}

rollback() {
    local status=$?
    if [[ $status -eq 0 ]]; then
        return 0
    fi

    if [[ "$UNIT_CREATED" -eq 1 ]]; then
        systemctl stop spool-relay.service >/dev/null 2>&1 || true
        systemctl disable spool-relay.service >/dev/null 2>&1 || true
        rm -f "$UNIT_PATH"
        systemctl daemon-reload >/dev/null 2>&1 || true
    fi

    if [[ "$FW_ADDED_KIND" == "ufw" && -n "$FW_ADDED_PORT" ]]; then
        ufw --force delete allow "${FW_ADDED_PORT}/tcp" >/dev/null 2>&1 || true
    elif [[ "$FW_ADDED_KIND" == "firewalld" && -n "$FW_ADDED_PORT" ]]; then
        firewall-cmd --permanent --remove-port="${FW_ADDED_PORT}/tcp" >/dev/null 2>&1 || true
        firewall-cmd --reload >/dev/null 2>&1 || true
    fi

    if [[ "$BIN_INSTALLED" -eq 1 ]]; then
        rm -f "$BIN_DEST"
    fi

    if [[ "$CONFIG_CREATED" -eq 1 ]]; then
        rm -rf "$CONFIG_DIR"
    fi
}
trap rollback EXIT

if [[ "$(id -u)" -ne 0 ]]; then
    fail "not_root"
fi

if ! command -v systemctl >/dev/null 2>&1; then
    fail "no_systemd"
fi

if [[ -z "$BIN_SRC" || ! -f "$BIN_SRC" ]]; then
    fail "missing_binary"
fi

if [[ -z "$KEY_SRC" || ! -f "$KEY_SRC" ]]; then
    fail "missing_key"
fi

port_is_in_range() {
    local p="$1"
    [[ "$p" =~ ^[0-9]+$ ]] && (( p >= PORT_START && p <= PORT_END ))
}

port_is_free() {
    local p="$1"
    if command -v ss >/dev/null 2>&1; then
        ! ss -H -ltn "sport = :${p}" 2>/dev/null | grep -q .
    elif command -v netstat >/dev/null 2>&1; then
        ! netstat -ltn 2>/dev/null | awk '{print $4}' | grep -Eq "[:.]${p}$"
    else
        python3 - "$p" <<'PY' >/dev/null 2>&1
import socket, sys
port = int(sys.argv[1])
s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
try:
    s.bind(("0.0.0.0", port))
except OSError:
    sys.exit(1)
finally:
    s.close()
PY
    fi
}

CHOSEN_PORT=""
if [[ -f "$PORT_FILE" ]]; then
    PREV_PORT="$(tr -d '[:space:]' < "$PORT_FILE" || true)"
    if port_is_in_range "$PREV_PORT" && port_is_free "$PREV_PORT"; then
        CHOSEN_PORT="$PREV_PORT"
    fi
fi

if [[ -z "$CHOSEN_PORT" ]]; then
    for (( p = PORT_START; p <= PORT_END; p++ )); do
        if port_is_free "$p"; then
            CHOSEN_PORT="$p"
            break
        fi
    done
fi

if [[ -z "$CHOSEN_PORT" ]]; then
    fail "no_free_port"
fi

if ! id -u "$SERVICE_USER" >/dev/null 2>&1; then
    if ! useradd --system --no-create-home --shell /usr/sbin/nologin "$SERVICE_USER" >/dev/null 2>&1; then
        useradd --system --no-create-home --shell /sbin/nologin "$SERVICE_USER" >/dev/null 2>&1 || fail "user_create_failed"
    fi
fi

# Stop any previous spool-relay before replacing the binary.
if systemctl is-active --quiet spool-relay.service >/dev/null 2>&1; then
    systemctl stop spool-relay.service >/dev/null 2>&1 || true
fi

if [[ ! -d "$CONFIG_DIR" ]]; then
    CONFIG_CREATED=1
fi
install -d -m 0750 -o root -g "$SERVICE_USER" "$CONFIG_DIR"
install -m 0400 -o "$SERVICE_USER" -g "$SERVICE_USER" "$KEY_SRC" "$KEY_FILE"
printf '%s\n' "$CHOSEN_PORT" > "$PORT_FILE"
chmod 0644 "$PORT_FILE"

install -m 0755 -o root -g root "$BIN_SRC" "$BIN_DEST"
BIN_INSTALLED=1

# Open only this single TCP port for Spool; never modify other rules.
FW_RECORD="none"
if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | head -n 1 | grep -qi "active"; then
    if ! ufw allow "${CHOSEN_PORT}/tcp" comment 'Spool relay' >/dev/null 2>&1; then
        fail "ufw_failed"
    fi
    FW_RECORD="ufw:${CHOSEN_PORT}"
    FW_ADDED_KIND="ufw"
    FW_ADDED_PORT="$CHOSEN_PORT"
elif command -v firewall-cmd >/dev/null 2>&1 && systemctl is-active --quiet firewalld >/dev/null 2>&1; then
    if ! firewall-cmd --permanent --add-port="${CHOSEN_PORT}/tcp" >/dev/null 2>&1; then
        fail "firewalld_failed"
    fi
    if ! firewall-cmd --reload >/dev/null 2>&1; then
        fail "firewalld_reload_failed"
    fi
    FW_RECORD="firewalld:${CHOSEN_PORT}"
    FW_ADDED_KIND="firewalld"
    FW_ADDED_PORT="$CHOSEN_PORT"
fi
printf '%s\n' "$FW_RECORD" > "$FW_FILE"
chmod 0644 "$FW_FILE"

cat > "$UNIT_PATH" <<EOF
[Unit]
Description=Spool Relay Service
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=${SERVICE_USER}
Group=${SERVICE_USER}
ExecStart=${BIN_DEST} --port ${CHOSEN_PORT} --key-file ${KEY_FILE}
Restart=on-failure
RestartSec=3

NoNewPrivileges=yes
CapabilityBoundingSet=
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
PrivateDevices=yes
ProtectKernelTunables=yes
MemoryDenyWriteExecute=yes
RestrictAddressFamilies=AF_INET AF_INET6
MemoryMax=128M
TasksMax=64
LimitNOFILE=1024

[Install]
WantedBy=multi-user.target
EOF
UNIT_CREATED=1
chmod 0644 "$UNIT_PATH"

systemctl daemon-reload >/dev/null 2>&1 || fail "daemon_reload_failed"
systemctl enable spool-relay.service >/dev/null 2>&1 || fail "enable_failed"
systemctl restart spool-relay.service >/dev/null 2>&1 || fail "start_failed"

for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
    sleep 0.5
    if systemctl is-active --quiet spool-relay.service >/dev/null 2>&1 && ! port_is_free "$CHOSEN_PORT"; then
        echo "port ${CHOSEN_PORT}"
        exit 0
    fi
done
journalctl -u spool-relay.service -n 5 --no-pager >&2 || true
fail "service_not_active"
