# shellcheck shell=bash
# Shared environment for every Glasses script. Source it, do not execute it:
#   . "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/env.sh"
#
# Written for the bash 3.2 that ships with macOS: no associative arrays, no mapfile,
# and empty arrays are expanded as ${a[@]+"${a[@]}"} because of `set -u`.
#
# Test hooks (all optional, used by scripts/test-scripts.sh):
#   GLASSES_ANDROID_DIR, GLASSES_ADAPTER_DIR, GLASSES_DIST_DIR  move the project folders
#   GLASSES_UV                                             uv executable (default: uv)
#   ADB                                                 adb executable (default: adb from platform-tools)
#   GLASSES_OPENVALET_APP                                  OpenValet.app path

set -euo pipefail

if [[ -n "${GLASSES_ENV_LOADED:-}" ]]; then
  return 0
fi
GLASSES_ENV_LOADED=1

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
GLASSES_SCRIPTS_DIR="$REPO_ROOT/scripts"
GLASSES_ANDROID_DIR="${GLASSES_ANDROID_DIR:-$REPO_ROOT/android}"
GLASSES_ADAPTER_DIR="${GLASSES_ADAPTER_DIR:-$REPO_ROOT/adapter}"
GLASSES_DIST_DIR="${GLASSES_DIST_DIR:-$REPO_ROOT/dist}"
GLASSES_APK_NAME="glasses-debug.apk"
GLASSES_APP_ID="dev.openvalet.glasses"
GLASSES_PAIR_ACTION="dev.openvalet.glasses.PAIR"
GLASSES_UV="${GLASSES_UV:-uv}"

# --- toolchain (paths from CLAUDE.md) ---------------------------------------------------------
_glasses_brew_prefix() {
  # `brew --prefix <formula>` is slow (~0.5 s), so try the standard Apple-silicon path first.
  local formula="$1"
  if [[ -d "/opt/homebrew/opt/$formula" ]]; then
    printf '%s\n' "/opt/homebrew/opt/$formula"
  elif command -v brew >/dev/null 2>&1; then
    brew --prefix "$formula" 2>/dev/null || true
  fi
}

_glasses_jdk_prefix="$(_glasses_brew_prefix openjdk@17)"
if [[ -n "$_glasses_jdk_prefix" && -d "$_glasses_jdk_prefix/libexec/openjdk.jdk/Contents/Home" ]]; then
  export JAVA_HOME="$_glasses_jdk_prefix/libexec/openjdk.jdk/Contents/Home"
fi
unset _glasses_jdk_prefix

export ANDROID_HOME="${GLASSES_ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

_glasses_path="$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin"
if [[ -n "${JAVA_HOME:-}" ]]; then
  _glasses_path="$_glasses_path:$JAVA_HOME/bin"
fi
case ":$PATH:" in
  *":$ANDROID_HOME/platform-tools:"*) ;;
  *) PATH="$_glasses_path:$PATH" ;;
esac
case ":$PATH:" in
  *":/opt/homebrew/bin:"*) ;;
  *) [[ -d /opt/homebrew/bin ]] && PATH="$PATH:/opt/homebrew/bin" ;;
esac
export PATH
unset _glasses_path

ADB="${ADB:-adb}"

# --- OpenValet runtime (read-only from Glasses) ---------------------------------------------------
# glasses_paths: (re)compute runtime paths from MAC_HOME / GLASSES_HOME / GLASSES_AGENT_SOCKET.
# start-adapter.sh calls it again after loading adapter/.env.
glasses_paths() {
  export MAC_HOME="${MAC_HOME:-$HOME/.mac-agent}"
  GLASSES_HOME_DIR="${GLASSES_HOME:-$HOME/.glasses}"
  GLASSES_HOME_DIR="${GLASSES_HOME_DIR/#\~/$HOME}"
  GLASSES_TOKEN_FILE="$GLASSES_HOME_DIR/token"
  OPENVALET_APP="${GLASSES_OPENVALET_APP:-$HOME/Applications/OpenValet.app}"
  OPENVALET_SOCKET="${GLASSES_AGENT_SOCKET:-$MAC_HOME/run/agent.sock}"
  OPENVALET_SOCKET="${OPENVALET_SOCKET/#\~/$HOME}"
  OPENVALET_VOICE_TOKEN="$MAC_HOME/run/voice-token"
  OPENVALET_DEV_TOKENS="$MAC_HOME/run/dev-tokens.json"
}
glasses_paths
OPENVALET_LAUNCH_AGENT="com.mac-agent.services"
GLASSES_DEFAULT_PORT=7717

# --- output helpers ----------------------------------------------------------------------------
if [[ -t 2 && -z "${NO_COLOR:-}" ]]; then
  _c_dim=$'\033[2m'; _c_red=$'\033[31m'; _c_yel=$'\033[33m'; _c_grn=$'\033[32m'; _c_off=$'\033[0m'
else
  _c_dim=""; _c_red=""; _c_yel=""; _c_grn=""; _c_off=""
fi

log()  { printf '%s==>%s %s\n' "$_c_grn" "$_c_off" "$*" >&2; }
info() { printf '    %s\n' "$*" >&2; }
warn() { printf '%swarning:%s %s\n' "$_c_yel" "$_c_off" "$*" >&2; }
die()  { printf '%serror:%s %s\n' "$_c_red" "$_c_off" "$*" >&2; exit 1; }
# usage_error <message>: bad command line, exit 2 (the conventional code).
usage_error() { printf '%serror:%s %s (see --help)\n' "$_c_red" "$_c_off" "$*" >&2; exit 2; }
dim()  { printf '%s%s%s\n' "$_c_dim" "$*" "$_c_off" >&2; }

