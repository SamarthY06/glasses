#!/usr/bin/env bash
# Self-test for the ops scripts: syntax, shellcheck (when installed) and behaviour against
# stub adb / uv / gradlew. Touches nothing outside a temporary folder: no phone, no OpenValet,
# no network, no real build.
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/env.sh"

usage() {
  cat <<'EOF'
Usage: scripts/test-scripts.sh [-v] [CASE...]

Tests every script in scripts/ with stub tools in a temporary folder.
CASE filters by test name substring (e.g. "install").

Options:
  -v          show each script's output
  -h, --help  show this help
EOF
}

VERBOSE=0 FILTERS=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    -v) VERBOSE=1 ;;
    -h|--help) usage; exit 0 ;;
    -*) usage_error "unknown option: $1" ;;
    *) FILTERS+=("$1") ;;
  esac
  shift
done

SCRIPTS=(setup-mac.sh build-apk.sh install-apk.sh start-adapter.sh test-all.sh test-scripts.sh)
WORK="$(mktemp -d /tmp/glasses-st.XXXXXX)"
BG_PIDS=()
cleanup() {
  local pid
  for pid in ${BG_PIDS[@]+"${BG_PIDS[@]}"}; do kill "$pid" 2>/dev/null || true; done
  rm -rf "$WORK"
}
trap cleanup EXIT

PASS=0 FAIL=0 FAILED_NAMES=""
OUT=""      # output of the last run_script
STATUS=0    # exit status of the last run_script

# --- tiny assertion kit -------------------------------------------------------------------------
fail() { printf '      %s\n' "$*" >&2; return 1; }
assert_eq() { [[ "$1" == "$2" ]] || fail "expected '$2', got '$1'${3:+ ($3)}"; }
assert_contains() { [[ "$1" == *"$2"* ]] || fail "expected output to contain '$2'"$'\n'"$(printf '%s' "$1" | sed 's/^/        | /' | tail -20)"; }
assert_not_contains() { [[ "$1" != *"$2"* ]] || fail "output must not contain '$2'"; }
assert_file() { [[ -e "$1" ]] || fail "missing file $1"; }
assert_no_file() { [[ ! -e "$1" ]] || fail "file should not exist: $1"; }

# run_script <script> [args...]: runs it with the stub environment; sets OUT and STATUS.
run_script() {
  local script="$1"; shift
  set +e
  OUT="$(
    env GLASSES_ANDROID_DIR="$T/android" GLASSES_ADAPTER_DIR="$T/adapter" GLASSES_DIST_DIR="$T/dist" \
      GLASSES_UV="$STUBS/uv" ADB="$STUBS/adb" GLASSES_HOME="$T/glasses-home" MAC_HOME="$T/mac-home" \
      GLASSES_OPENVALET_APP="$T/OpenValet.app" STUB_LOG="$T/stub.log" NO_COLOR=1 \
      ${EXTRA_ENV[@]+"${EXTRA_ENV[@]}"} \
      bash "$GLASSES_SCRIPTS_DIR/$script" "$@" 2>&1
  )"
  STATUS=$?
  set -e
  if [[ $VERBOSE -eq 1 ]]; then printf '%s\n' "$OUT" | sed 's/^/      > /' >&2; fi
}

selected() {
  local f
  [[ ${#FILTERS[@]} -eq 0 ]] && return 0
  for f in "${FILTERS[@]}"; do [[ "$1" == *"$f"* ]] && return 0; done
  return 1
}

# case_run <name> <function>: run one test in a fresh sandbox, in a subshell.
case_run() {
  local name="$1" fn="$2"
  selected "$name" || return 0
  T="$WORK/$fn"
  rm -rf "$T"; mkdir -p "$T/android" "$T/adapter/.venv" "$T/dist" "$T/mac-home/run" "$T/glasses-home"
  printf '[project]\nname = "glasses-adapter"\n' >"$T/adapter/pyproject.toml"
  touch "$T/adapter/.venv/pyvenv.cfg"
  : >"$T/stub.log"
  # Not inside `if`: bash ignores `set -e` in a condition, and the assertions rely on it.
  local rc
  set +e
  (EXTRA_ENV=(); set -e; "$fn")
  rc=$?
  set -e
  if [[ $rc -eq 0 ]]; then
    PASS=$((PASS + 1)); printf '  ok    %s\n' "$name" >&2
  else
    FAIL=$((FAIL + 1)); FAILED_NAMES="$FAILED_NAMES"$'\n'"  - $name"; printf '  FAIL  %s\n' "$name" >&2
  fi
}

# --- stubs --------------------------------------------------------------------------------------
STUBS="$WORK/stubs"
mkdir -p "$STUBS"
FAKE_LAN_TOKEN="StubTokenStubTokenStubTokenStubTokenStub123"

cat >"$STUBS/uv" <<EOF
#!/usr/bin/env bash
# Stub uv: logs its arguments and imitates the Glasses Adapter CLI.
echo "uv \$*" >>"\$STUB_LOG"
case "\$1" in
  sync) mkdir -p .venv && touch .venv/pyvenv.cfg; exit 0 ;;
  python) exit 1 ;;
  run) ;;
  *) exit 0 ;;
