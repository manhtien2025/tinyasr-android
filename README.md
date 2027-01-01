# TinyASR Android — STT hoàn toàn trên điện thoại

Ứng dụng Android ghi âm / chuyển file thành văn bản bằng [TinyASR](https://github.com/dkaraush/tinyasr)
của Telegram. Không có quyền INTERNET trong manifest: model, VAD và bộ tách câu chạy 100% on-device.

## Tính năng
- **Ghi âm trực tiếp** (16 kHz mono float từ `AudioRecord`) → phụ đề thời gian thực, chữ tự ổn định khi hết câu.
- **Chọn file** (m4a, wav, mp3, mp4/webm có audio track…) → giải mã bằng `MediaCodec`, resample về 16 kHz, xuất văn bản có timestamp.
- **Đổi ngôn ngữ**: Tiếng Việt (`vi.tzf`, WER 6.8% FLEURS) và English/Russian/Ukrainian (`en-ru-uk.tzf`).
- Model nằm trong APK assets, lần đầu chạy được giải nén sang `filesDir` (không cần mạng).
- Luồng suy luận được ghim vào nhân CPU "big" theo `cpu_capacity` (theo khuyến cáo của tinyasr.h cho Android).

## Kiến trúc
- `app/src/main/jni/tinyasr_jni.c` — cầu JNI: `Native.load/sessionNew/sessionPush/sessionFinish/fileNew/filePush/fileNext/...`
- `app/src/main/java/com/manhtien/tinyasr/Native.java` — khai báo native
- `app/src/main/java/com/manhtien/tinyasr/MainActivity.java` — UI + AudioRecord + MediaExtractor/MediaCodec + resampler streaming
- `libtinyasr_jni.so` (arm64-v8a) = tinyasr C API (Rust, `--features c-api`) liên kết tĩnh + shim JNI
- `scripts/build_native.sh` — script build đã dùng (cross-compile Rust → aarch64-linux-android bằng NDK 27)

## Build
Cần: JDK 17+, Android SDK 34, NDK 27.2, Rust + target `aarch64-linux-android`.
```bash
# 1) model (không commit vào repo vì ~80 MB)
mkdir -p app/src/main/assets/models && cd app/src/main/assets/models
curl -L -O https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/vi.tzf.gz
curl -L -O https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/en-ru-uk.tzf.gz
curl -L -O https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz
curl -L -O https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/tinypar.tpar.gz
for f in *.gz; do gzip -dc "$f" > "${f%.gz}" && rm "$f"; done
# 2) native lib (xem scripts/build_native.sh) → app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so
# 3) ./gradlew assembleDebug
```

## Giấy phép
- TinyASR: **GPL-3.0 kèm app-store exception** (© dkaraush / Telegram). App này dùng nó nên cũng phát hành theo GPL-3.0: mã nguồn mở tại repo này.
- Model thuộc repo `TelegramMessenger/TinyASR` (HuggingFace).
