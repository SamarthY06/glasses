#!/usr/bin/env bash
# Build the Glasses debug APK and copy it to dist/glasses-debug.apk.
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/env.sh"

usage() {
  cat <<'EOF'
Usage: scripts/build-apk.sh [--test] [--clean] [-- <extra gradle args>]

Builds the Glasses Android app (debug) with the Gradle wrapper in android/ and copies it
to dist/glasses-debug.apk, then prints its size and SHA-256. Safe to repeat: Gradle only
rebuilds what changed.

Options:
  --test      also run the unit tests (testDebugUnitTest)
  --clean     run 'clean' first
  -h, --help  show this help
EOF
}

RUN_TESTS=0 CLEAN=0 EXTRA=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --test) RUN_TESTS=1 ;;
    --clean) CLEAN=1 ;;
    -h|--help) usage; exit 0 ;;
    --) shift; EXTRA=("$@"); break ;;
    *) usage_error "unknown option: $1" ;;
  esac
  shift
done

GRADLEW="$GLASSES_ANDROID_DIR/gradlew"
[[ -x "$GRADLEW" ]] || die "Gradle wrapper not found at $GRADLEW"
[[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]] || die "JDK 17 not found (run scripts/setup-mac.sh)"
[[ -d "$ANDROID_HOME/platforms/android-35" ]] || die "Android SDK platform 35 missing in $ANDROID_HOME (run scripts/setup-mac.sh)"

state="$(write_local_properties "$GLASSES_ANDROID_DIR")"
[[ "$state" == unchanged ]] || info "android/local.properties $state"

TASKS=()
[[ $CLEAN -eq 1 ]] && TASKS+=(clean)
TASKS+=(:app:assembleDebug)
[[ $RUN_TESTS -eq 1 ]] && TASKS+=(:app:testDebugUnitTest)

log "Gradle: ${TASKS[*]}"
(cd "$GLASSES_ANDROID_DIR" && "$GRADLEW" "${TASKS[@]}" ${EXTRA[@]+"${EXTRA[@]}"})

APK="$GLASSES_ANDROID_DIR/app/build/outputs/apk/debug/app-debug.apk"
[[ -f "$APK" ]] || die "build finished but $APK is missing"

mkdir -p "$GLASSES_DIST_DIR"
OUT="$GLASSES_DIST_DIR/$GLASSES_APK_NAME"
tmp="$(mktemp "$GLASSES_DIST_DIR/.glasses-apk.XXXXXX")"
cp "$APK" "$tmp"
mv -f "$tmp" "$OUT"

log "APK ready: $OUT"
info "size:   $(human_size "$OUT")"
info "sha256: $(sha256_of "$OUT")"