esac
shift
while [[ \$# -gt 0 && "\$1" != glasses-adapter ]]; do shift; done
shift
cmd="\$1"; shift
case "\$cmd" in
  pair)
    mkdir -p "\$GLASSES_HOME"
    if [[ ! -f "\$GLASSES_HOME/token" || " \$* " == *" --rotate "* ]]; then
      echo "$FAKE_LAN_TOKEN" >"\$GLASSES_HOME/token"
    fi
    echo "glasses://pair?v=1&hosts=10.0.0.2&port=7717&token=$FAKE_LAN_TOKEN&name=test-mac"
    ;;
  fake-agentd)
    sock=""
    while [[ \$# -gt 0 ]]; do [[ "\$1" == --socket ]] && sock="\$2"; shift; done
    exec python3 -c '
import signal, socket, sys, time
s = socket.socket(socket.AF_UNIX); s.bind(sys.argv[1]); s.listen()
def bye(*_):
    open(sys.argv[2], "w").write("terminated"); sys.exit(0)
signal.signal(signal.SIGTERM, bye)
time.sleep(600)
' "\$sock" "\$STUB_FAKE_MARK"
    ;;
  serve)
    {
      echo "args=\$*"
      echo "GLASSES_AGENT_SOCKET=\${GLASSES_AGENT_SOCKET:-}"
      echo "GLASSES_AGENT_TOKEN_FILE=\${GLASSES_AGENT_TOKEN_FILE:-}"
      echo "GLASSES_FRAMES_DIR=\${GLASSES_FRAMES_DIR:-}"
      echo "GLASSES_FRESH_SESSION=\${GLASSES_FRESH_SESSION:-}"
      echo "GLASSES_PORT=\${GLASSES_PORT:-}"
      echo "GLASSES_TEST_MARK=\${GLASSES_TEST_MARK:-}"
      if [[ -n "\${GLASSES_AGENT_SOCKET:-}" && -S "\$GLASSES_AGENT_SOCKET" ]]; then echo "socket_live=yes"; fi
      if [[ -n "\${GLASSES_AGENT_TOKEN_FILE:-}" ]]; then echo "token_len=\$(tr -d '\n' <"\$GLASSES_AGENT_TOKEN_FILE" | wc -c | tr -d ' ')"; fi
    } >"\$STUB_SERVE_OUT"
    exit "\${STUB_SERVE_EXIT:-0}"
    ;;
esac
EOF

cat >"$STUBS/adb" <<'EOF'
#!/usr/bin/env bash
# Stub adb: devices from $STUB_DEVICES ("serial state" lines), getprop from STUB_* vars.
echo "adb $*" >>"$STUB_LOG"
if [[ "$1" == devices ]]; then
  echo "List of devices attached"
  [[ -n "${STUB_DEVICES:-}" ]] && printf '%s\n' "$STUB_DEVICES" | tr ' ' '\t'
  echo
  exit 0
fi
[[ "$1" == -s ]] && shift 2
case "$1 $2" in
  "shell getprop")
    case "$3" in
      ro.build.version.sdk) printf '%s\r\n' "${STUB_SDK:-34}" ;;
      ro.product.cpu.abi) printf '%s\r\n' "${STUB_ABI:-arm64-v8a}" ;;
      ro.product.model) printf 'SM-M135F\r\n' ;;
    esac ;;
  install*) echo "Success" ;;
