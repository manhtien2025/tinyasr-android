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

echo "=== [1/3] Resampler unit tests ==="
rm -rf /tmp/tt/classes2 && mkdir -p /tmp/tt/classes2
if javac -d /tmp/tt/classes2 "$JAVA_DIR/Resampler.java" /tmp/ResamplerTest.java; then
  java -cp /tmp/tt/classes2 com.manhtien.tinyasr.ResamplerTest || rc=1
else
  echo "RESAMPLER COMPILE FAILED"; rc=1
fi

echo "=== [2/3] JNI smoke test (host x86_64 JVM + real model) ==="
rm -rf /tmp/tt/classes && mkdir -p /tmp/tt/classes
if javac -d /tmp/tt/classes "$JAVA_DIR/Native.java" /tmp/Test.java; then
  cd /tmp/tt
  java -cp /tmp/tt/classes com.manhtien.tinyasr.Test \
    /opt/build/out/libtinyasr_jni_host.so /tmp/tt/en-ru-uk.tzf /tmp/tt/silero_vad.onnx \
    "$APP/app/src/main/assets/models/tinypar.tpar" /tmp/tt/t.wav 2>&1 \
    | grep -E '^(version=|chunkMs=|progress=|FIN |elapsed_ms=|HOST_JNI_OK|Exception|Error)' \
    | cut -c1-300
  # fail if HOST_JNI_OK missing
  cd /tmp/tt
  java -cp /tmp/tt/classes com.manhtien.tinyasr.Test \
    /opt/build/out/libtinyasr_jni_host.so /tmp/tt/en-ru-uk.tzf /tmp/tt/silero_vad.onnx \
    "$APP/app/src/main/assets/models/tinypar.tpar" /tmp/tt/t.wav 2>/dev/null | grep -q HOST_JNI_OK \
    && echo "JNI_SMOKE_OK" || { echo "JNI_SMOKE_FAILED"; rc=1; }
else
  echo "JNI TEST COMPILE FAILED"; rc=1
fi

echo "=== [3/3] Android APK build ==="
cd "$APP"
/opt/gradle-8.7/bin/gradle --no-daemon -q assembleDebug 2>&1 | grep -E 'error|FAILED|BUILD' | head -20
ls -la app/build/outputs/apk/debug/app-debug.apk 2>/dev/null || { echo "APK MISSING"; rc=1; }

echo "=== RESULT: rc=$rc ==="
exit $rc
