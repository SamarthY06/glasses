#!/usr/bin/env bash
# Install dist/glasses-debug.apk on a USB-connected phone, optionally pair it with this Mac.
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/env.sh"

usage() {
  cat <<'EOF'
Usage: scripts/install-apk.sh [-s SERIAL] [--pair] [--launch] [--rebuild]

Installs the Glasses app on a phone connected over USB (USB debugging on), keeping its
data (adb install -r) and granting runtime permissions (-g). Builds the APK first if
dist/glasses-debug.apk does not exist yet.

Options:
  -s SERIAL   device serial when more than one phone is connected (see 'adb devices')
  --pair      send this Mac's pairing URI to the app over USB; the app shows a
              confirmation screen before saving it. The URI holds the LAN token and is
              never printed.
  --launch    open the app after installing
  --rebuild   run scripts/build-apk.sh even if the APK exists
  -h, --help  show this help
EOF
}

SERIAL="${ANDROID_SERIAL:-}" PAIR=0 LAUNCH=0 REBUILD=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    -s) [[ $# -ge 2 ]] || usage_error "-s needs a serial"; SERIAL="$2"; shift ;;
    --pair) PAIR=1 ;;
    --launch) LAUNCH=1 ;;
    --rebuild) REBUILD=1 ;;
    -h|--help) usage; exit 0 ;;
    *) usage_error "unknown option: $1" ;;
  esac
  shift
done

need "$ADB" "Android platform-tools missing: run scripts/setup-mac.sh"
APK="$GLASSES_DIST_DIR/$GLASSES_APK_NAME"

if [[ $REBUILD -eq 1 || ! -f "$APK" ]]; then
  log "Building the APK first"
  "$GLASSES_SCRIPTS_DIR/build-apk.sh"
fi
[[ -f "$APK" ]] || die "APK not found at $APK"

# --- pick the device --------------------------------------------------------------------------
devices="$("$ADB" devices | awk 'NR > 1 && NF >= 2 {print $1 " " $2}')"
if [[ -z "$devices" ]]; then
  die "no phone found. Connect it by USB, enable Developer options > USB debugging, and accept the prompt on the phone."
fi
if [[ -z "$SERIAL" ]]; then
  count="$(printf '%s\n' "$devices" | wc -l | tr -d ' ')"
  if [[ "$count" -gt 1 ]]; then
    printf '%s\n' "$devices" | sed 's/^/    /' >&2
    die "more than one device connected: pick one with -s SERIAL"
  fi
  SERIAL="${devices%% *}"
fi
device_state="$(printf '%s\n' "$devices" | awk -v s="$SERIAL" '$1 == s {print $2}')"
case "$device_state" in
  device) ;;
  unauthorized) die "$SERIAL is unauthorized: unlock the phone and accept the USB debugging prompt" ;;
  "") die "device $SERIAL not found (connected: $(printf '%s ' "${devices%% *}"))" ;;
  *) die "device $SERIAL is '$device_state', not ready" ;;
esac

adb_s() { "$ADB" -s "$SERIAL" "$@"; }

sdk="$(adb_s shell getprop ro.build.version.sdk | tr -d '\r[:space:]')"
abi="$(adb_s shell getprop ro.product.cpu.abi | tr -d '\r[:space:]')"
model="$(adb_s shell getprop ro.product.model | tr -d '\r')"
log "Device $SERIAL: ${model:-unknown} (API ${sdk:-?}, $abi)"
if [[ "$sdk" =~ ^[0-9]+$ ]] && [[ "$sdk" -lt 29 ]]; then
  die "Glasses needs Android 10 (API 29) or newer; this phone has API $sdk"
fi
[[ -z "$abi" || "$abi" == arm64-v8a ]] || warn "the APK is built for arm64-v8a only; this phone reports $abi"

# --- install ---------------------------------------------------------------------------------
log "Installing $(basename "$APK") ($(human_size "$APK"))"
adb_s install -r -g "$APK"

if [[ $PAIR -eq 1 ]]; then
  log "Pairing over USB"
  [[ -f "$GLASSES_ADAPTER_DIR/pyproject.toml" ]] || die "adapter/ not found; cannot build the pairing URI"
  URI="$(glasses_cli pair --uri-only | tr -d '\r\n')"
  [[ "$URI" == glasses://pair\?* ]] || die "glasses-adapter pair --uri-only did not return an glasses://pair URI"
  # The URI goes inside single quotes for the device shell; base64url never contains a quote.
  [[ "$URI" != *"'"* ]] || die "pairing URI contains a quote character; refusing to send it"
  adb_s shell "am start -n $GLASSES_APP_ID/.MainActivity -a $GLASSES_PAIR_ACTION --es pair_uri '$URI'" >/dev/null
  info "Pairing sent. Confirm the Mac name on the phone screen to save it."
elif [[ $LAUNCH -eq 1 ]]; then
  adb_s shell "am start -n $GLASSES_APP_ID/.MainActivity" >/dev/null
  info "Glasses launched."
fi

cat >&2 <<EOF

Next steps on the phone:
  - Meta AI app: Settings > Developer Mode on (Glasses uses Developer Mode, no app registration).
  - Samsung: Settings > Battery > Background usage limits > Never sleeping apps > add Glasses,
    so the session survives with the screen off.
  - In Glasses: walk through the onboarding checklist (permissions, Developer Mode, glasses
    registration, battery exemption).
  - On the Mac: scripts/start-adapter.sh, then use Test on the Pair screen in Glasses.
EOF