esac
exit 0
EOF

cat >"$STUBS/gradlew" <<'EOF'
#!/usr/bin/env bash
# Stub Gradle wrapper: logs tasks and produces the debug APK.
echo "gradlew $*" >>"$STUB_LOG"
mkdir -p app/build/outputs/apk/debug
printf 'PK-fake-apk-%s' "${STUB_APK_VERSION:-1}" >app/build/outputs/apk/debug/app-debug.apk
EOF
chmod +x "$STUBS/uv" "$STUBS/adb" "$STUBS/gradlew"

# --- static checks ------------------------------------------------------------------------------
t_syntax() {
  local s
  for s in "${SCRIPTS[@]}" lib/env.sh; do
    bash -n "$GLASSES_SCRIPTS_DIR/$s" || fail "bash -n failed: $s"
  done
}

t_executable() {
  local s
  for s in "${SCRIPTS[@]}"; do
    [[ -x "$GLASSES_SCRIPTS_DIR/$s" ]] || fail "not executable: scripts/$s"
  done
}

t_shellcheck() {
  if ! command -v shellcheck >/dev/null 2>&1; then
    echo "      (shellcheck not installed: skipped)" >&2
    return 0
  fi
  local s files=()
  for s in "${SCRIPTS[@]}" lib/env.sh; do files+=("$GLASSES_SCRIPTS_DIR/$s"); done
  shellcheck -x -S warning "${files[@]}"
}

t_help() {
  local s
  for s in "${SCRIPTS[@]}"; do
    run_script "$s" --help
    assert_eq "$STATUS" 0 "$s --help"
    assert_contains "$OUT" "Usage: scripts/$s"
  done
}

t_bad_option() {
  local s
  for s in "${SCRIPTS[@]}"; do
    run_script "$s" --definitely-not-an-option
    assert_eq "$STATUS" 2 "$s with an unknown option"
  done
}

# --- lib/env.sh ---------------------------------------------------------------------------------
t_env() {
  local out
  out="$(bash -c '
    . "$1/lib/env.sh"
    before="$PATH"
    unset GLASSES_ENV_LOADED; . "$1/lib/env.sh"
    [[ "$PATH" == "$before" ]] && echo "path_stable=yes"
    echo "root=$REPO_ROOT"
    echo "android=$ANDROID_HOME sdkroot=$ANDROID_SDK_ROOT"
    case ":$PATH:" in *":$ANDROID_HOME/platform-tools:"*) echo "pt_on_path=yes";; esac
    echo "java=${JAVA_HOME:-none}"
    echo "machome=$MAC_HOME"
  ' _ "$GLASSES_SCRIPTS_DIR")"
  assert_contains "$out" "root=$REPO_ROOT"
  assert_contains "$out" "android=/opt/homebrew/share/android-commandlinetools sdkroot=/opt/homebrew/share/android-commandlinetools"
  assert_contains "$out" "pt_on_path=yes"
  assert_contains "$out" "path_stable=yes"
  assert_contains "$out" "machome=$HOME/.mac-agent"
  if [[ -d /opt/homebrew/opt/openjdk@17 ]]; then
    assert_contains "$out" "java=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
  fi
}

t_local_properties() {
  local out
  out="$(bash -c '. "$1/lib/env.sh"; write_local_properties "$2"; write_local_properties "$2"' _ "$GLASSES_SCRIPTS_DIR" "$T/android")"
  assert_eq "$out" $'created\nunchanged'
  grep -qx "sdk.dir=$ANDROID_HOME" "$T/android/local.properties" || fail "sdk.dir line missing"
  echo "sdk.dir=/elsewhere" >"$T/android/local.properties"
  out="$(bash -c '. "$1/lib/env.sh"; write_local_properties "$2"' _ "$GLASSES_SCRIPTS_DIR" "$T/android")"
  assert_eq "$out" updated
  [[ -z "$(find "$T/android" -name '.local.properties.*')" ]] || fail "temp file left behind"
}

t_adapter_needs_sync() {
  local out
  out="$(bash -c '
    . "$1/lib/env.sh"
    GLASSES_ADAPTER_DIR="$2"
    adapter_needs_sync && echo a=sync || echo a=fresh
    sleep 1; touch "$2/uv.lock"
    adapter_needs_sync && echo b=sync || echo b=fresh
    rm -rf "$2/.venv"
    adapter_needs_sync && echo c=sync || echo c=fresh
  ' _ "$GLASSES_SCRIPTS_DIR" "$T/adapter")"
  assert_eq "$out" $'a=fresh\nb=sync\nc=sync'
}

