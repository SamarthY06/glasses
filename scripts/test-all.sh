#!/usr/bin/env bash
# Every check from CLAUDE.md's definition of done, in one command.
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/env.sh"

usage() {
  cat <<'EOF'
Usage: scripts/test-all.sh [--skip-adapter] [--skip-android] [--skip-scripts]

Runs, in order, stopping at the first failure:
  1. scripts:  scripts/test-scripts.sh (syntax, shellcheck if installed, behaviour)
  2. adapter:  uv sync, ruff check, mypy, pytest (in adapter/)
  3. android:  ./gradlew assembleDebug testDebugUnitTest (in android/)

Options:
  --skip-adapter   skip step 2
  --skip-android   skip step 3
  --skip-scripts   skip step 1
  -h, --help       show this help
EOF
}

DO_ADAPTER=1 DO_ANDROID=1 DO_SCRIPTS=1
while [[ $# -gt 0 ]]; do
  case "$1" in
    --skip-adapter) DO_ADAPTER=0 ;;
    --skip-android) DO_ANDROID=0 ;;
    --skip-scripts) DO_SCRIPTS=0 ;;
    -h|--help) usage; exit 0 ;;
    *) usage_error "unknown option: $1" ;;
  esac
  shift
done

if [[ $DO_SCRIPTS -eq 1 ]]; then
  log "Scripts"
  "$GLASSES_SCRIPTS_DIR/test-scripts.sh"
fi

if [[ $DO_ADAPTER -eq 1 ]]; then
  log "Glasses Adapter checks"
  need "$GLASSES_UV" "brew install uv"
  [[ -f "$GLASSES_ADAPTER_DIR/pyproject.toml" ]] || die "adapter/ not found at $GLASSES_ADAPTER_DIR"
  (
    cd "$GLASSES_ADAPTER_DIR"
    "$GLASSES_UV" sync
    "$GLASSES_UV" run ruff check
    "$GLASSES_UV" run mypy
    "$GLASSES_UV" run pytest
  )
fi

if [[ $DO_ANDROID -eq 1 ]]; then
  log "Android build and unit tests"
  [[ -x "$GLASSES_ANDROID_DIR/gradlew" ]] || die "Gradle wrapper not found at $GLASSES_ANDROID_DIR/gradlew"
  write_local_properties "$GLASSES_ANDROID_DIR" >/dev/null
  (cd "$GLASSES_ANDROID_DIR" && ./gradlew assembleDebug testDebugUnitTest)
fi

log "All checks passed."
