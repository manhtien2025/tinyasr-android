#!/usr/bin/env bash
# Entry point on the Mac: sync the Java test harness + sources to CT 112 and run scripts/ct_tests.sh there.
set -uo pipefail
REPO="$(cd "$(dirname "$0")/.." && pwd)"
PVE=root@192.168.31.200
ssh -o ConnectTimeout=8 "$PVE" true || { echo "cannot reach PVE"; exit 1; }

scp -q "$REPO/app/src/main/java/com/manhtien/tinyasr/"*.java "$PVE:/tmp/"
scp -q "$REPO/tests/Test.java" "$PVE:/tmp/Test.java"
scp -q "$REPO/tests/ResamplerTest.java" "$PVE:/tmp/ResamplerTest.java"
scp -q "$REPO/tests/TranscriptStoreTest.java" "$PVE:/tmp/TranscriptStoreTest.java"
scp -q "$REPO/scripts/ct_tests.sh" "$PVE:/tmp/ct_tests.sh"

ssh "$PVE" '
set -e
for f in MainActivity Native GlassUi Resampler TranscriptStore; do pct push 112 /tmp/$f.java /opt/build/tinyasr-android/app/src/main/java/com/manhtien/tinyasr/$f.java; done
pct push 112 /tmp/Test.java /tmp/Test.java
pct push 112 /tmp/ResamplerTest.java /tmp/ResamplerTest.java
pct push 112 /tmp/TranscriptStoreTest.java /tmp/TranscriptStoreTest.java
pct push 112 /tmp/ct_tests.sh /tmp/ct_tests.sh
pct exec 112 -- bash /tmp/ct_tests.sh
'
