#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

NODE_BIN="${NODE_BIN:-/Users/itou/.local/bin/node}"
if [[ ! -x "$NODE_BIN" ]]; then
  NODE_BIN="$(command -v node)"
fi
JDK21_HOME="${JDK21_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
ADB_BIN="/opt/homebrew/share/android-commandlinetools/platform-tools/adb"
START_TS="$(date +%s)"

assert_zero_vms() {
  local phase="$1"
  if command -v xcrun >/dev/null 2>&1; then
    local booted_ios
    booted_ios="$(xcrun simctl list devices booted 2>/dev/null | grep -c "(Booted)" || true)"
    if [[ "$booted_ios" -gt 0 ]]; then
      echo "[ERROR] ($phase) Detected $booted_ios booted iOS simulator(s). Zero-VM audit forbids running simulators." >&2
      exit 1
    fi
  fi
  if [[ -x "$ADB_BIN" ]]; then
    local booted_android
    booted_android="$("$ADB_BIN" devices 2>/dev/null | grep -c "^emulator-" || true)"
    if [[ "$booted_android" -gt 0 ]]; then
      echo "[ERROR] ($phase) Detected $booted_android running Android emulator(s). Zero-VM audit forbids running emulators." >&2
      exit 1
    fi
  fi
}

echo "================================================================="
echo "  NETGREY ZERO-VM FULL-SOURCE CODE-LEVEL AUDIT"
echo "  Root: $ROOT_DIR"
echo "  Time: $(date '+%Y-%m-%d %H:%M:%S %Z')"
echo "================================================================="

assert_zero_vms "start"

echo ""
echo ">>> [1/4] Dual-platform parity check & HTTP preflight (Node.js)"
"$NODE_BIN" scripts/probe_all_sources.mjs

echo ""
echo ">>> [2/4] All 52 AuroraCore JS plugins validation & live probe"
"$NODE_BIN" tools/plugin-runner/run.mjs --probe-live --concurrency 6 --timeout-ms 15000

echo ""
echo ">>> [3/4] macOS native URLSession / TLS probe (0 iOS Simulator)"
/usr/bin/swift scripts/diagnose_sources.swift

echo ""
echo ">>> [4/4] Android JVM production parser/cover/HLS/MP4/comic-page/live/forum-detail probe (0 Android Emulator)"
JAVA_HOME="$JDK21_HOME" RUN_LIVE_SOURCE_TESTS=1 RUN_LIVE_FORUM_TESTS=1 \
  ./gradlew testDebugUnitTest --console=plain --no-daemon --rerun-tasks \
  -Dorg.gradle.java.installations.paths="$JDK21_HOME" \
  --tests com.aurorashelf.app.data.FullSystemSourceProbeTest \
  --tests com.aurorashelf.app.data.forum.ForumSourcesTest

assert_zero_vms "finish"

ELAPSED="$(( $(date +%s) - START_TS ))"
echo ""
echo "================================================================="
echo "  ZERO-VM FULL SOURCE AUDIT PASSED (${ELAPSED}s, 0 simulators booted)"
echo "================================================================="
