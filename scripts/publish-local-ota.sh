#!/usr/bin/env bash
set -euo pipefail

# Publishes the compiled Android APK to `build/ota-feed/` with `latest.json` + SHA-256
# so Miloco App on Redmi K90 Pro Max can 1-tap OTA self-update over LAN or Tailscale.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
FEED_DIR="${ROOT_DIR}/build/ota-feed"
APK_SRC="${1:-${ROOT_DIR}/app/build/outputs/apk/debug/app-debug.apk}"
CHANGELOG="${2:-常规更新与体验优化}"

if [[ ! -f "${APK_SRC}" ]]; then
  echo "ERROR: APK not found at ${APK_SRC}" >&2
  exit 1
fi

# Extract packageName, versionCode, versionName directly from the APK binary via aapt2
# so publishing an older or mismatched APK can NEVER advertise a fake versionCode!
AAPT2_BIN="$(command -v aapt2 2>/dev/null || true)"
if [[ -z "${AAPT2_BIN}" ]]; then
  SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [[ -z "${SDK_DIR}" && -f "${ROOT_DIR}/local.properties" ]]; then
    SDK_DIR="$(grep -E '^sdk\.dir=' "${ROOT_DIR}/local.properties" | head -n1 | cut -d= -f2- | tr -d '\r')"
  fi
  if [[ -n "${SDK_DIR}" && -d "${SDK_DIR}/build-tools" ]]; then
    AAPT2_BIN="$(find "${SDK_DIR}/build-tools" -maxdepth 2 -name aapt2 -type f 2>/dev/null | sort -V | tail -n1 || true)"
  fi
fi

if [[ -z "${AAPT2_BIN}" || ! -x "${AAPT2_BIN}" ]]; then
  echo "ERROR: aapt2 not found; cannot verify APK packageName/versionCode directly from ${APK_SRC}" >&2
  exit 1
fi

BADGING="$("${AAPT2_BIN}" dump badging "${APK_SRC}" | grep '^package:')"
PKG_NAME="$(printf '%s\n' "${BADGING}" | sed -nE "s/^package: name='([^']+)'.*/\1/p" | head -n1)"
VERSION_CODE="$(printf '%s\n' "${BADGING}" | sed -nE "s/.*versionCode='([0-9]+)'.*/\1/p" | head -n1)"
VERSION_NAME="$(printf '%s\n' "${BADGING}" | sed -nE "s/.*versionName='([^']+)'.*/\1/p" | head -n1)"

if [[ "${PKG_NAME}" != "com.miloco.app" ]]; then
  echo "ERROR: Refusing to publish non-Miloco APK (package='${PKG_NAME}')" >&2
  exit 1
fi
if [[ -z "${VERSION_CODE}" || -z "${VERSION_NAME}" ]]; then
  echo "ERROR: Could not extract versionCode/versionName from ${APK_SRC} via aapt2" >&2
  exit 1
fi

mkdir -p "${FEED_DIR}"
APK_FILE_NAME="miloco-${VERSION_NAME}.apk"
TMP_APK="${FEED_DIR}/.${APK_FILE_NAME}.tmp"
cp -f "${APK_SRC}" "${TMP_APK}"
mv -f "${TMP_APK}" "${FEED_DIR}/${APK_FILE_NAME}"

SHA256_HEX="$(sha256sum "${FEED_DIR}/${APK_FILE_NAME}" | awk '{print $1}')"
SIZE_BYTES="$(stat -c%s "${FEED_DIR}/${APK_FILE_NAME}")"
RELEASED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

python3 - "${FEED_DIR}/latest.json" "${VERSION_CODE}" "${VERSION_NAME}" "${APK_FILE_NAME}" "${SHA256_HEX}" "${SIZE_BYTES}" "${RELEASED_AT}" "${CHANGELOG}" <<'EOF'
import json, os, sys
out_path, vcode, vname, fname, sha, size_b, released_at, changelog = sys.argv[1:]
manifest = {
    "versionCode": int(vcode),
    "versionName": vname,
    "apkFileName": fname,
    "apkUrl": f"/{fname}",
    "sha256": sha,
    "sizeBytes": int(size_b),
    "releasedAt": released_at,
    "changelog": changelog,
}
tmp = out_path + ".tmp"
with open(tmp, "w", encoding="utf-8") as f:
    json.dump(manifest, f, ensure_ascii=False, indent=2)
os.replace(tmp, out_path)
print("Published OTA manifest:", out_path)
print(json.dumps(manifest, ensure_ascii=False, indent=2))
EOF
