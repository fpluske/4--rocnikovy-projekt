validate_orbit_release_version() {
  local version="$1"
  local version_code="$2"

  if [[ ! "$version" =~ ^[0-9]+([.][0-9]+){1,3}$ ]]; then
    echo "Chybna verze: $version" >&2
    return 2
  fi
  if [[ ! "$version_code" =~ ^[0-9]+$ || "$version_code" =~ ^0+$ ]]; then
    echo "versionCode musi byt kladne cele cislo: $version_code" >&2
    return 2
  fi
}

load_orbit_release_signing() {
  local script_dir="$1"
  local signing_env="$script_dir/.orbit-signing.env"
  if [[ ! -f "$signing_env" ]]; then
    echo "Chybi podpisove nastaveni: $signing_env" >&2
    return 1
  fi

  set -a
  source "$signing_env"
  set +a

  if [[ -z "${ORBIT_KEYSTORE:-}" || ! -f "$ORBIT_KEYSTORE" ]]; then
    echo "ORBIT_KEYSTORE neodkazuje na existujici keystore." >&2
    return 1
  fi
  if [[ -z "${ORBIT_KEYSTORE_PASSWORD:-}" || -z "${ORBIT_KEY_PASSWORD:-}" ]]; then
    echo "V .orbit-signing.env chybi heslo keystore nebo klicu." >&2
    return 1
  fi
}
