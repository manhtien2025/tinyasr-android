#!/usr/bin/env bash
# Entry point on the Mac: sync the whole source tree to CT 112 and run scripts/ct_tests.sh there.
# Excludes build dirs, bundled model assets and jniLibs (those live only in the LXC copy).
set -uo pipefail
REPO="$(cd "$(dirname "$0")/.." && pwd)"
PVE=root@192.168.31.200
ssh -o ConnectTimeout=8 "$PVE" true || { echo "cannot reach PVE"; exit 1; }

tar czf /tmp/tinyasr-src.tgz -C "$REPO" \
  --exclude='.gradle' --exclude='build' --exclude='*.apk' \
  --exclude='app/src/main/assets' --exclude='app/src/main/jniLibs' \
  app/build.gradle.kts app/src/main/AndroidManifest.xml \
  app/src/main/java gradle.properties settings.gradle.kts build.gradle.kts local.properties \
  tests scripts/ct_tests.sh
scp -q /tmp/tinyasr-src.tgz "$PVE:/tmp/tinyasr-src.tgz"
scp -q "$REPO/scripts/ct_tests.sh" "$PVE:/tmp/ct_tests.sh"
scp -q "$REPO/tests/Test.java" "$PVE:/tmp/Test.java"
scp -q "$REPO/tests/ResamplerTest.java" "$PVE:/tmp/ResamplerTest.java"
scp -q "$REPO/tests/TranscriptStoreTest.java" "$PVE:/tmp/TranscriptStoreTest.java"

ssh "$PVE" '
set -e
pct push 112 /tmp/tinyasr-src.tgz /tmp/tinyasr-src.tgz
pct push 112 /tmp/ct_tests.sh /tmp/ct_tests.sh
pct push 112 /tmp/Test.java /tmp/Test.java
pct push 112 /tmp/ResamplerTest.java /tmp/ResamplerTest.java
pct push 112 /tmp/TranscriptStoreTest.java /tmp/TranscriptStoreTest.java
pct exec 112 -- bash -c "mkdir -p /opt/build/tinyasr-android && tar xzf /tmp/tinyasr-src.tgz -C /opt/build/tinyasr-android && bash /tmp/ct_tests.sh"
'
