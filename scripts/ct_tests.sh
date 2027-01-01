#!/usr/bin/env bash
# Runs INSIDE CT 112. Tests the current source tree in /opt/build/tinyasr-android:
#   1) Resampler unit tests (pure Java, host JVM)
#   2) JNI smoke test via host-built libtinyasr_jni_host.so + real models on a WAV
#   3) Android APK build (gradle assembleDebug)
set -uo pipefail
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export ANDROID_HOME=/opt/android-sdk
export PATH="$JAVA_HOME/bin:$PATH"
APP=/opt/build/tinyasr-android
JAVA_DIR=$APP/app/src/main/java/com/manhtien/tinyasr
rc=0

echo "=== [0/3] TranscriptStore unit tests ==="
rm -rf /tmp/tt/classes3 && mkdir -p /tmp/tt/classes3
if javac -d /tmp/tt/classes3 "$JAVA_DIR/TranscriptStore.java" /tmp/TranscriptStoreTest.java; then
  java -cp /tmp/tt/classes3 com.manhtien.tinyasr.TranscriptStoreTest || rc=1
else
  echo "STORE COMPILE FAILED"; rc=1
fi

echo "=== [1/3] Resampler unit tests ==="
rm -rf /tmp/tt/classes2 && mkdir -p /tmp/tt/classes2
if javac -d /tmp/tt/classes2 "$JAVA_DIR/Resampler.java" /tmp/ResamplerTest.java; then
  java -cp /tmp/tt/classes2 com.manhtien.tinyasr.ResamplerTest || rc=1
else
  echo "RESAMPLER COMPILE FAILED"; rc=1
fi

echo "=== [2/3] JNI smoke test (host x86_64 JVM + real model) ==="
rm -rf /tmp/tt/classes && mkdir -p /tmp/tt/classes /tmp/tt/hostlib
# Native's static block calls System.loadLibrary("tinyasr_jni"): expose the host build under that name
ln -sf /opt/build/out/libtinyasr_jni_host.so /tmp/tt/hostlib/libtinyasr_jni.so
[ -f /tmp/tt/tinylid.bin ] || gzip -dc "$APP/app/src/main/assets/models/tinylid.bin.gz" > /tmp/tt/tinylid.bin 2>/dev/null
if javac -d /tmp/tt/classes "$JAVA_DIR/Native.java" /tmp/Test.java; then
  cd /tmp/tt
  java -Djava.library.path=/tmp/tt/hostlib -cp /tmp/tt/classes com.manhtien.tinyasr.Test \
    /opt/build/out/libtinyasr_jni_host.so /tmp/tt/en-ru-uk.tzf /tmp/tt/silero_vad.onnx \
    "$APP/app/src/main/assets/models/tinypar.tpar" /tmp/tt/t.wav /tmp/tt/tinylid.bin 2>&1 \
    | grep -E '^(version=|chunkMs=|progress=|FIN |elapsed_ms=|lidLoad=|LID|HOST_JNI_OK|Exception|Error)' \
    | cut -c1-300
  # fail if HOST_JNI_OK missing
  cd /tmp/tt
  LIDARGS=()
  [ -f /tmp/tt/zh_stt.wav ] && LIDARGS+=(/tmp/tt/zh_stt.wav "vi,zh-Hans")
  [ -f /tmp/tt/ja_stt.wav ] && LIDARGS+=(/tmp/tt/ja_stt.wav "vi,ja")
  [ -f /tmp/tt/ko_stt.wav ] && LIDARGS+=(/tmp/tt/ko_stt.wav "vi,ko")
  [ -f /tmp/tt/vi_stt.wav ] && LIDARGS+=(/tmp/tt/vi_stt.wav "vi,zh-Hans")
  OUT=$(java -Djava.library.path=/tmp/tt/hostlib -cp /tmp/tt/classes com.manhtien.tinyasr.Test \
    /opt/build/out/libtinyasr_jni_host.so /tmp/tt/en-ru-uk.tzf /tmp/tt/silero_vad.onnx \
    "$APP/app/src/main/assets/models/tinypar.tpar" /tmp/tt/t.wav /tmp/tt/tinylid.bin "${LIDARGS[@]}" 2>/dev/null)
  echo "$OUT" | grep -q HOST_JNI_OK && echo "JNI_SMOKE_OK" || { echo "JNI_SMOKE_FAILED"; rc=1; }
  echo "$OUT" | grep -q "^LID=en" && echo "LID_EN_OK" || { echo "LID_EN_FAILED"; rc=1; }
  echo "$OUT" | grep "^LIDX " || true
