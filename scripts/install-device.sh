#!/usr/bin/env bash
set -euo pipefail

# Swonal All-in-One Tonal Device Installer
# Installs: Native Swonal Kiosk APK, Termux (Android 5/6), optional Bromite 108 APK, librespot, and tonal-daemon (assumes Magisk is already installed)
# Usage:
#   ./scripts/install-device.sh [--target 192.168.1.50:5555] [--standalone | --server-url https://swonal.example.com] [--apk-dir packages/device-assets] [--kiosk-apk path/to/swonal-kiosk.apk] [--sync|--fast] [--clean-disk] [--skip-apks] [--skip-librespot] [--skip-daemon]
# Options:
#   --standalone                    Configure Swonal Kiosk in Serverless Standalone Mode (default)
#   --server-url URL                Optionally pair Kiosk with a Home/Cloud Sync server URL
#   --sync, --fast, --incremental   Incrementally push only modified daemon files (via adb push --sync) and restart service
#   --clean-disk                    Purge temporary files, caches, and truncate oversized logs on device

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
APK_DIR="${ROOT_DIR}/packages/device-assets"
KIOSK_APK=""
ADB_TARGET=""
SERVER_URL=""
USE_BROMITE=0
ALLOW_DEBUG=0
ALLOW_DOWNGRADE=0
CLEAN_DISK=0
SYNC_ONLY=0
SKIP_APKS=0
SKIP_LIBRESPOT=0
SKIP_DAEMON=0

echo "================================================================================"
echo "  swonal-ui — UNOFFICIAL OPEN-SOURCE SOFTWARE (PROVIDED AS IS, NO WARRANTY)"
echo "  Controls motorized resistance up to 200 lb and modifies rooted Tonal V1 files."
echo "  You assume all risk of personal injury, device bricking, or voided warranty."
echo "  Not affiliated with Tonal Systems, Inc. See DISCLAIMER.md and LICENSE."
echo "================================================================================"

require_arg() {
  if [[ $# -lt 2 || -z "${2:-}" ]]; then
    echo "Error: Option $1 requires a value." >&2
    exit 1
  fi
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --target)
      require_arg "$@"
      ADB_TARGET="$2"
      shift 2
      ;;
    --server-url)
      require_arg "$@"
      SERVER_URL="$2"
      shift 2
      ;;
    --standalone)
      SERVER_URL=""
      shift
      ;;
    --apk-dir)
      require_arg "$@"
      APK_DIR="$2"
      shift 2
      ;;
    --kiosk-apk)
      require_arg "$@"
      KIOSK_APK="$2"
      shift 2
      ;;
    --allow-debug)
      ALLOW_DEBUG=1
      shift
      ;;
    --allow-downgrade)
      ALLOW_DOWNGRADE=1
      shift
      ;;
    --use-bromite)
      USE_BROMITE=1
      shift
      ;;
    --clean-disk)
      CLEAN_DISK=1
      shift
      ;;
    --sync|--fast|--incremental)
      SYNC_ONLY=1
      SKIP_APKS=1
      SKIP_LIBRESPOT=1
      shift
      ;;
    --skip-apks)
      SKIP_APKS=1
      shift
      ;;
    --skip-librespot)
      SKIP_LIBRESPOT=1
      shift
      ;;
    --skip-daemon)
      SKIP_DAEMON=1
      shift
      ;;
    -h|--help)
      sed -n '4,10p' "$0"
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