# --- build-apk.sh -------------------------------------------------------------------------------
t_build_apk() {
  cp "$STUBS/gradlew" "$T/android/gradlew"
  run_script build-apk.sh --clean --test
  assert_eq "$STATUS" 0 "build-apk exit"
  assert_contains "$(cat "$T/stub.log")" "gradlew clean :app:assembleDebug :app:testDebugUnitTest"
  assert_eq "$(cat "$T/dist/glasses-debug.apk")" "PK-fake-apk-1"
  assert_contains "$OUT" "sha256: $(printf 'PK-fake-apk-1' | shasum -a 256 | awk '{print $1}')"
  assert_file "$T/android/local.properties"
  # Repeat: plain assemble only, APK replaced atomically, no temp files left.
  : >"$T/stub.log"
  EXTRA_ENV=(STUB_APK_VERSION=2)
  run_script build-apk.sh
  assert_eq "$STATUS" 0 "second build"
  assert_eq "$(cat "$T/stub.log")" "gradlew :app:assembleDebug"
  assert_eq "$(cat "$T/dist/glasses-debug.apk")" "PK-fake-apk-2"
  [[ -z "$(find "$T/dist" -name '.glasses-apk.*')" ]] || fail "temp file left in dist/"
}

t_build_apk_extra_args() {
  cp "$STUBS/gradlew" "$T/android/gradlew"
  run_script build-apk.sh -- --offline --stacktrace
  assert_eq "$STATUS" 0
  assert_contains "$(cat "$T/stub.log")" "gradlew :app:assembleDebug --offline --stacktrace"
}

t_build_apk_no_wrapper() {
  run_script build-apk.sh
  assert_eq "$STATUS" 1
  assert_contains "$OUT" "Gradle wrapper not found"
}

# --- install-apk.sh -----------------------------------------------------------------------------
t_install_no_device() {
  echo apk >"$T/dist/glasses-debug.apk"
  run_script install-apk.sh
  assert_eq "$STATUS" 1
  assert_contains "$OUT" "no phone found"
  assert_not_contains "$(cat "$T/stub.log")" "install"
}