else
  echo "JNI TEST COMPILE FAILED"; rc=1
fi

echo "=== [3/3] Android APK build ==="
cd "$APP"
/opt/gradle-8.7/bin/gradle --no-daemon -q assembleDebug > /tmp/gradle.log 2>&1
grep -E 'error|FAILED|BUILD' /tmp/gradle.log | head -20
if grep -qE 'error:|FAILED' /tmp/gradle.log; then echo "GRADLE HAD ERRORS"; rc=1; fi
[ -s /tmp/gradle.log ] && { echo '--- gradle.log ---'; tail -15 /tmp/gradle.log; }
ls -la app/build/outputs/apk/debug/app-debug.apk 2>/dev/null || { echo "APK MISSING"; rc=1; }

echo "=== [4/4] APK sanity checks ==="
APK=$APP/app/build/outputs/apk/debug/app-debug.apk
if [ -f "$APK" ]; then
  unzip -l "$APK" | grep -q "lib/arm64-v8a/libtinyasr_jni.so" && echo "PASS apk contains lib/arm64-v8a/libtinyasr_jni.so" || { echo "FAIL missing native lib in APK"; rc=1; }
  # jniLibs is not synced from the Mac: a stale .so silently ships (missing lidLoad => UnsatisfiedLinkError on device)
  SYMS=$(nm -D "$APP/app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so" 2>/dev/null || true)
  for s in load sessionNew fileNew lidLoad lidDetect; do
    grep -q "Java_com_manhtien_tinyasr_Native_${s}\$" <<< "$SYMS" && echo "PASS arm64 lib exports Native.${s}" || { echo "FAIL arm64 lib missing Native.${s} — run build_native.sh and copy out/libtinyasr_jni.so"; rc=1; }
  done
  for m in vi.tzf en-ru-uk.tzf zh.tzf ja.tzf ko.tzf silero_vad.onnx tinylid.bin tinypar.tpar; do
    unzip -l "$APK" | grep -q "assets/models/$m" && echo "PASS apk contains models/$m" || { echo "FAIL missing models/$m"; rc=1; }
  done
  # the static loader must actually be in the dex, otherwise the lib is never loaded on device
  rm -f /tmp/tt/apk/*.dex 2>/dev/null; mkdir -p /tmp/tt/apk
  (cd /tmp/tt/apk && unzip -o -q "$APK" "*.dex")
  grep -a -q "tinyasr_jni" /tmp/tt/apk/*.dex && echo "PASS dex calls loadLibrary(tinyasr_jni)" || { echo "FAIL dex has no tinyasr_jni loadLibrary call"; rc=1; }
  grep -a -q "loadLibrary" /tmp/tt/apk/*.dex || { echo "FAIL no loadLibrary call in dex"; rc=1; }
  AAPT=$(ls "$ANDROID_HOME"/build-tools/*/aapt 2>/dev/null | tail -1)
  if [ -n "$AAPT" ]; then
    PERMS=$("$AAPT" dump badging "$APK" | grep "uses-permission" | grep -v RECORD_AUDIO || true)
    [ -z "$PERMS" ] && echo "PASS only RECORD_AUDIO permission (no INTERNET)" || { echo "FAIL unexpected permissions: $PERMS"; rc=1; }
  fi
fi

echo "=== RESULT: rc=$rc ==="
exit $rc
