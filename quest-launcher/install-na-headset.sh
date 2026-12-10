#!/usr/bin/env bash

set -euo pipefail

usage() {
  echo "Pouziti: ./install-na-headset.sh <verze> <versionCode>" >&2
  echo "Priklad: ./install-na-headset.sh 0.2.8 2" >&2
}

if [[ $# -ne 2 ]]; then
  usage
  exit 2
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

source "$SCRIPT_DIR/release-signing.sh"
validate_orbit_release_version "$1" "$2"
load_orbit_release_signing "$SCRIPT_DIR"

for command_name in adb; do
  if ! command -v "$command_name" >/dev/null 2>&1; then
    echo "Chybi prikaz: $command_name" >&2
    exit 1
  fi
done

VERSION="$1"
VERSION_CODE="$2"
./gradlew :app:assembleRelease :setup:assembleRelease \
  "-PorbitVersion=$VERSION" \
  "-PorbitVersionCode=$VERSION_CODE"

AGENT_APK="$SCRIPT_DIR/app/build/outputs/apk/release/app-release.apk"
SETUP_APK="$SCRIPT_DIR/setup/build/outputs/apk/release/setup-release.apk"
if [[ ! -f "$AGENT_APK" || ! -f "$SETUP_APK" ]]; then
  echo "Sestavene APK soubory nebyly nalezeny." >&2
  exit 1
fi

if ! adb install -r "$AGENT_APK"; then
  echo "Instalace selhala. Debug verzi nelze aktualizovat release podpisem; je nutny bezpecny prechod na release instalaci." >&2
  exit 1
fi
if ! adb install -r "$SETUP_APK"; then
  echo "Orbit Setup ma jiny podpis. Odinstaluj pouze cz.orbit.setup a spust skript znovu; jeho mistni nastaveni se smaze." >&2
  exit 1
fi

OWNERS="$(adb shell dpm list-owners)"
if ! grep -Fq "cz.orbit.quest.OrbitDeviceAdminReceiver" <<< "$OWNERS"; then
  adb shell dpm set-device-owner cz.orbit.quest/.OrbitDeviceAdminReceiver
fi
adb shell dpm list-owners
