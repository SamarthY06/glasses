#!/usr/bin/env bash
# One-time (and safe to repeat) Mac setup for Glasses: toolchain, Android SDK packages,
# android/local.properties, the Glasses Adapter environment and LAN token, and an OpenValet check.
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/env.sh"

usage() {
  cat <<'EOF'
Usage: scripts/setup-mac.sh [--check] [--skip-brew] [--skip-sdk] [--skip-adapter]

Prepares this Mac for Glasses. Idempotent and never uses sudo: every step is skipped
when it is already done.

  1. Homebrew packages: openjdk@17, gradle, uv, cask android-commandlinetools
  2. Android SDK: licenses, platform-tools, platforms;android-35, build-tools;35.0.0
  3. android/local.properties (sdk.dir; generated, git-ignored)
  4. Glasses Adapter: uv sync in adapter/, then create the LAN token (~/.glasses/token)
  5. OpenValet check: app installed, services loaded, agentd socket, voice token (yes/no only)
  6. macOS firewall state and how to allow the adapter's Python

Options:
  --check         report only, change nothing
  --skip-brew     do not install Homebrew packages
  --skip-sdk      do not install Android SDK packages
  --skip-adapter  do not touch adapter/ or the token
  -h, --help      show this help
EOF
}

CHECK=0 SKIP_BREW=0 SKIP_SDK=0 SKIP_ADAPTER=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --check) CHECK=1 ;;
    --skip-brew) SKIP_BREW=1 ;;
    --skip-sdk) SKIP_SDK=1 ;;
    --skip-adapter) SKIP_ADAPTER=1 ;;
    -h|--help) usage; exit 0 ;;
    *) usage_error "unknown option: $1" ;;
  esac
  shift
done

[[ "$(uname -s)" == "Darwin" ]] || die "setup-mac.sh runs on macOS only"
[[ "$(id -u)" -ne 0 ]] || die "do not run this as root; it never needs sudo"

PROBLEMS=0
problem() { warn "$*"; PROBLEMS=$((PROBLEMS + 1)); }

# --- 1. Homebrew ------------------------------------------------------------------------------
brew_step() {
  log "Homebrew packages"
  if ! command -v brew >/dev/null 2>&1; then
    problem "Homebrew not found: install it from https://brew.sh, then re-run this script"
    return 0
  fi
  local f
  for f in openjdk@17 gradle uv; do
    if brew list --formula "$f" >/dev/null 2>&1; then
      info "$f: installed"
    elif [[ $CHECK -eq 1 || $SKIP_BREW -eq 1 ]]; then
      problem "$f: missing (brew install $f)"
    else
      log "brew install $f"
      brew install "$f"
    fi
  done
  if brew list --cask android-commandlinetools >/dev/null 2>&1 || [[ -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]]; then
    info "android-commandlinetools: installed"
  elif [[ $CHECK -eq 1 || $SKIP_BREW -eq 1 ]]; then
    problem "android-commandlinetools: missing (brew install --cask android-commandlinetools)"
  else
    log "brew install --cask android-commandlinetools"
    brew install --cask android-commandlinetools
  fi
}

