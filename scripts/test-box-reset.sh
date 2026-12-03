#!/bin/sh
# For e2e/box.ts against a phone or tablet running "Kimem on this tablet" (debug app, over adb):
# wipes its database so it starts unpaired, like .dev/box.sh reset. Its Kimem stays installed.
#   adb reverse tcp:3102 tcp:3102; adb reverse tcp:9198 tcp:9198   (kimem.app and the test printer)
#   adb forward tcp:3301 tcp:3300; adb forward tcp:5546 tcp:5544   (the tablet's Kimem and database)
#   BOX_RESET="sh tablet/android/scripts/test-box-reset.sh" BASE_URL=http://localhost:3102 \
#     BOX_URL=http://127.0.0.1:3301 BOX_DATABASE_URL=postgres://postgres@127.0.0.1:5546/postgres pnpm tsx e2e/box.ts
set -eu
PKG=app.kimem.tablet.debug
CLOUD="${CLOUD:-http://localhost:3102}"
adb shell am force-stop $PKG
adb shell "run-as $PKG sh -c 'rm -rf files/kimem/data/pg files/kimem/data/migrated files/kimem/data/pair-code files/kimem/data/pids files/kimem/data/update-now'"
adb shell am start -n $PKG/app.kimem.tablet.MainActivity --es cloud "$CLOUD" --ez runHere true --es env "KIMEM_TAKEOVER_MS=${KIMEM_TAKEOVER_MS:-10000}" >/dev/null
for i in $(seq 1 120); do
  c=$(curl -s -o /dev/null -w "%{http_code}" -m 3 http://127.0.0.1:3301/box || true)
  case "$c" in 200|307) echo "tablet ready (unpaired)"; exit 0 ;; esac
  sleep 1
done
echo "tablet not ready"; exit 1
