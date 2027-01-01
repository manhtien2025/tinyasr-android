#!/usr/bin/env bash
# Build tinyasr for Android arm64 inside CT 112 (Debian 13, rustup + NDK 27.2 + JDK 21).
# Output: /opt/build/out/libtinyasr_jni.so  (+ /opt/build/out/libtinyasr_host_test for x86_64 sanity test)
set -euo pipefail

export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export ANDROID_HOME=/opt/android-sdk
export NDK=$ANDROID_HOME/ndk/27.2.12479018
export TOOLCHAIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64
. /root/.cargo/env

SRC=/opt/build/tinyasr-src
OUT=/opt/build/out
mkdir -p "$OUT"

if [ ! -d "$SRC/src" ]; then
  rm -rf "$SRC"
  git clone --filter=blob:none --no-checkout --depth 1 https://github.com/dkaraush/tinyasr.git "$SRC"
  cd "$SRC"
  git sparse-checkout init --cone
  git sparse-checkout set src include
  git checkout
fi
cd "$SRC"
ls src include include/*.h >/dev/null

# 1) Android arm64 static lib
export CC_aarch64_linux_android=$TOOLCHAIN/bin/aarch64-linux-android26-clang
export AR_aarch64_linux_android=$TOOLCHAIN/bin/llvm-ar
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$TOOLCHAIN/bin/aarch64-linux-android26-clang
cargo build --release --features c-api --target aarch64-linux-android -j 2

# 2) JNI shim -> libtinyasr_jni.so
cd "$SRC"
$TOOLCHAIN/bin/aarch64-linux-android26-clang -shared -fPIC -O2 \
  -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I include \
  /opt/build/tinyasr-android/app/src/main/jni/tinyasr_jni.c \
  target/aarch64-linux-android/release/libtinyasr.a \
  -o "$OUT/libtinyasr_jni.so" -lm -ldl -llog
ls -la "$OUT/libtinyasr_jni.so"


# 2b) Host x86_64 JNI shim for the JVM smoke test (curl) -> libtinyasr_jni_host.so
cd "$SRC"
gcc -shared -fPIC -O2 -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I include \
  /opt/build/tinyasr-android/app/src/main/jni/tinyasr_jni.c \
  target/release/libtinyasr.a -o "$OUT/libtinyasr_jni_host.so" -lpthread -lm -ldl
ls -la "$OUT/libtinyasr_jni_host.so"

# 3) Host x86_64 build + small C harness to sanity-check the C API with the real model
cargo build --release --features c-api -j 2
cat > /opt/build/host_test.c <<'EOF'
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include "tinyasr.h"

/* minimal 16-bit WAV reader -> mono 16 kHz float (input wav must be 16 kHz mono s16) */
int main(int argc, char **argv) {
    char err[512]; err[0] = 0;
    tinyasr_models *m = tinyasr_load_file(argv[1], argv[2], err, sizeof err);
    if (!m) { fprintf(stderr, "load failed: %s\n", err); return 1; }
    printf("tinyasr v%u chunk_ms=%u langs:", tinyasr_version(), tinyasr_chunk_ms(m));
    for (uint32_t i = 0; i < tinyasr_lang_count(m); i++) printf(" %s", tinyasr_lang(m, i));
    printf("\n");
    FILE *f = fopen(argv[3], "rb");
    fseek(f, 0, SEEK_END); long sz = ftell(f); fseek(f, 44, SEEK_SET);
    long n = (sz - 44) / 2;
    float *pcm = malloc(sizeof(float) * n);
    int16_t *raw = malloc(sz - 44);
    fread(raw, 1, sz - 44, f); fclose(f);
    for (long i = 0; i < n; i++) pcm[i] = raw[i] / 32768.0f;
    tinyasr_file *tf = tinyasr_file_new(m, argv[4], 0, err, sizeof err);
    if (!tf) { fprintf(stderr, "file_new failed: %s\n", err); return 1; }
    long off = 0;
    while (off < n) {
        long c = (n - off) > 4096 ? 4096 : (n - off);
        tinyasr_file_push(tf, pcm + off, c);
        off += c;
        const char *ev;
        while ((ev = tinyasr_file_next(tf))) printf("PIECE %s\n", ev);
    }
    tinyasr_file_finish(tf);
    const char *ev;
    while ((ev = tinyasr_file_next(tf))) printf("PIECE %s\n", ev);
    tinyasr_file_free(tf);
    tinyasr_free(m);
    return 0;
}
EOF
gcc -O2 -I include /opt/build/host_test.c target/release/libtinyasr.a -o "$OUT/tinyasr_host_test" -lpthread -ldl -lm
ls -la "$OUT/tinyasr_host_test"
echo BUILD_OK
