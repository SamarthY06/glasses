#!/usr/bin/env bash
# Run the Glasses Adapter in the foreground (against OpenValet, or against the bundled fake agentd).
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/env.sh"

usage() {
  cat <<'EOF'
Usage: scripts/start-adapter.sh [--fake-agentd] [--rotate-token] [--no-caffeinate] [-- <serve args>]

Starts the Glasses Adapter (glasses-adapter serve) in the foreground. Stop it with Ctrl-C.

By default it connects to OpenValet's agentd as a voice client
($MAC_HOME/run/agent.sock, token from $MAC_HOME/run/voice-token). If OpenValet is not
running yet the adapter still starts, reports "offline" to the phone and keeps retrying.

Options:
  --fake-agentd   run without OpenValet: start the bundled fake agentd (demo script) in a
                  temporary folder and point the adapter at it; it is stopped on exit
  --rotate-token  make a new LAN token first (paired phones must pair again)
  --no-caffeinate do not keep the Mac awake while the adapter runs
  -h, --help      show this help

adapter/.env is loaded first when present (see adapter/.env.example for every GLASSES_*
variable). GLASSES_PORT (default 7717) must be free.
EOF
}

FAKE=0 ROTATE=0 CAFFEINATE=1 SERVE_ARGS=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --fake-agentd) FAKE=1 ;;
    --rotate-token) ROTATE=1 ;;
    --no-caffeinate) CAFFEINATE=0 ;;
    -h|--help) usage; exit 0 ;;
    --) shift; SERVE_ARGS=("$@"); break ;;
    *) usage_error "unknown option: $1" ;;
  esac
  shift
done