# --- 2. Android SDK ---------------------------------------------------------------------------
sdk_step() {
  log "Android SDK ($ANDROID_HOME)"
  local sdkmanager="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
  if [[ ! -x "$sdkmanager" ]]; then
    problem "sdkmanager not found at $sdkmanager"
    return 0
  fi
  if [[ -z "${JAVA_HOME:-}" ]]; then
    problem "JDK 17 not found (brew install openjdk@17)"
    return 0
  fi

  if [[ -f "$ANDROID_HOME/licenses/android-sdk-license" ]]; then
    info "licenses: accepted"
  elif [[ $CHECK -eq 1 || $SKIP_SDK -eq 1 ]]; then
    problem "SDK licenses not accepted"
  else
    log "Accepting Android SDK licenses"
    # `yes` gets SIGPIPE when sdkmanager exits; the license file is the real result.
    yes 2>/dev/null | "$sdkmanager" --sdk_root="$ANDROID_HOME" --licenses >/dev/null 2>&1 || true
    [[ -f "$ANDROID_HOME/licenses/android-sdk-license" ]] || problem "license acceptance failed; run: $sdkmanager --licenses"
  fi

  local pkg dir missing=()
  for pkg in "platform-tools" "platforms;android-35" "build-tools;35.0.0"; do
    dir="$ANDROID_HOME/${pkg//;//}"
    if [[ -d "$dir" ]]; then
      info "$pkg: installed"
    else
      missing+=("$pkg")
    fi
  done
  if [[ ${#missing[@]} -gt 0 ]]; then
    if [[ $CHECK -eq 1 || $SKIP_SDK -eq 1 ]]; then
      problem "missing SDK packages: ${missing[*]}"
    else
      log "sdkmanager ${missing[*]}"
      "$sdkmanager" --sdk_root="$ANDROID_HOME" "${missing[@]}"
    fi
  fi
}

# --- 3. local.properties ----------------------------------------------------------------------
local_properties_step() {
  log "android/local.properties"
  if [[ ! -d "$GLASSES_ANDROID_DIR" ]]; then
    problem "android/ not found at $GLASSES_ANDROID_DIR"
    return 0
  fi
  if [[ $CHECK -eq 1 ]]; then
    if [[ -f "$GLASSES_ANDROID_DIR/local.properties" ]] && grep -qx "sdk.dir=$ANDROID_HOME" "$GLASSES_ANDROID_DIR/local.properties"; then
      info "sdk.dir: ok"
    else
      problem "local.properties missing or stale"
    fi
    return 0
  fi
  info "sdk.dir=$ANDROID_HOME ($(write_local_properties "$GLASSES_ANDROID_DIR"))"
}

# --- 4. Glasses Adapter --------------------------------------------------------------------------
adapter_step() {
  log "Glasses Adapter ($GLASSES_ADAPTER_DIR)"
  if ! command -v "$GLASSES_UV" >/dev/null 2>&1; then
    problem "uv not found (brew install uv)"
    return 0
  fi
  if [[ ! -f "$GLASSES_ADAPTER_DIR/pyproject.toml" ]]; then
    problem "adapter/pyproject.toml not found"
    return 0
  fi
  if [[ $CHECK -eq 1 ]]; then
    if adapter_needs_sync; then problem "adapter environment needs uv sync"; else info "environment: in sync"; fi
  else
    adapter_sync
    info "environment: in sync"
  fi

  if [[ -f "$GLASSES_TOKEN_FILE" ]]; then
    info "LAN token: present ($GLASSES_TOKEN_FILE)"
  elif [[ $CHECK -eq 1 ]]; then
    problem "LAN token missing ($GLASSES_TOKEN_FILE)"
  else
    # `pair` creates the token when it is missing. Its output contains the token: discard it.
    if glasses_cli pair --uri-only >/dev/null; then
      info "LAN token: created ($GLASSES_TOKEN_FILE)"
    else
      problem "could not create the LAN token (glasses-adapter pair failed)"
    fi
  fi
}

# --- 5. OpenValet -----------------------------------------------------------------------------
openvalet_step() {
  log "OpenValet backend (read-only check)"
  if openvalet_report; then
    info "OpenValet's agentd is reachable for the Glasses Adapter."
  else
    warn "OpenValet's agentd is not running. Open OpenValet (or load its services) before"
    warn "starting the adapter; meanwhile 'scripts/start-adapter.sh --fake-agentd' works without it."
  fi
}

# --- 6. Firewall ------------------------------------------------------------------------------
firewall_step() {
  log "macOS firewall"
  local fw=/usr/libexec/ApplicationFirewall/socketfilterfw state python=""
  if [[ ! -x "$fw" ]]; then
    info "socketfilterfw not available"
    return 0
  fi
  state="$("$fw" --getglobalstate 2>/dev/null || true)"
  info "${state:-unknown}"
  if command -v "$GLASSES_UV" >/dev/null 2>&1; then
    python="$("$GLASSES_UV" python find 3.12 2>/dev/null || true)"
    if [[ -n "$python" ]]; then
      # The firewall rule must name the real binary, not a symlink to it.
      python="$("$python" -c 'import os, sys; print(os.path.realpath(sys.executable))' 2>/dev/null || true)"
    fi
  fi
  case "$state" in
    *enabled*|*"State = 1"*|*"State = 2"*)
      info "When macOS asks whether Python may accept incoming connections, click Allow."
      if [[ -n "$python" ]]; then
        info "Or allow it ahead of time (needs an admin password, run it yourself):"
        info "  sudo $fw --add '$python' --unblockapp '$python'"
      fi
      ;;
    *) info "Firewall is off: the phone can reach port $GLASSES_DEFAULT_PORT without extra steps." ;;
  esac
}

brew_step
sdk_step
local_properties_step
if [[ $SKIP_ADAPTER -eq 0 ]]; then adapter_step; fi
openvalet_step
firewall_step

echo >&2
if [[ $PROBLEMS -eq 0 ]]; then
  log "Setup complete. Next: scripts/build-apk.sh, then scripts/install-apk.sh --pair (phone on USB)."
else
  warn "$PROBLEMS item(s) need attention (see above)."
  [[ $CHECK -eq 1 ]] && exit 1
fi
exit 0
