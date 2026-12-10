#!/usr/bin/env bash

set -euo pipefail

usage() {
  echo "Pouziti: ./update-na-headset.sh <verze> <versionCode>" >&2
  echo "Priklad: ./update-na-headset.sh 0.2.9 3" >&2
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

if ! command -v adb >/dev/null 2>&1; then
  echo "Chybi prikaz: adb" >&2
  exit 1
fi

./gradlew :app:assembleRelease :setup:assembleRelease \
  "-PorbitVersion=$1" \
  "-PorbitVersionCode=$2"

AGENT_APK="$SCRIPT_DIR/app/build/outputs/apk/release/app-release.apk"
SETUP_APK="$SCRIPT_DIR/setup/build/outputs/apk/release/setup-release.apk"
if [[ ! -f "$AGENT_APK" || ! -f "$SETUP_APK" ]]; then
  echo "Sestavene release APK soubory nebyly nalezeny." >&2
  exit 1
fi

if ! adb install -r "$AGENT_APK"; then
  echo "Instalace selhala. Release APK musi mit stejny podpis a vyssi versionCode nez instalovana aplikace." >&2
  exit 1
fi
if ! adb install -r "$SETUP_APK"; then
  echo "Orbit Setup ma jiny podpis. Odinstaluj pouze cz.orbit.setup a spust skript znovu; jeho mistni nastaveni se smaze." >&2
  exit 1
fi
adb reboot
