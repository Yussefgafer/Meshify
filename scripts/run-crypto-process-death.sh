#!/bin/sh
# Host driver for CryptoProcessDeathInstrumentedTest.
#
# Runs the writer phase, waits for its ready file, force-stops the app, asserts
# the writer PID is gone, then always runs the reader phase to restore identity
# and reply-key state. Cleans up the test-only preferences file afterwards.
#
# Usage: ANDROID_SERIAL=<device> scripts/run-crypto-process-death.sh <identity|reply|rotation>
#
# Requires a debuggable build of the app on the target device.

set -u

SUITE="${1:-}"
case "$SUITE" in
  identity|reply|rotation) ;;
  *)
    echo "Usage: $0 <identity|reply|rotation>" >&2
    exit 2
    ;;
esac

APP_PACKAGE="com.p2p.meshify"
TEST_CLASS="com.p2p.meshify.crypto.CryptoProcessDeathInstrumentedTest"
TEST_COMPONENT="com.p2p.meshify.test/com.p2p.meshify.HiltTestRunner"
EXTERNAL_FILES="/sdcard/Android/data/$APP_PACKAGE/files"
PREFS_XML="shared_prefs/meshify_crypto_process_death_test.xml"

case "$SUITE" in
  identity)
    READY_FILE="meshify_identity_process_death_ready"
    METHOD_PREFIX="identity"
    ;;
  reply)
    READY_FILE="meshify_reply_process_death_ready"
    METHOD_PREFIX="reply"
    ;;
  rotation)
    READY_FILE="meshify_reply_rotation_process_death_ready"
    METHOD_PREFIX="rotation"
    ;;
esac

ADB="adb"
if [ -n "${ANDROID_SERIAL:-}" ]; then
  ADB="adb -s $ANDROID_SERIAL"
fi

log() { echo "[driver] $*"; }
fail() { echo "[driver] ERROR: $*" >&2; exit 1; }
recovery_hint() {
  echo "[driver] If the writer already cleared production preferences, restore state by running:" >&2
  echo "  $ADB shell am instrument -w -e class \"$TEST_CLASS#${METHOD_PREFIX}Reader\" -e suite \"$SUITE\" -e mode reader -e allow_destructive_identity_tests true \"$TEST_COMPONENT\"" >&2
}
trap 'recovery_hint' INT TERM

# Remove stale ready file from a previous interrupted run.
$ADB shell rm -f "$EXTERNAL_FILES/$READY_FILE" 2>/dev/null

log "Starting writer phase (${METHOD_PREFIX}Writer, suite=$SUITE)"
$ADB shell am instrument \
  -e class "$TEST_CLASS#${METHOD_PREFIX}Writer" \
  -e suite "$SUITE" \
  -e mode writer \
  -e allow_destructive_identity_tests true \
  "$TEST_COMPONENT" >/dev/null 2>&1

# Wait for the ready file; the writer writes its PID into it.
log "Waiting for ready file $READY_FILE"
READY=""
i=0
while [ $i -lt 60 ]; do
  if $ADB shell test -f "$EXTERNAL_FILES/$READY_FILE" 2>/dev/null; then
    READY=1
    break
  fi
  i=$((i + 1))
  sleep 1
done
if [ -z "$READY" ]; then
  recovery_hint
  fail "Writer did not create ready file within 60s (check opt-in argument)"
fi

WRITER_PID=$($ADB shell cat "$EXTERNAL_FILES/$READY_FILE" 2>/dev/null | tr -d '[:space:]')
if [ -z "$WRITER_PID" ]; then
  recovery_hint
  fail "Ready file is empty"
fi
log "Writer PID: $WRITER_PID"

# Force-stop the app; the writer process must die with it.
log "Force-stopping $APP_PACKAGE"
$ADB shell am force-stop "$APP_PACKAGE"

# Assert the writer PID is gone. Record the result but do not exit yet;
# the reader must always run to restore state.
GONE=""
i=0
while [ $i -lt 30 ]; do
  if ! $ADB shell test -d "/proc/$WRITER_PID" 2>/dev/null; then
    GONE=1
    break
  fi
  i=$((i + 1))
  sleep 1
done
if [ -z "$GONE" ]; then
  log "WARNING: writer PID $WRITER_PID is still alive after force-stop"
fi

# Always run the reader phase to restore identity and reply-key state.
log "Running reader phase (${METHOD_PREFIX}Reader, suite=$SUITE)"
READER_OUT=$($ADB shell am instrument -w \
  -e class "$TEST_CLASS#${METHOD_PREFIX}Reader" \
  -e suite "$SUITE" \
  -e mode reader \
  -e allow_destructive_identity_tests true \
  "$TEST_COMPONENT" 2>&1)
READER_RC=$?
echo "$READER_OUT"

if ! echo "$READER_OUT" | rg -q "OK \(1 test\)"; then
  fail "Reader phase did not report OK (1 test) (exit=$READER_RC)"
fi

if [ -z "$GONE" ]; then
  fail "Writer PID $WRITER_PID is still alive after force-stop"
fi

# Clean up the test-only preferences file and any remaining ready file.
$ADB shell run-as "$APP_PACKAGE" rm -f "$PREFS_XML" 2>/dev/null
$ADB shell rm -f "$EXTERNAL_FILES/$READY_FILE" 2>/dev/null

log "Suite $SUITE completed successfully"
exit 0
