#!/usr/bin/env bash
# SPDX-License-Identifier: MIT
# Reproducibly compiles PdshInputDaemon.java -> classes.dex and prints its size + SHA-256,
# or verifies (--verify) that the rebuilt DEX matches the embedded Swift & Kotlin constants.
#
# Expected reference toolchain (for bit-exact reproducibility):
#   JDK:               JDK 17 (javac --release 8)
#   Android Build-Tools: 35.0.0
#   D8:                8.6.2-dev (build abaab469b5ebd4dd2bb91ba0ed6f45277faae4ca)
set -euo pipefail

EXPECTED_JDK_MAJOR="17"
EXPECTED_D8_VERSION="8.6.2-dev"
EXPECTED_BUILD_TOOLS="35.0.0"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
SWIFT_FILE="$REPO_ROOT/Sources/PhoneDSHADB/TVADBInputChannel.swift"
KOTLIN_FILE="$REPO_ROOT/android/net/src/main/kotlin/com/phonedsh/adb/TvAdbInputChannel.kt"

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ANDROID_JAR="${ANDROID_JAR:-$(ls -1 "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n1)}"
if [[ -z "${D8:-}" ]]; then
  if [[ -x "$SDK/build-tools/$EXPECTED_BUILD_TOOLS/d8" ]]; then
    D8="$SDK/build-tools/$EXPECTED_BUILD_TOOLS/d8"
  else
    D8="$(ls -1 "$SDK"/build-tools/*/d8 2>/dev/null | sort -V | tail -n1 || true)"
  fi
fi

if [[ -z "${ANDROID_JAR:-}" || ! -f "$ANDROID_JAR" ]]; then
  echo "android.jar not found under $SDK/platforms" >&2
  exit 1
fi
if [[ -z "${D8:-}" || ! -x "$D8" ]]; then
  echo "d8 not found under $SDK/build-tools (expected build-tools $EXPECTED_BUILD_TOOLS / D8 $EXPECTED_D8_VERSION)" >&2
  exit 1
fi

JAVAC_VER="$(javac -version 2>&1 || true)"
D8_VER="$("$D8" --version 2>&1 | head -n1 || true)"
echo "Toolchain: ${JAVAC_VER} (expected JDK ${EXPECTED_JDK_MAJOR}), ${D8_VER} (expected D8 ${EXPECTED_D8_VERSION})"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

javac --release 8 -cp "$ANDROID_JAR" -d "$TMP_DIR" "$SCRIPT_DIR/PdshInputDaemon.java"
"$D8" --min-api 21 --release --lib "$ANDROID_JAR" --output "$TMP_DIR" "$TMP_DIR"/PdshInputDaemon*.class

DEX="$TMP_DIR/classes.dex"
SIZE=$(wc -c < "$DEX" | tr -d ' ')
SHA=$(shasum -a 256 "$DEX" | awk '{print $1}')
echo "Built classes.dex: ${SIZE} bytes, sha256=${SHA}"

if [[ "${1:-}" == "--verify" ]]; then
  python3 - "$SWIFT_FILE" "$KOTLIN_FILE" "$SIZE" "$SHA" <<'PY'
import base64
import hashlib
import re
import sys
from pathlib import Path

swift_path, kotlin_path, built_size_s, built_sha = sys.argv[1:5]
built_size = int(built_size_s)
built_sha8 = built_sha[:8]

def check_file(path: str, label: str, size_re: str, sha_re: str, path_re: str) -> None:
    text = Path(path).read_text(encoding="utf-8")
    m_size = re.search(size_re, text)
    m_sha = re.search(sha_re, text)
    m_path = re.search(path_re, text)
    if not (m_size and m_sha and m_path):
        raise SystemExit(f"FAIL [{label}]: missing dexByteCount/dexSha256/remoteDexPath constants in {path}")
    decl_size = int(m_size.group(1))
    decl_sha = m_sha.group(1)
    decl_path = m_path.group(1)

    chunks = re.findall(r'"([A-Za-z0-9+/=]{4,})"', text)
    b64 = "".join(c for c in chunks if len(c) == 100 or c.endswith("="))
    raw = base64.b64decode(b64)
    actual_sha = hashlib.sha256(raw).hexdigest()

    errors = []
    if decl_size != built_size or len(raw) != built_size:
        errors.append(f"size mismatch: built={built_size}, declared={decl_size}, embedded={len(raw)}")
    if decl_sha != built_sha or actual_sha != built_sha:
        errors.append(f"sha256 mismatch: built={built_sha}, declared={decl_sha}, embedded={actual_sha}")
    expected_path_suffix = f"pdsh-input-daemon-{built_sha8}.dex"
    if expected_path_suffix not in decl_path and r"\(dexSha256.prefix(8))" not in decl_path:
        errors.append(f"remoteDexPath {decl_path!r} does not embed sha8 {built_sha8}")
    if errors:
        raise SystemExit(f"FAIL [{label}]: " + "; ".join(errors))
    print(f"PASS [{label}]: {len(raw)} bytes, sha256={actual_sha}")

check_file(
    swift_path,
    "Swift",
    r"public static let dexByteCount\s*=\s*(\d+)",
    r'public static let dexSha256\s*=\s*"([0-9a-f]{64})"',
    r'public static let remoteDexPath\s*=\s*"([^"]+)"',
)
check_file(
    kotlin_path,
    "Kotlin",
    r"public const val DEX_BYTE_COUNT:\s*Int\s*=\s*(\d+)",
    r'public const val DEX_SHA256:\s*String\s*=\s*"([0-9a-f]{64})"',
    r'public const val REMOTE_DEX_PATH:\s*String\s*=\s*"([^"]+)"',
)
PY
  exit 0
elif [[ "${1:-}" == "--base64" ]]; then
  base64 < "$DEX" | tr -d '\n'
  echo
elif [[ -n "${1:-}" ]]; then
  cp "$DEX" "$1"
  echo "Wrote $1"
fi
