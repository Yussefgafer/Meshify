#!/bin/sh
# Host driver for RoomProcessDeathInstrumentedTest.
#
# Runs the writer phase, waits for its ready file, force-stops the app, asserts
# the writer PID is gone, then always runs the reader phase to verify persisted
# state and clean up the test database. Test-only files are removed on every
# exit path, including reader failure and interruption.
#
# Usage: ANDROID_SERIAL=<device> scripts/run-room-process-death.sh <persistence|pending_queue>
#
# Requires a debuggable build of the app on the target device.

set -u

SUITE="${1:-}"
case "$SUITE" in
  persistence|pending_queue) ;;
  *)
    echo "Usage: $0 <persistence|pending_queue>" >&2
    exit 2
    ;;
esac

APP_PACKAGE="com.p2p.meshify"
TEST_CLASS="com.p2p.meshify.data.RoomProcessDeathInstrumentedTest"
TEST_COMPONENT="com.p2p.meshify.test/com.p2p.meshify.HiltTestRunner"
EXTERNAL_FILES="/sdcard/Android/data/$APP_PACKAGE/files"
PREFS_XML="shared_prefs/meshify_room_process_death_test.xml"
TEST_DB="meshify-room-process-death-test.db"
# The test settings DataStore file. Both the filesDir root and the datastore
# subdirectory layouts are covered; rm -f ignores a missing path.
TEST_DATASTORE_ROOT="files/room_process_death_test_settings.preferences_pb"
TEST_DATASTORE_DIR="files/datastore/room_process_death_test_settings.preferences_pb"

case "$SUITE" in
  persistence)
    READY_FILE="meshify_room_persistence_process_death_ready"
    METHOD_PREFIX="persistence"
    ;;
  pending_queue)
    READY_FILE="meshify_room_pending_queue_process_death_ready"
    METHOD_PREFIX="pendingQueue"
    ;;
esac

ADB="adb"
if [ -n "${ANDROID_SERIAL:-}" ]; then
  ADB="adb -s $ANDROID_SERIAL"
fi

log() { echo "[driver] $*"; }
fail() { echo "[driver] ERROR: $*" >&2; exit 1; }
recovery_hint() {
  echo "[driver] If the writer left test state behind, clean up by running:" >&2
  echo "  $ADB shell am instrument -w -e class \"$TEST_CLASS#${METHOD_PREFIX}Reader\" -e suite \"$SUITE\" -e mode reader -e allow_destructive_room_tests true \"$TEST_COMPONENT\"" >&2
}

# Remove test-only database, preferences, DataStore, and ready files. Safe to
# run at any point; missing files are ignored. Never touches production data.
cleanup() {
  $ADB shell run-as "$APP_PACKAGE" rm -f "$PREFS_XML" 2>/dev/null
  $ADB shell run-as "$APP_PACKAGE" rm -f "$TEST_DATASTORE_ROOT" "$TEST_DATASTORE_DIR" 2>/dev/null
  $ADB shell run-as "$APP_PACKAGE" rm -f "databases/$TEST_DB" "databases/$TEST_DB-wal" "databases/$TEST_DB-shm" "databases/$TEST_DB-journal" 2>/dev/null
  $ADB shell rm -f "$EXTERNAL_FILES/$READY_FILE" 2>/dev/null
}

# On interruption, clean up test state and exit. The exit trap covers every
# other exit path so test files are always removed.
trap 'cleanup; exit 1' INT TERM
trap cleanup 0

# Remove stale ready file from a previous interrupted run.
$ADB shell rm -f "$EXTERNAL_FILES/$READY_FILE" 2>/dev/null

log "Starting writer phase (${METHOD_PREFIX}Writer, suite=$SUITE)"
$ADB shell am instrument \
  -e class "$TEST_CLASS#${METHOD_PREFIX}Writer" \
  -e suite "$SUITE" \
  -e mode writer \
  -e allow_destructive_room_tests true \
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
# the reader must always run to verify and clean up.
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

# Always run the reader phase to verify persisted state and clean up.
log "Running reader phase (${METHOD_PREFIX}Reader, suite=$SUITE)"
READER_OUT=$($ADB shell am instrument -w \
  -e class "$TEST_CLASS#${METHOD_PREFIX}Reader" \
  -e suite "$SUITE" \
  -e mode reader \
  -e allow_destructive_room_tests true \
  "$TEST_COMPONENT" 2>&1)
READER_RC=$?
echo "$READER_OUT"

# Clean up test-only files before the final fail checks so a reader failure
# or a surviving writer PID cannot skip cleanup.
cleanup

if ! echo "$READER_OUT" | rg -q "OK \(1 test\)"; then
  fail "Reader phase did not report OK (1 test) (exit=$READER_RC)"
fi

if [ -z "$GONE" ]; then
  fail "Writer PID $WRITER_PID is still alive after force-stop"
fi

log "Suite $SUITE completed successfully"
exit 0