# need <cmd> [hint]: fail with a readable message when a command is missing.
need() {
  local cmd="$1" hint="${2:-run scripts/setup-mac.sh}"
  command -v "$cmd" >/dev/null 2>&1 || die "'$cmd' not found ($hint)"
}

# yes_no <label> <command...>: print "label: yes|no" and return the command's status.
yes_no() {
  local label="$1"; shift
  if "$@" >/dev/null 2>&1; then
    printf '    %-34s %syes%s\n' "$label" "$_c_grn" "$_c_off" >&2
    return 0
  fi
  printf '    %-34s %sno%s\n' "$label" "$_c_yel" "$_c_off" >&2
  return 1
}

# --- shared operations -------------------------------------------------------------------------

# glasses_cli <args...>: run the Glasses Adapter CLI from adapter/ through uv.
glasses_cli() {
  "$GLASSES_UV" run --quiet --project "$GLASSES_ADAPTER_DIR" glasses-adapter "$@"
}

# adapter_needs_sync: true when adapter/.venv is missing or older than pyproject.toml / uv.lock.
adapter_needs_sync() {
  local marker="$GLASSES_ADAPTER_DIR/.venv/pyvenv.cfg" f
  [[ -f "$marker" ]] || return 0
  for f in "$GLASSES_ADAPTER_DIR/pyproject.toml" "$GLASSES_ADAPTER_DIR/uv.lock"; do
    if [[ -f "$f" && "$f" -nt "$marker" ]]; then
      return 0
    fi
  done
  return 1
}

# adapter_sync: `uv sync` in adapter/ when needed (idempotent).
adapter_sync() {
  [[ -f "$GLASSES_ADAPTER_DIR/pyproject.toml" ]] || die "adapter/ not found at $GLASSES_ADAPTER_DIR"
  if adapter_needs_sync; then
    log "Syncing the Glasses Adapter environment (uv sync)"
    (cd "$GLASSES_ADAPTER_DIR" && "$GLASSES_UV" sync --quiet)
    touch "$GLASSES_ADAPTER_DIR/.venv/pyvenv.cfg" 2>/dev/null || true
  fi
}

# write_local_properties [android_dir]: write sdk.dir for Gradle only if it changed.
# Prints "created", "updated" or "unchanged".
write_local_properties() {
  local dir="${1:-$GLASSES_ANDROID_DIR}" file tmp content
  file="$dir/local.properties"
  content="# Generated by scripts/setup-mac.sh; do not commit.
sdk.dir=$ANDROID_HOME"
  if [[ -f "$file" ]] && [[ "$(cat "$file")" == "$content" ]]; then
    echo unchanged
    return 0
  fi
  local state=created
  [[ -f "$file" ]] && state=updated
  tmp="$(mktemp "$dir/.local.properties.XXXXXX")"
  printf '%s\n' "$content" >"$tmp"
  mv -f "$tmp" "$file"
  echo "$state"
}

# lan_ipv4s: every non-loopback IPv4 address, en0 first, one per line.
lan_ipv4s() {
  local first="" ip
  first="$(ipconfig getifaddr en0 2>/dev/null || true)"
  [[ -n "$first" ]] && printf '%s\n' "$first"
  ifconfig 2>/dev/null | awk '/^[[:space:]]+inet / && $2 != "127.0.0.1" {print $2}' | while read -r ip; do
    [[ "$ip" == "$first" ]] || printf '%s\n' "$ip"
  done
}

# port_listener_pids <port>: PIDs listening on the TCP port (empty when free).
port_listener_pids() {
  lsof -nP -iTCP:"$1" -sTCP:LISTEN -t 2>/dev/null | sort -u || true
}

# sha256_of <file>
sha256_of() { shasum -a 256 "$1" | awk '{print $1}'; }

# human_size <file>: e.g. "12.3 MB".
human_size() {
  local bytes
  bytes="$(wc -c <"$1" | tr -d ' ')"
  awk -v b="$bytes" 'BEGIN { if (b >= 1048576) printf "%.1f MB\n", b/1048576; else printf "%.1f KB\n", b/1024 }'
}

# openvalet_launch_agent_loaded: true when macsvc's LaunchAgent is loaded for this user.
openvalet_launch_agent_loaded() {
  launchctl print "gui/$(id -u)/$OPENVALET_LAUNCH_AGENT" >/dev/null 2>&1
}

# openvalet_report: yes/no checks only (never prints token contents). Returns 0 when the
# backend looks reachable (socket present and a voice token file present).
openvalet_report() {
  local ok=0
  yes_no "OpenValet.app installed" test -d "$OPENVALET_APP" || true
  yes_no "OpenValet services (LaunchAgent)" openvalet_launch_agent_loaded || true
  yes_no "agentd socket ($OPENVALET_SOCKET)" test -S "$OPENVALET_SOCKET" || ok=1
  if ! yes_no "voice token file present" test -f "$OPENVALET_VOICE_TOKEN"; then
    if yes_no "dev token file present" test -f "$OPENVALET_DEV_TOKENS"; then
      :
    else
      ok=1
    fi
  fi
  return "$ok"
}