t_install_two_devices() {
  echo apk >"$T/dist/glasses-debug.apk"
  EXTRA_ENV=("STUB_DEVICES=AAA111 device
BBB222 device")
  run_script install-apk.sh
  assert_eq "$STATUS" 1
  assert_contains "$OUT" "more than one device"
  run_script install-apk.sh -s BBB222
  assert_eq "$STATUS" 0
  assert_contains "$(cat "$T/stub.log")" "adb -s BBB222 install -r -g $T/dist/glasses-debug.apk"
}

t_install_unauthorized() {
  echo apk >"$T/dist/glasses-debug.apk"
  EXTRA_ENV=("STUB_DEVICES=R58M unauthorized")
  run_script install-apk.sh
  assert_eq "$STATUS" 1
  assert_contains "$OUT" "unauthorized"
}

t_install_old_android() {
  echo apk >"$T/dist/glasses-debug.apk"
  EXTRA_ENV=("STUB_DEVICES=R58M device" STUB_SDK=28)
  run_script install-apk.sh
  assert_eq "$STATUS" 1
  assert_contains "$OUT" "API 29"
}

t_install_and_pair() {
  echo apk >"$T/dist/glasses-debug.apk"
  EXTRA_ENV=("STUB_DEVICES=R58M device")
  run_script install-apk.sh --pair
  assert_eq "$STATUS" 0 "install --pair"
  local log
  log="$(cat "$T/stub.log")"
  assert_contains "$log" "adb -s R58M install -r -g $T/dist/glasses-debug.apk"
  assert_contains "$log" "adb -s R58M shell am start -n dev.openvalet.glasses/.MainActivity -a dev.openvalet.glasses.PAIR --es pair_uri 'glasses://pair?v=1&hosts=10.0.0.2&port=7717&token=$FAKE_LAN_TOKEN&name=test-mac'"
  assert_not_contains "$OUT" "$FAKE_LAN_TOKEN"
  assert_contains "$OUT" "SM-M135F"
}

t_install_builds_when_missing() {
  cp "$STUBS/gradlew" "$T/android/gradlew"
  EXTRA_ENV=("STUB_DEVICES=R58M device")
  run_script install-apk.sh --launch
  assert_eq "$STATUS" 0
  assert_file "$T/dist/glasses-debug.apk"
  assert_contains "$(cat "$T/stub.log")" "gradlew :app:assembleDebug"
  assert_contains "$(cat "$T/stub.log")" "adb -s R58M shell am start -n dev.openvalet.glasses/.MainActivity"
}

# --- start-adapter.sh ---------------------------------------------------------------------------
t_start_port_busy() {
  local portfile="$T/port"
  python3 -c '
import socket, sys, time
s = socket.socket(); s.bind(("127.0.0.1", 0)); s.listen()
open(sys.argv[1], "w").write(str(s.getsockname()[1])); time.sleep(60)
' "$portfile" &
  local pid=$!
  BG_PIDS+=("$pid")
  local i
  for i in $(seq 1 50); do [[ -s "$portfile" ]] && break; sleep 0.1; done
  EXTRA_ENV=("GLASSES_PORT=$(cat "$portfile")" STUB_SERVE_OUT="$T/serve.out")
  run_script start-adapter.sh --no-caffeinate
  kill "$pid" 2>/dev/null || true
  assert_eq "$STATUS" 1
  assert_contains "$OUT" "is busy"
  assert_contains "$OUT" "PID $pid"
  assert_no_file "$T/serve.out"
}

t_start_real_mode() {
  printf 'GLASSES_TEST_MARK=from_dotenv\nGLASSES_PORT=1\n# comment\nexport GLASSES_LOG_LEVEL="debug"\n' >"$T/adapter/.env"
  EXTRA_ENV=(GLASSES_PORT=0 STUB_SERVE_OUT="$T/serve.out")
  run_script start-adapter.sh --no-caffeinate -- --extra-flag
  assert_eq "$STATUS" 0 "start-adapter exit"
  local served
  served="$(cat "$T/serve.out")"
  assert_contains "$served" "args=--extra-flag"
  assert_contains "$served" "GLASSES_TEST_MARK=from_dotenv"
  assert_contains "$served" "GLASSES_PORT=0"           # the environment wins over .env
  assert_contains "$served" $'GLASSES_AGENT_SOCKET=\n'  # real mode does not point at a fake
  assert_not_contains "$served" "socket_live=yes"
  assert_contains "$OUT" "OpenValet's agentd is not reachable yet"
  assert_contains "$OUT" "loaded adapter/.env"
}

t_start_fake_mode() {
  EXTRA_ENV=(GLASSES_PORT=0 STUB_SERVE_OUT="$T/serve.out" STUB_FAKE_MARK="$T/fake.mark")
  run_script start-adapter.sh --fake-agentd --no-caffeinate
  assert_eq "$STATUS" 0 "start-adapter --fake-agentd exit"
  local served sock
  served="$(cat "$T/serve.out")"
  assert_contains "$served" "socket_live=yes"
  assert_contains "$served" "token_len=64"
  assert_contains "$served" "GLASSES_FRESH_SESSION=0"
  sock="$(printf '%s\n' "$served" | sed -n 's/^GLASSES_AGENT_SOCKET=//p')"
  [[ "$sock" == /tmp/glasses-fake.*/agent.sock ]] || fail "unexpected fake socket path '$sock'"
  local i
  for i in $(seq 1 30); do [[ -f "$T/fake.mark" ]] && break; sleep 0.1; done
  assert_eq "$(cat "$T/fake.mark" 2>/dev/null)" terminated "fake agentd stopped on exit"
  assert_no_file "$(dirname "$sock")"
  assert_contains "$(cat "$T/stub.log")" "fake-agentd --socket $sock --token-file $(dirname "$sock")/voice-token --script demo"
}

t_start_fake_mode_exit_code() {
  EXTRA_ENV=(GLASSES_PORT=0 STUB_SERVE_OUT="$T/serve.out" STUB_FAKE_MARK="$T/fake.mark" STUB_SERVE_EXIT=2)
  run_script start-adapter.sh --fake-agentd --no-caffeinate
  assert_eq "$STATUS" 2 "adapter exit code is passed through"
}

t_start_rotate() {
  echo old >"$T/glasses-home/token"
  EXTRA_ENV=(GLASSES_PORT=0 STUB_SERVE_OUT="$T/serve.out")
  run_script start-adapter.sh --rotate-token --no-caffeinate
  assert_eq "$STATUS" 0
  assert_contains "$(cat "$T/stub.log")" "glasses-adapter pair --rotate --uri-only"
  assert_eq "$(cat "$T/glasses-home/token")" "$FAKE_LAN_TOKEN"
  assert_not_contains "$OUT" "$FAKE_LAN_TOKEN"
}

# --- setup-mac.sh -------------------------------------------------------------------------------
t_setup_idempotent() {
  run_script setup-mac.sh --skip-brew --skip-sdk
  assert_contains "$OUT" "sdk.dir=$ANDROID_HOME (created)"
  assert_contains "$OUT" "LAN token: created"
  assert_file "$T/glasses-home/token"
  assert_not_contains "$OUT" "$FAKE_LAN_TOKEN"
  assert_contains "$OUT" "OpenValet.app installed"
  run_script setup-mac.sh --skip-brew --skip-sdk
  assert_contains "$OUT" "sdk.dir=$ANDROID_HOME (unchanged)"
  assert_contains "$OUT" "LAN token: present"
  [[ "$(grep -c 'glasses-adapter pair' "$T/stub.log")" -eq 1 ]] || fail "pair should run only once"
}

t_setup_check_changes_nothing() {
  run_script setup-mac.sh --check --skip-brew --skip-sdk
  assert_no_file "$T/android/local.properties"
  assert_no_file "$T/glasses-home/token"
  assert_eq "$STATUS" 1 "--check reports problems with exit 1"
  assert_contains "$OUT" "local.properties missing or stale"
  assert_not_contains "$(cat "$T/stub.log")" "pair"
}

t_setup_openvalet_detected() {
  mkdir -p "$T/OpenValet.app"
  python3 -c 'import socket,sys; socket.socket(socket.AF_UNIX).bind(sys.argv[1])' "$T/mac-home/run/agent.sock"
  echo "0000" >"$T/mac-home/run/voice-token"
  run_script setup-mac.sh --skip-brew --skip-sdk --skip-adapter
  assert_contains "$OUT" "agentd is reachable"
  assert_not_contains "$OUT" "0000"
}

log "Ops script self-test ($WORK)"
case_run "syntax (bash -n)" t_syntax
case_run "scripts are executable" t_executable
case_run "shellcheck" t_shellcheck
case_run "--help on every script" t_help
case_run "unknown option exits 2" t_bad_option
case_run "env.sh toolchain + idempotent PATH" t_env
case_run "env.sh local.properties" t_local_properties
case_run "env.sh adapter_needs_sync" t_adapter_needs_sync
case_run "build-apk copies + hashes, repeatable" t_build_apk
case_run "build-apk passes gradle args" t_build_apk_extra_args
case_run "build-apk without wrapper" t_build_apk_no_wrapper
case_run "install-apk no device" t_install_no_device
case_run "install-apk two devices / -s" t_install_two_devices
case_run "install-apk unauthorized" t_install_unauthorized
case_run "install-apk old Android" t_install_old_android
case_run "install-apk --pair hides token" t_install_and_pair
case_run "install-apk builds when missing" t_install_builds_when_missing
case_run "start-adapter refuses busy port" t_start_port_busy
case_run "start-adapter real mode + .env" t_start_real_mode
case_run "start-adapter --fake-agentd lifecycle" t_start_fake_mode
case_run "start-adapter passes exit code" t_start_fake_mode_exit_code
case_run "start-adapter --rotate-token" t_start_rotate
case_run "setup-mac idempotent" t_setup_idempotent
case_run "setup-mac --check changes nothing" t_setup_check_changes_nothing
case_run "setup-mac sees OpenValet" t_setup_openvalet_detected

echo >&2
if [[ $FAIL -eq 0 ]]; then
  log "$PASS passed"
  exit 0
fi
printf 'FAILED (%d of %d):%s\n' "$FAIL" "$((PASS + FAIL))" "$FAILED_NAMES" >&2
exit 1