# Validate SERVER_URL strictly to prevent adb shell injection
if [[ -n "${SERVER_URL}" && ! "${SERVER_URL}" =~ ^https?://[A-Za-z0-9._:/?=\&%-]+$ ]]; then
  echo "Error: Invalid --server-url '${SERVER_URL}'. Must start with http:// or https:// without shell metacharacters." >&2
  exit 1
fi

if [[ "${USE_BROMITE}" -eq 1 && -z "${SERVER_URL}" ]]; then
  echo "Error: --bromite browser-only mode requires --server-url http://<SERVER_IP>:3000 (Bromite does not host the embedded :3000 server)." >&2
  echo "       For standalone mode, omit --bromite and install the Swonal Native Kiosk APK." >&2
  exit 1
fi

if ! command -v adb >/dev/null 2>&1; then
  echo "Error: 'adb' is not installed or not in PATH. Install Android platform-tools first." >&2
  exit 1
fi

ADB=(adb)
if [[ -n "${ADB_TARGET}" ]]; then
  echo "==> Connecting to ADB target ${ADB_TARGET}..."
  adb connect "${ADB_TARGET}"
  ADB=(adb -s "${ADB_TARGET}")
fi

echo "==> Waiting for Tonal ADB device..."
"${ADB[@]}" wait-for-device
DEVICE_ABI="$("${ADB[@]}" shell getprop ro.product.cpu.abi | tr -d '\r')"
echo "==> Detected device ABI: ${DEVICE_ABI}"

show_device_disk() {
  echo "==> Current device disk space (/data):"
  "${ADB[@]}" shell "df -h /data 2>/dev/null || df /data 2>/dev/null" || true
}

clean_device_disk() {
  echo "==> Purging staging files, old logs, crash dumps, and package caches..."
  "${ADB[@]}" shell "su -c '
    # 1. Staging and temp archives in /data/local/tmp
    rm -rf /data/local/tmp/*.apk /data/local/tmp/*.tar /data/local/tmp/*.tmp /data/local/tmp/alsa.tar 2>/dev/null || true

    # 2. Crash tombstones and system dropbox logs
    rm -rf /data/tombstones/* /data/system/dropbox/* 2>/dev/null || true

    # 3. Termux pip cache and apt deb archives
    rm -rf /data/data/com.termux/files/home/.cache 2>/dev/null || true
    rm -rf /data/data/com.termux/files/usr/var/cache/apt/archives/*.deb 2>/dev/null || true
    rm -rf /data/data/com.termux/files/usr/tmp/* 2>/dev/null || true

    # 4. Truncate oversized log files (> 5MB)
    for log in /data/local/swonal-librespot.log /data/swonal/daemon.log /data/local/tmp/*.log; do
      if [ -f \"\$log\" ] && [ \$(wc -c < \"\$log\" 2>/dev/null || echo 0) -gt 5242880 ]; then
        tail -n 2000 \"\$log\" > \"\${log}.tmp\" 2>/dev/null && mv \"\${log}.tmp\" \"\$log\" 2>/dev/null || true
      fi
    done
  '" || true
}

if [[ "${CLEAN_DISK}" -eq 1 ]]; then
  echo "==> Running standalone disk maintenance..."
  clean_device_disk
  show_device_disk
  exit 0
fi

# Clean disk before install to ensure sufficient staging room
clean_device_disk
show_device_disk

mkdir -p "${APK_DIR}"

file_sha256() {
  local target="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "${target}" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "${target}" | awk '{print $1}'
  else
    echo "Error: neither 'sha256sum' nor 'shasum' is available to hash ${target}." >&2
    return 1
  fi
}

download_if_missing() {
  local dest="$1"
  local url="$2"
  local label="$3"
  local expected_sha256="${4:-}"
  if [[ -f "${dest}" ]]; then
    echo "  [cached] ${label}: ${dest}"
  else
    echo "  [download] ${label} from ${url}..."
    if ! curl -fSL --retry 2 --connect-timeout 15 -o "${dest}.tmp" "${url}"; then
      rm -f "${dest}.tmp"
      echo "  [warn] Failed to download ${label} from ${url}."
      echo "         Place the APK manually at ${dest} and re-run."
      return 1
    fi
    mv "${dest}.tmp" "${dest}"
  fi
  if [[ -n "${expected_sha256}" ]] && (command -v sha256sum >/dev/null 2>&1 || command -v shasum >/dev/null 2>&1); then
    local actual_sha256
    actual_sha256="$(file_sha256 "${dest}")"
    if [[ "${actual_sha256}" != "${expected_sha256}" ]]; then
      echo "  [error] SHA-256 mismatch for ${dest} (expected ${expected_sha256}, got ${actual_sha256})" >&2
      rm -f "${dest}"
      return 1
    fi
  fi
}

# Auto-discover native swonal-kiosk APK (release by default; debug requires --allow-debug)
if [[ -z "${KIOSK_APK}" ]]; then
  CANDIDATES=(
    "${APK_DIR}/swonal-kiosk.apk"
    "${ROOT_DIR}/packages/android-kiosk/app/build/outputs/apk/release/app-release.apk"
  )
  if [[ "${ALLOW_DEBUG}" -eq 1 ]]; then
    CANDIDATES+=("${ROOT_DIR}/packages/android-kiosk/app/build/outputs/apk/debug/app-debug.apk")
  fi
  for candidate in "${CANDIDATES[@]}"; do
    if [[ -f "${candidate}" ]]; then
      KIOSK_APK="${candidate}"
      break
    fi
  done
fi

KIOSK_INSTALLED=0
if "${ADB[@]}" shell pm path com.swonal.kiosk 2>/dev/null | grep -q "package:"; then
  KIOSK_INSTALLED=1
fi

if [[ "${USE_BROMITE}" -eq 0 && -z "${KIOSK_APK}" && "${KIOSK_INSTALLED}" -eq 0 && -z "${SERVER_URL}" ]]; then
  echo "Error: Standalone mode requires the Swonal Native Kiosk APK (embedded :3000 server), but no local APK was found and com.swonal.kiosk is not installed on the device." >&2
  echo "       Build packages/android-kiosk (:app:assembleRelease), pass --kiosk-apk <path>, or pass --bromite --server-url http://<SERVER_IP>:3000." >&2
  exit 1
fi

INSTALL_FLAGS=(-r)
if [[ "${ALLOW_DOWNGRADE}" -eq 1 ]]; then
  INSTALL_FLAGS+=(-d)
fi

if [[ "${SKIP_APKS}" -eq 0 ]]; then
  echo "==> Step 1/4: Installing APKs (Swonal Native Kiosk, Termux Android 5/6)..."

  TERMUX_APK="${APK_DIR}/termux-android5-v0.119.0-beta.3.apk"
  TERMUX_SHA256="bad6b661128baeb57e4c05dca5cc2a1f18feaee8b594abdbe99ca4e54e7f05d6"
  download_if_missing "${TERMUX_APK}" \
    "https://github.com/termux/termux-app/releases/download/v0.119.0-beta.3/termux-app_v0.119.0-beta.3%2Bapt-android-5-github-debug_universal.apk" \
    "Termux (Android 5/6 Universal)" \
    "${TERMUX_SHA256}" || true

  BROMITE_APK=""
  if [[ "${USE_BROMITE}" -eq 1 || ( -z "${KIOSK_APK}" && "${KIOSK_INSTALLED}" -eq 0 ) ]]; then
    BROMITE_APK="${APK_DIR}/bromite-108-arm64.apk"
    BROMITE_URL="https://github.com/bromite/bromite/releases/download/108.0.5359.156/arm64_ChromePublic.apk"
    BROMITE_SHA256="20585771da0551be5b1fa8dff05b5898ae21c4602a0caba473a67fd3011234cb"
    if [[ "${DEVICE_ABI}" != arm64* ]]; then
      BROMITE_APK="${APK_DIR}/bromite-108-arm.apk"
      BROMITE_URL="https://github.com/bromite/bromite/releases/download/108.0.5359.156/arm_ChromePublic.apk"
      BROMITE_SHA256=""
    fi
    download_if_missing "${BROMITE_APK}" \
      "${BROMITE_URL}" \
      "Bromite 108 (bundled Chromium)" \
      "${BROMITE_SHA256}" || true
  fi

  for apk in "${KIOSK_APK}" "${TERMUX_APK}" "${BROMITE_APK}"; do
    if [[ -n "${apk}" && -f "${apk}" ]]; then
      pkg_id=""
      case "${apk}" in
        *"termux"*) pkg_id="com.termux" ;;
        *"bromite"*) pkg_id="org.bromite.bromite" ;;
        *"kiosk"*|*"app-release"*|*"app-debug"*) pkg_id="com.swonal.kiosk" ;;
      esac
      if [[ -n "${pkg_id}" && "${pkg_id}" != "com.swonal.kiosk" ]]; then
        if "${ADB[@]}" shell "pm path ${pkg_id}" 2>/dev/null | grep -q "package:"; then
          echo "  [cached] ${pkg_id} is already installed on device. Skipping APK re-push to preserve disk space."
          continue
        fi
      fi
      echo "  [install] ${apk}"
      "${ADB[@]}" install "${INSTALL_FLAGS[@]}" "${apk}" || echo "  [warn] adb install returned non-zero for ${apk} (may already be installed)"
    fi
  done

  # Immediately purge staging APKs from /data/local/tmp
  "${ADB[@]}" shell "su -c 'rm -rf /data/local/tmp/*.apk /data/local/tmp/*.tmp 2>/dev/null || true'" || true

  # Pre-grant permanent Magisk superuser rights (policy 2 = ALLOW, notification 0 = SILENT)
  echo "  [magisk] Pre-granting permanent root permissions to Swonal Kiosk in Magisk..."
  "${ADB[@]}" shell "su -c '
    KIOSK_UID=\$(dumpsys package com.swonal.kiosk 2>/dev/null | grep -m1 \"userId=\" | sed -E \"s/.*userId=([0-9]+).*/\1/\" | tr -d \" \r\n\")
    MAGISK_BIN=\$(command -v magisk 2>/dev/null || echo /data/adb/magisk/magisk)
    if [ -n \"\$KIOSK_UID\" ] && [ -x \"\$MAGISK_BIN\" ]; then
      \"\$MAGISK_BIN\" --sqlite \"INSERT OR REPLACE INTO policies (uid, policy, until, logging, notification) VALUES (\$KIOSK_UID, 2, 0, 1, 0);\" 2>/dev/null || true
    fi
  '"
fi

run_in_termux() {
  local cmd="$1"
  local termux_uid
  termux_uid="$("${ADB[@]}" shell "su -c 'stat -c %u /data/data/com.termux/files 2>/dev/null'" | tr -d '\r\n')"
  if [[ ! "${termux_uid}" =~ ^[0-9]+$ ]]; then
    echo "  [warn] Termux UID not found (open Termux once on device to bootstrap). Refusing to run pkg/pip as root." >&2
    return 1
  fi
  # Export Termux paths across chained commands and preserve Android's inet group (3003) for DNS/network.
  local env_str="export PREFIX=/data/data/com.termux/files/usr HOME=/data/data/com.termux/files/home TMPDIR=/data/data/com.termux/files/usr/tmp LD_LIBRARY_PATH=/data/data/com.termux/files/usr/lib PATH=/data/data/com.termux/files/usr/bin:\$PATH;"
  local rc=1
  local line=""
  # Android 6 adb shell always returns exit code 0; stream output and capture real status via sentinel.
  while IFS= read -r line; do
    line="${line%$'\r'}"
    if [[ "${line}" =~ ^__SWONAL_RC=([0-9]+)$ ]]; then
      rc="${BASH_REMATCH[1]}"
    else
      printf '%s\n' "${line}"
    fi
  done < <("${ADB[@]}" shell "su -g ${termux_uid} -G 3003 ${termux_uid} -c '${env_str} { ${cmd}; }; printf \"\\n__SWONAL_RC=%d\\n\" \"\$?\"'")
  return "${rc}"
}

if [[ "${SKIP_LIBRESPOT}" -eq 0 ]]; then
  echo "==> Step 2/4: Installing librespot Spotify Connect receiver..."
  LIBRESPOT_LOCAL=""
  if [[ "${DEVICE_ABI}" == arm64* ]]; then
    LIBRESPOT_LOCAL="${APK_DIR}/librespot-aarch64"
  else
    LIBRESPOT_LOCAL="${APK_DIR}/librespot-armv7"
  fi

  if [[ -f "${LIBRESPOT_LOCAL}" ]]; then
    echo "  [push] Pushing local binary ${LIBRESPOT_LOCAL} -> /data/local/bin/librespot"
    "${ADB[@]}" push "${LIBRESPOT_LOCAL}" /data/local/tmp/librespot
    "${ADB[@]}" shell "su -c 'mkdir -p /data/local/bin /data/local/librespot-cache /data/adb/service.d && mv /data/local/tmp/librespot /data/local/bin/librespot && chown 0:0 /data/local/bin/librespot && chmod 0755 /data/local/bin/librespot'"
    LIBRESPOT_BIN="/data/local/bin/librespot"

    if [[ -d "${APK_DIR}/alsa" ]]; then
      echo "  [push] Pushing ALSA configuration -> /data/local/alsa"
      ALSA_TAR="$(mktemp)"
      COPYFILE_DISABLE=1 tar -cf "${ALSA_TAR}" -C "${APK_DIR}" alsa
      "${ADB[@]}" push "${ALSA_TAR}" /data/local/tmp/alsa.tar
      rm -f "${ALSA_TAR}"
      "${ADB[@]}" shell "su -c 'tar -xf /data/local/tmp/alsa.tar -C /data/local/ && rm -f /data/local/tmp/alsa.tar && chown -R 0:0 /data/local/alsa && chmod -R go-w /data/local/alsa'"
    fi
  else
    echo "  [termux] Installing librespot inside Termux (place a static binary at ${LIBRESPOT_LOCAL} to use /data/local/bin instead)..."
    run_in_termux "pkg update -y && pkg install -y librespot" || \
      echo "  [warn] Open Termux once on the Tonal screen to finish bootstrap, then run: pkg install -y librespot"
    LIBRESPOT_BIN="/data/data/com.termux/files/usr/bin/librespot"
  fi

  echo "  [boot] Installing systemless Magisk DNS module (/data/adb/modules/swonal-dns) and /data/adb/service.d/99-swonal-librespot.sh"
  "${ADB[@]}" shell "su -c '
    # Undo legacy /data/local/etc -> /system/etc bind-mount if present (re-labels /system/etc/firmware as system_data_file and breaks MTK Wi-Fi under SELinux)
    if grep -q \" /system/etc \" /proc/mounts && [ -d /data/local/etc ]; then
      umount /system/etc 2>/dev/null || umount -l /system/etc 2>/dev/null || true
      rm -rf /data/local/etc
    fi
    # Use Magisk Magic Mount to expose ONLY /system/etc/resolv.conf without touching /system/etc/firmware SELinux labels
    mkdir -p /data/adb/modules/swonal-dns/system/etc
    cat > /data/adb/modules/swonal-dns/module.prop << \"MODEOF\"
id=swonal-dns
name=Swonal Systemless resolv.conf
version=1.0
versionCode=1
author=swonal-ui
description=Provides /system/etc/resolv.conf for standalone musl binaries without overlaying /system/etc/firmware
MODEOF
    DNS1=\$(getprop net.dns1)
    DNS2=\$(getprop net.dns2)
    {
      echo \"nameserver \${DNS1:-1.1.1.1}\"
      [ -n \"\${DNS2}\" ] && echo \"nameserver \${DNS2}\"
      echo \"nameserver 8.8.8.8\"
    } > /data/adb/modules/swonal-dns/system/etc/resolv.conf
    chown -R 0:0 /data/adb/modules/swonal-dns
    chmod 0644 /data/adb/modules/swonal-dns/module.prop /data/adb/modules/swonal-dns/system/etc/resolv.conf
    chcon u:object_r:system_file:s0 /data/adb/modules/swonal-dns/system/etc/resolv.conf 2>/dev/null || true
  '"

  BOOT_LIBRESPOT="$(mktemp)"
  cat > "${BOOT_LIBRESPOT}" <<EOF
#!/system/bin/sh
until [ "\$(getprop sys.boot_completed)" = "1" ]; do
  sleep 2
done

# Undo legacy /data/local/etc bind-mount over /system/etc if still present (prevents SELinux WMT Wi-Fi firmware denial)
if grep -q " /system/etc " /proc/mounts && [ -d /data/local/etc ]; then
  umount /system/etc 2>/dev/null || umount -l /system/etc 2>/dev/null || true
  rm -rf /data/local/etc
fi

# Multicast route and policy rule required for libmdns Zeroconf discovery on Android wlan0
WLAN_IP=\$(ip -4 addr show wlan0 | sed -n 's/.*inet \([0-9.]*\).*/\1/p' | head -n 1)
if [ -n "\${WLAN_IP}" ]; then
  ip route replace 224.0.0.0/4 dev wlan0 src "\${WLAN_IP}" 2>/dev/null || true
else
  ip route add 224.0.0.0/4 dev wlan0 2>/dev/null || true
fi
ip rule del to 224.0.0.0/4 lookup main pref 9000 2>/dev/null || true
ip rule add to 224.0.0.0/4 lookup main pref 9000 2>/dev/null || true

# Refresh DNS entries in the systemless Magisk module (mounted at /system/etc/resolv.conf by Magisk)
RESOLV_TARGET="/data/adb/modules/swonal-dns/system/etc/resolv.conf"
if [ -d "/data/adb/modules/swonal-dns/system/etc" ]; then
  DNS1=\$(getprop net.dns1)
  DNS2=\$(getprop net.dns2)
  {
    echo "nameserver \${DNS1:-1.1.1.1}"
    [ -n "\${DNS2}" ] && echo "nameserver \${DNS2}"
    echo "nameserver 8.8.8.8"
  } > "\${RESOLV_TARGET}"
  chmod 0644 "\${RESOLV_TARGET}"
  chcon u:object_r:system_file:s0 "\${RESOLV_TARGET}" 2>/dev/null || true
fi

mkdir -p /data/local/librespot-cache
# Rotate log if it exceeds 5 MB to prevent flash exhaustion
if [ -f /data/local/swonal-librespot.log ] && [ \$(wc -c < /data/local/swonal-librespot.log 2>/dev/null || echo 0) -gt 5242880 ]; then
  tail -n 2000 /data/local/swonal-librespot.log > /data/local/swonal-librespot.log.tmp 2>/dev/null && mv /data/local/swonal-librespot.log.tmp /data/local/swonal-librespot.log 2>/dev/null
fi
# Note: tonal-daemon (LibrespotBridge) supervises ${LIBRESPOT_BIN} with --backend pipe
# and streams 44.1kHz stereo PCM to com.swonal.kiosk AudioTrack (:41478).
EOF
  "${ADB[@]}" push "${BOOT_LIBRESPOT}" /data/local/tmp/99-swonal-librespot.sh
  rm -f "${BOOT_LIBRESPOT}"
  "${ADB[@]}" shell "su -c 'mkdir -p /data/adb/service.d && mv /data/local/tmp/99-swonal-librespot.sh /data/adb/service.d/99-swonal-librespot.sh && chown 0:0 /data/adb/service.d/99-swonal-librespot.sh && chmod 0700 /data/adb/service.d/99-swonal-librespot.sh'"
  "${ADB[@]}" shell "su -c 'sh /data/adb/service.d/99-swonal-librespot.sh'" || true
fi

if [[ "${SKIP_DAEMON}" -eq 0 ]]; then
  echo "==> Step 3/4: Deploying tonal-daemon, hardware isolation & persistent Wireless ADB..."
  "${ADB[@]}" shell "su -c 'mkdir -p /data/swonal/packages/tonal-daemon /data/adb/service.d /data/adb/post-fs-data.d'"

  # Configure persistent Wireless ADB on port 5555
  BOOT_ADBD="$(mktemp)"
  cat > "${BOOT_ADBD}" << 'EOF'
#!/system/bin/sh
# 00-swonal-adbd.sh - Persistent Wireless ADB & Hardware Isolation Watchdog

setprop persist.adb.tcp.port 5555
setprop service.adb.tcp.port 5555
setprop persist.sys.usb.config adb
setprop sys.usb.config adb

stop adbd
sleep 1
start adbd

# Early shutdown and disable of stock MCB service & stock Tonal app
# (keeping stock Tonal enabled while MCB is disabled triggers "Unfortunately, Tonal has stopped." popups)
pm disable com.riptlabs.mcb.service 2>/dev/null || true
am force-stop com.riptlabs.mcb.service 2>/dev/null || true
pm disable com.tonal.apps.machineclient2.beta 2>/dev/null || true
am force-stop com.tonal.apps.machineclient2.beta 2>/dev/null || true
pm disable com.tonal.app 2>/dev/null || true
am force-stop com.tonal.app 2>/dev/null || true

if [ -c /dev/ttyACM0 ]; then
    chown 0:0 /dev/ttyACM0
    chmod 0600 /dev/ttyACM0
fi

# Background watcher to ensure adbd stays bound once Wi-Fi associates
(
    while [ "$(getprop sys.boot_completed)" != "1" ]; do
        sleep 2
    done

    pm disable com.riptlabs.mcb.service 2>/dev/null || true
    am force-stop com.riptlabs.mcb.service 2>/dev/null || true
    pm disable com.tonal.apps.machineclient2.beta 2>/dev/null || true
    am force-stop com.tonal.apps.machineclient2.beta 2>/dev/null || true
    pm disable com.tonal.app 2>/dev/null || true
    am force-stop com.tonal.app 2>/dev/null || true

    if [ -c /dev/ttyACM0 ]; then
        chown 0:0 /dev/ttyACM0
        chmod 0600 /dev/ttyACM0
    fi

    for i in $(seq 1 60); do
        WLAN_IP=$(ip -4 addr show dev wlan0 2>/dev/null | grep -o 'inet [0-9.]*' | cut -d' ' -f2)
        if [ -n "$WLAN_IP" ]; then
            setprop persist.adb.tcp.port 5555
            setprop service.adb.tcp.port 5555
            stop adbd
            sleep 1
            start adbd
            break
        fi
        sleep 2
    done

    # Add multicast route for Spotify Connect / zeroconf discovery
    ip route add 224.0.0.0/4 dev wlan0 2>/dev/null || true

    # Continuous hardware serial shield
    while true; do
        if [ -c /dev/ttyACM0 ]; then
            chmod 0600 /dev/ttyACM0
            chown 0:0 /dev/ttyACM0
        fi
        pm disable com.riptlabs.mcb.service 2>/dev/null || true
        am force-stop com.riptlabs.mcb.service 2>/dev/null || true
        sleep 10
    done
) &
EOF
  "${ADB[@]}" push "${BOOT_ADBD}" /data/local/tmp/00-swonal-adbd.sh
  rm -f "${BOOT_ADBD}"
  "${ADB[@]}" shell "su -c 'mv /data/local/tmp/00-swonal-adbd.sh /data/adb/service.d/00-swonal-adbd.sh && chown 0:0 /data/adb/service.d/00-swonal-adbd.sh && chmod 0700 /data/adb/service.d/00-swonal-adbd.sh'"

  # Post-FS-Data early property setter
  BOOT_POST_FS="$(mktemp)"
  cat > "${BOOT_POST_FS}" << 'EOF'
#!/system/bin/sh
resetprop persist.adb.tcp.port 5555 2>/dev/null || setprop persist.adb.tcp.port 5555
resetprop service.adb.tcp.port 5555 2>/dev/null || setprop service.adb.tcp.port 5555
resetprop persist.sys.usb.config adb 2>/dev/null || true
resetprop sys.usb.config adb 2>/dev/null || true

if [ -c /dev/ttyACM0 ]; then
    chown 0:0 /dev/ttyACM0
    chmod 0600 /dev/ttyACM0
fi
EOF
  "${ADB[@]}" push "${BOOT_POST_FS}" /data/local/tmp/00-swonal-adbd-postfs.sh
  rm -f "${BOOT_POST_FS}"
  "${ADB[@]}" shell "su -c 'mv /data/local/tmp/00-swonal-adbd-postfs.sh /data/adb/post-fs-data.d/00-swonal-adbd.sh && chown 0:0 /data/adb/post-fs-data.d/00-swonal-adbd.sh && chmod 0700 /data/adb/post-fs-data.d/00-swonal-adbd.sh'"

  # Force stock Tonal off /dev/ttyACM0 immediately
  "${ADB[@]}" shell "su -c '
    pm disable com.riptlabs.mcb.service 2>/dev/null || true
    am force-stop com.riptlabs.mcb.service 2>/dev/null || true
    pm disable com.tonal.app 2>/dev/null || true
    am force-stop com.tonal.app 2>/dev/null || true
    pm disable com.tonal.apps.machineclient2.beta 2>/dev/null || true
    am force-stop com.tonal.apps.machineclient2.beta 2>/dev/null || true
    if [ -c /dev/ttyACM0 ]; then
      chown 0:0 /dev/ttyACM0
      chmod 0600 /dev/ttyACM0
    fi
  '"

  echo "  [sync] Incrementally syncing tonal-daemon (only modified files)..."
  "${ADB[@]}" shell "mkdir -p /data/local/tmp/daemon-sync/src /data/local/tmp/daemon-sync/swolectl"
  "${ADB[@]}" push --sync "${ROOT_DIR}/packages/tonal-daemon/src/"* /data/local/tmp/daemon-sync/src/
  "${ADB[@]}" push --sync "${ROOT_DIR}/packages/tonal-daemon/swolectl/"* /data/local/tmp/daemon-sync/swolectl/
  "${ADB[@]}" push --sync "${ROOT_DIR}/packages/tonal-daemon/pyproject.toml" /data/local/tmp/daemon-sync/pyproject.toml
  "${ADB[@]}" push --sync "${ROOT_DIR}/packages/tonal-daemon/requirements-termux-py38.txt" /data/local/tmp/daemon-sync/requirements-termux-py38.txt
  "${ADB[@]}" push --sync "${ROOT_DIR}/packages/tonal-daemon/start-daemon.sh" /data/local/tmp/daemon-sync/start-daemon.sh
  "${ADB[@]}" push --sync "${ROOT_DIR}/packages/tonal-daemon/supervise-daemon.sh" /data/local/tmp/daemon-sync/supervise-daemon.sh

  # Starter config.yaml, installed only if the device has none (an existing config is kept).
  # The kiosk owns motor access, including with home-server sync: always seed loopback.
  CONFIG_SEED="$(mktemp)"
  cp "${ROOT_DIR}/packages/tonal-daemon/config.example.yaml" "${CONFIG_SEED}"
  "${ADB[@]}" push "${CONFIG_SEED}" /data/local/tmp/daemon-sync/config.yaml.seed
  rm -f "${CONFIG_SEED}"

  LOCAL_REQ_HASH="$(file_sha256 "${ROOT_DIR}/packages/tonal-daemon/requirements-termux-py38.txt")"
  REMOTE_REQ_HASH="$("${ADB[@]}" shell "cat /data/swonal/.requirements-py38.sha256 2>/dev/null" | tr -d '\r\n')"

  if [[ "${LOCAL_REQ_HASH}" != "${REMOTE_REQ_HASH}" ]]; then
    echo "  [termux] Installing Python 3.8-compatible tonal-daemon dependencies in Termux..."
    if ! run_in_termux "rm -f /data/data/com.termux/files/usr/etc/apt/sources.list.d/game.list /data/data/com.termux/files/usr/etc/apt/sources.list.d/science.list && pkg install -y python && pip install --upgrade \"pip<25\" wheel && pip install --no-cache-dir --no-build-isolation -r /data/local/tmp/daemon-sync/requirements-termux-py38.txt && cd /data/local/tmp/daemon-sync && python3 -c \"import fastapi, uvicorn, pydantic, websockets, serial, serial_asyncio, swolectl, yaml\""; then
      echo "  [error] Failed to install or verify Python dependencies in Termux." >&2
      echo "          Make sure Termux has been opened once on the Tonal screen to finish bootstrapping," >&2
      echo "          then re-run this installer." >&2
      exit 1
    fi
    run_in_termux "apt-get clean 2>/dev/null || true; rm -rf /data/data/com.termux/files/home/.cache /data/data/com.termux/files/usr/var/cache/apt/archives/*.deb /data/data/com.termux/files/usr/tmp/* 2>/dev/null || true" || true
  else
    echo "  [termux] Python dependencies unchanged. Skipping pip install."
  fi

  # Validate the NEW loader against the preserved root-owned config before replacing or
  # restarting the installed daemon. Android 6 adb shell can report exit 0 on failure, so
  # require a success sentinel from the config-only process. It opens no motor or listener.
  echo "  [daemon] Checking configuration before replacing the installed daemon..."
  DAEMON_CONFIG_CHECK_OUT="$("${ADB[@]}" shell "su -c '
    export PREFIX=/data/data/com.termux/files/usr
    export PYTHONHOME=/data/data/com.termux/files/usr
    export LD_LIBRARY_PATH=/data/data/com.termux/files/usr/lib
    export PATH=/data/data/com.termux/files/usr/bin:\$PATH
    CONFIG_TO_CHECK=/data/swonal/packages/tonal-daemon/config.yaml
    if [ ! -e \"\$CONFIG_TO_CHECK\" ] && [ ! -L \"\$CONFIG_TO_CHECK\" ]; then
      CONFIG_TO_CHECK=/data/local/tmp/daemon-sync/config.yaml.seed
    fi
    cd /data/local/tmp/daemon-sync && python3 -m src.main --check-config \"\$CONFIG_TO_CHECK\" && echo SWONAL_DAEMON_CONFIG_OK
  '" 2>&1 || true)"
  DAEMON_CONFIG_CHECK_OUT="$(printf '%s' "${DAEMON_CONFIG_CHECK_OUT}" | tr -d '\r')"
  if ! printf '%s\n' "${DAEMON_CONFIG_CHECK_OUT}" | grep -qx 'SWONAL_DAEMON_CONFIG_OK'; then
    printf '%s\n' "${DAEMON_CONFIG_CHECK_OUT}" >&2
    echo "  [error] Daemon configuration preflight failed; the daemon was not replaced or restarted." >&2
    echo "          Review /data/swonal/packages/tonal-daemon/config.yaml against config.example.yaml." >&2
    echo "          Real hardware requires daemon.host: 127.0.0.1 and explicit valid safety settings." >&2
    echo "          Preserve your resistance limits, motor-write setting, and token, then re-run the installer." >&2
    exit 1
  fi

  DAEMON_SYNC_OUT="$("${ADB[@]}" shell "su -c '
    mkdir -p /data/swonal/packages/tonal-daemon/src /data/swonal/packages/tonal-daemon/swolectl /data/adb/service.d
    cp -u /data/local/tmp/daemon-sync/pyproject.toml /data/swonal/packages/tonal-daemon/ 2>/dev/null || cp /data/local/tmp/daemon-sync/pyproject.toml /data/swonal/packages/tonal-daemon/
    cp -u /data/local/tmp/daemon-sync/requirements-termux-py38.txt /data/swonal/packages/tonal-daemon/ 2>/dev/null || cp /data/local/tmp/daemon-sync/requirements-termux-py38.txt /data/swonal/packages/tonal-daemon/
    cp -u /data/local/tmp/daemon-sync/start-daemon.sh /data/swonal/packages/tonal-daemon/ 2>/dev/null || cp /data/local/tmp/daemon-sync/start-daemon.sh /data/swonal/packages/tonal-daemon/
    cp /data/local/tmp/daemon-sync/supervise-daemon.sh /data/swonal/packages/tonal-daemon/supervise-daemon.sh
    cp -u -R /data/local/tmp/daemon-sync/src/* /data/swonal/packages/tonal-daemon/src/ 2>/dev/null || cp -R /data/local/tmp/daemon-sync/src/* /data/swonal/packages/tonal-daemon/src/
    cp -u -R /data/local/tmp/daemon-sync/swolectl/* /data/swonal/packages/tonal-daemon/swolectl/ 2>/dev/null || cp -R /data/local/tmp/daemon-sync/swolectl/* /data/swonal/packages/tonal-daemon/swolectl/
    cp /data/local/tmp/daemon-sync/start-daemon.sh /data/adb/service.d/98-swonal-daemon.sh
    [ -f /data/swonal/packages/tonal-daemon/config.yaml ] || cp /data/local/tmp/daemon-sync/config.yaml.seed /data/swonal/packages/tonal-daemon/config.yaml
    chown -R 0:0 /data/swonal/packages/tonal-daemon /data/adb/service.d/98-swonal-daemon.sh
    chmod 0700 /data/adb/service.d/98-swonal-daemon.sh
    chmod -R go-w /data/swonal/packages/tonal-daemon
    chmod 0600 /data/swonal/packages/tonal-daemon/config.yaml
    if cmp -s /data/local/tmp/daemon-sync/supervise-daemon.sh /data/swonal/packages/tonal-daemon/supervise-daemon.sh; then
      rm -rf /data/local/tmp/daemon-sync
    else
      echo SWONAL_SUPERVISOR_COPY_FAILED
    fi
  '")"
  DAEMON_SYNC_SHOWN="$(printf '%s' "${DAEMON_SYNC_OUT}" | tr -d '\r' | grep -v '^SWONAL_SUPERVISOR_COPY_FAILED$' || true)"
  [[ -z "${DAEMON_SYNC_SHOWN}" ]] || printf '%s\n' "${DAEMON_SYNC_SHOWN}"

  # adb shell on the Tonal (Android 6) always exits 0, so the block above reports a supervisor
  # that didn't land (copy failed, or what's installed isn't byte-identical to what was pushed) on
  # its output, and keeps the staging copy. Without the supervisor, startup falls back to launching
  # the daemon directly, with no restart after a crash.
  if printf '%s' "${DAEMON_SYNC_OUT}" | grep -q 'SWONAL_SUPERVISOR_COPY_FAILED'; then
    echo "  [error] supervise-daemon.sh was not installed on the device (copy failed or differs from the pushed file)." >&2
    echo "          Check free space on /data (df /data), then re-run this installer. Staging kept in /data/local/tmp/daemon-sync." >&2
    exit 1
  fi

  "${ADB[@]}" shell "su -c 'echo \"${LOCAL_REQ_HASH}\" > /data/swonal/.requirements-py38.sha256'"

  echo "  [daemon] Restarting tonal-daemon (under its supervisor, which restarts it if it exits)..."
  # Detach daemon startup because start-daemon.sh restarts adbd on the target.
  "${ADB[@]}" shell "su -c 'nohup sh /data/adb/service.d/98-swonal-daemon.sh >/dev/null 2>&1 &'" || true
  sleep 2
  if [[ -n "${ADB_TARGET}" ]]; then
    adb connect "${ADB_TARGET}" >/dev/null 2>&1 || true
  fi
  "${ADB[@]}" wait-for-device
fi

# Final cleanup of any staging debris
clean_device_disk
show_device_disk

if [[ "${USE_BROMITE}" -eq 0 && ( -n "${KIOSK_APK}" || "${KIOSK_INSTALLED}" -eq 1 ) ]]; then
  if [[ -n "${SERVER_URL}" ]]; then
    echo "==> Step 4/4: Launching Swonal Native Kiosk (Home Server Sync: ${SERVER_URL})..."
    "${ADB[@]}" shell "am start -n com.swonal.kiosk/.ui.MainActivity --es server_url '${SERVER_URL}'" || \
      echo "  [info] Launch Swonal Kiosk manually from the Android launcher"
    echo "  [note] Release builds ignore ADB --es extras for launch security; if not debug, pair under Menu -> Standalone & Home Server Sync."
  else
    echo "==> Step 4/4: Launching Swonal Native Kiosk (Standalone Offline-First Mode)..."
    "${ADB[@]}" shell "am start -n com.swonal.kiosk/.ui.MainActivity --es sync_mode standalone" || \
      echo "  [info] Launch Swonal Kiosk manually from the Android launcher"
    echo "  [note] Release builds ignore ADB --es extras; if switching an already-paired tablet to Standalone, select Standalone under Menu -> Standalone & Home Server Sync."
  fi
else
  TARGET_WEB_URL="${SERVER_URL:-http://127.0.0.1:3000}"
  echo "==> Step 4/4: Launching Bromite to ${TARGET_WEB_URL}..."
  "${ADB[@]}" shell "am start -a android.intent.action.VIEW -d '${TARGET_WEB_URL}' org.bromite.bromite" || \
    echo "  [info] Open Bromite manually and navigate to ${TARGET_WEB_URL}"
fi

echo ""
echo "All-in-one device setup complete!"
echo "  - Tonal Gym (librespot) boot script: /data/adb/service.d/99-swonal-librespot.sh"
echo "  - tonal-daemon boot script:          /data/adb/service.d/98-swonal-daemon.sh"
echo "  - tonal-daemon supervisor:           /data/swonal/packages/tonal-daemon/supervise-daemon.sh (stop it with: sh <path> stop)"
if [[ "${USE_BROMITE}" -eq 0 && ( -n "${KIOSK_APK}" || "${KIOSK_INSTALLED}" -eq 1 ) ]]; then
  KIOSK_LABEL="${KIOSK_APK:-installed on device (com.swonal.kiosk)}"
  if [[ -n "${SERVER_URL}" ]]; then
    echo "  - Native Android Kiosk APK:          ${KIOSK_LABEL} -> Home Server Sync (${SERVER_URL})"
  else
    echo "  - Native Android Kiosk APK:          ${KIOSK_LABEL} (Standalone-First, Embedded Web :3000)"
  fi
else
  echo "  - Kiosk URL in Bromite:              ${SERVER_URL:-http://<tonal-ip>:3000}"
fi