# adapter/.env (git-ignored) may set GLASSES_* / MAC_HOME; values already in the environment win.
# Parsed as plain KEY=VALUE lines (never executed as shell).
load_dotenv() {
  local file="$1" line key value
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line#"${line%%[![:space:]]*}"}"
    [[ -z "$line" || "$line" == \#* ]] && continue
    line="${line#export }"
    [[ "$line" == *=* ]] || continue
    key="${line%%=*}"
    value="${line#*=}"
    [[ "$key" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || { warn "adapter/.env: skipping bad line for '$key'"; continue; }
    if [[ "$value" == \"*\" || "$value" == \'*\' ]]; then
      value="${value:1:${#value}-2}"
    fi
    if [[ -z "${!key+x}" ]]; then
      export "$key=$value"
    fi
  done <"$file"
}
if [[ -f "$GLASSES_ADAPTER_DIR/.env" ]]; then
  load_dotenv "$GLASSES_ADAPTER_DIR/.env"
  glasses_paths
  info "loaded adapter/.env"
fi

PORT="${GLASSES_PORT:-$GLASSES_DEFAULT_PORT}"
[[ "$PORT" =~ ^[0-9]+$ ]] || die "GLASSES_PORT must be a number (got '$PORT')"

need "$GLASSES_UV" "brew install uv"
adapter_sync

if [[ "$PORT" -ne 0 ]]; then
  pids="$(port_listener_pids "$PORT")"
  if [[ -n "$pids" ]]; then
    for pid in $pids; do
      warn "port $PORT is in use by PID $pid ($(ps -o comm= -p "$pid" 2>/dev/null || echo '?'))"
    done
    die "port $PORT is busy: stop that process (kill <PID>) or set GLASSES_PORT"
  fi
fi

if [[ $ROTATE -eq 1 ]]; then
  log "Rotating the LAN token"
  glasses_cli pair --rotate --uri-only >/dev/null
  info "New token written to $GLASSES_TOKEN_FILE. Pair the phone again (scripts/install-apk.sh --pair)."
fi

hosts="$(lan_ipv4s | paste -sd, - || true)"
log "Glasses Adapter on port $PORT"
if [[ -n "$hosts" ]]; then
  info "Mac addresses: $hosts"
else
  warn "no LAN IPv4 address found: is Wi-Fi connected?"
fi
info "Pair a phone: scripts/install-apk.sh --pair (USB), or enter host/port/token by hand"
info "(show them with: uv run --project adapter glasses-adapter pair)."

SERVE=("$GLASSES_UV" run --quiet --project "$GLASSES_ADAPTER_DIR" glasses-adapter serve)

# keep_awake <pid>: hold a "no idle sleep" assertion for as long as <pid> lives.
keep_awake() {
  if [[ $CAFFEINATE -eq 1 ]] && command -v caffeinate >/dev/null 2>&1; then
    caffeinate -i -w "$1" >/dev/null 2>&1 &
  fi
}

if [[ $FAKE -eq 0 ]]; then
  log "OpenValet backend"
  if ! openvalet_report; then
    warn "OpenValet's agentd is not reachable yet. The adapter will report 'offline' to the"
    warn "phone and connect as soon as OpenValet's services are running."
  fi
  # exec keeps this PID, so caffeinate follows the adapter itself.
  keep_awake $$
  exec "${SERVE[@]}" ${SERVE_ARGS[@]+"${SERVE_ARGS[@]}"}
fi

# --- fake agentd mode -------------------------------------------------------------------------
# macOS limits unix socket paths to 104 bytes, so use a short folder under /tmp.
FAKE_DIR="$(mktemp -d /tmp/glasses-fake.XXXXXX)"
chmod 700 "$FAKE_DIR"
FAKE_SOCKET="$FAKE_DIR/agent.sock"
FAKE_TOKEN="$FAKE_DIR/voice-token"
FAKE_PID=""
ADAPTER_PID=""

cleanup() {
  local code=$?
  trap - EXIT INT TERM HUP
  if [[ -n "$ADAPTER_PID" ]] && kill -0 "$ADAPTER_PID" 2>/dev/null; then
    kill -TERM "$ADAPTER_PID" 2>/dev/null || true
    wait "$ADAPTER_PID" 2>/dev/null || true
  fi
  if [[ -n "$FAKE_PID" ]] && kill -0 "$FAKE_PID" 2>/dev/null; then
    kill -TERM "$FAKE_PID" 2>/dev/null || true
    wait "$FAKE_PID" 2>/dev/null || true
  fi
  rm -rf "$FAKE_DIR"
  exit "$code"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP

# A random 64-hex token, like OpenValet's. The fake and the adapter both read this file.
(umask 077 && od -An -N32 -tx1 /dev/urandom | tr -d ' \n' >"$FAKE_TOKEN")
mkdir -p "$FAKE_DIR/frames"

log "Starting the fake agentd (no OpenValet needed)"
"$GLASSES_UV" run --quiet --project "$GLASSES_ADAPTER_DIR" glasses-adapter fake-agentd \
  --socket "$FAKE_SOCKET" --token-file "$FAKE_TOKEN" --script demo &
FAKE_PID=$!

for _ in $(seq 1 100); do
  [[ -S "$FAKE_SOCKET" ]] && break
  kill -0 "$FAKE_PID" 2>/dev/null || die "the fake agentd exited during startup"
  sleep 0.1
done
[[ -S "$FAKE_SOCKET" ]] || die "the fake agentd did not create $FAKE_SOCKET within 10 s"
info "fake agentd: $FAKE_SOCKET (PID $FAKE_PID)"

export GLASSES_AGENT_SOCKET="$FAKE_SOCKET"
export GLASSES_AGENT_TOKEN_FILE="$FAKE_TOKEN"
export GLASSES_FRAMES_DIR="$FAKE_DIR/frames"
# Keep the one-time "fresh OpenValet session" step for the first run against the real OpenValet.
export GLASSES_FRESH_SESSION=0

"${SERVE[@]}" ${SERVE_ARGS[@]+"${SERVE_ARGS[@]}"} &
ADAPTER_PID=$!
keep_awake "$ADAPTER_PID"
set +e
wait "$ADAPTER_PID"
status=$?
set -e
ADAPTER_PID=""
exit "$status"
