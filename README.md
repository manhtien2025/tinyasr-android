# TinyASR Android — STT hoàn toàn trên điện thoại

Ứng dụng Android ghi âm / chuyển file thành văn bản bằng [TinyASR](https://github.com/dkaraush/tinyasr)
của Telegram. Không có quyền INTERNET trong manifest: model, VAD và bộ tách câu chạy 100% on-device.

## Tính năng
- **Ghi âm trực tiếp** (16 kHz mono float từ `AudioRecord`) → phụ đề thời gian thực, chữ tự ổn định khi hết câu.
- **Chọn file** (m4a, wav, mp3, mp4/webm có audio track…) → giải mã bằng `MediaCodec`, resample về 16 kHz, xuất văn bản có timestamp.
- **Chọn ngôn ngữ, có chế độ song ngữ**: Tiếng Việt (`vi.tzf`, WER 6.8% FLEURS), English/Russian/Ukrainian (`en-ru-uk.tzf`), hoặc **Song ngữ Việt + Anh** — nhận diện ngôn ngữ tự động bằng `tinylid` (theo từng cửa sổ 25 s khi xử lý file; với ghi âm trực tiếp thì tự chuyển session ở ranh giới câu khi ngôn ngữ nói đổi).
- **Xử lý file có thanh tiến trình, Tạm dừng / Tiếp tục và Huỷ**: tiến trình 0–100% (giải mã 0–15%, nhận dạng cuốn chiếu theo cửa sổ ~25 s cắt ở chỗ im lặng nhất), tạm dừng/huỷ kiểm tra liên tục trong vòng lặp; huỷ giữ lại phần đã nhận dạng.
- **Tự lưu liên tục**: mỗi đoạn văn bản commit xong được ghi ngay xuống `filesDir/transcripts/<id>.txt` (ghi file tạm rồi rename, có thread ghi riêng), tắt app giữa chừng không mất dữ liệu.
- **Xuất file**: `.txt` (văn bản thuần) hoặc `.srt` (phụ đề có timestamp, lấy từ thời gian từng từ/đoạn) qua hộp thoại "Lưu thành" của hệ thống.
- **Lịch sử task cũ**: dialog Lịch sử liệt kê các lần ghi âm và file đã xử lý (kèm ngôn ngữ, thời lượng, đoạn mở đầu); xem lại nội dung, xuất lại .txt/.srt, hoặc xoá.
- Model nằm trong APK assets, lần đầu chạy được giải nén sang `filesDir` (không cần mạng).
- Luồng suy luận được ghim vào nhân CPU "big" theo `cpu_capacity` (theo khuyến cáo của tinyasr.h cho Android).

## Kiến trúc
- `app/src/main/jni/tinyasr_jni.c` — cầu JNI: `Native.load/sessionNew/sessionPush/sessionFinish/fileNew/filePush/fileNext/...`
- `app/src/main/java/com/manhtien/tinyasr/Native.java` — khai báo native
- `app/src/main/java/com/manhtien/tinyasr/MainActivity.java` — UI + AudioRecord + MediaExtractor/MediaCodec + resampler streaming + điều phối task (pause/cancel/progress)
- `app/src/main/java/com/manhtien/tinyasr/TranscriptStore.java` — lưu task dạng text (atomic, thuần Java, test host) + xuất SRT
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
curl -L -O https://raw.githubusercontent.com/dkaraush/tinyasr/main/models/tinylid.bin.gz
for f in *.gz; do gzip -dc "$f" > "${f%.gz}" && rm "$f"; done
# 2) native lib (xem scripts/build_native.sh) → app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so
# 3) ./gradlew assembleDebug
```

## Giấy phép
- TinyASR: **GPL-3.0 kèm app-store exception** (© dkaraush / Telegram). App này dùng nó nên cũng phát hành theo GPL-3.0: mã nguồn mở tại repo này.
- Model thuộc repo `TelegramMessenger/TinyASR` (HuggingFace).
