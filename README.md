# TinyASR Android — STT + dịch hoàn toàn trên điện thoại

Ứng dụng Android ghi âm / chuyển file thành văn bản bằng [TinyASR](https://github.com/dkaraush/tinyasr)
của Telegram, kèm **dịch từng câu bằng Gemma 4 E2B (LiteRT-LM)** ngay trên máy.
Không có quyền INTERNET trong manifest: model, VAD, bộ tách câu và model dịch đều chạy 100% on-device.

## Tính năng
- **Ghi âm trực tiếp** (16 kHz mono float từ `AudioRecord`) → phụ đề thời gian thực, chữ tự ổn định khi hết câu.
- **Chọn file** (m4a, wav, mp3, mp4/webm có audio track…) → giải mã bằng `MediaCodec`, resample về 16 kHz, xuất văn bản có timestamp.
- **Chọn ngôn ngữ, có chế độ song ngữ**: Tiếng Việt (`vi.tzf`, WER 6.8% FLEURS), English/Russian/Ukrainian (`en-ru-uk.tzf`), **Tiếng Trung** (`zh.tzf`, zh-Hans), **Tiếng Nhật** (`ja.tzf`), **Tiếng Hàn** (`ko.tzf`), hoặc **Song ngữ Việt + Anh/Trung/Nhật/Hàn** — nhận diện ngôn ngữ tự động bằng `tinylid` (theo từng cửa sổ 25 s khi xử lý file; với ghi âm trực tiếp thì tự chuyển session ở ranh giới câu khi ngôn ngữ nói đổi).
- **Xử lý file có thanh tiến trình, Tạm dừng / Tiếp tục và Huỷ**: tiến trình 0–100% (giải mã 0–15%, nhận dạng cuốn chiếu theo cửa sổ ~25 s cắt ở chỗ im lặng nhất), tạm dừng/huỷ kiểm tra liên tục trong vòng lặp; huỷ giữ lại phần đã nhận dạng.
- **Tự lưu liên tục**: mỗi đoạn văn bản commit xong được ghi ngay xuống `filesDir/transcripts/<id>.txt` (ghi file tạm rồi rename, có thread ghi riêng), tắt app giữa chừng không mất dữ liệu.
- **Xuất file**: `.txt` (văn bản thuần) hoặc `.srt` (phụ đề có timestamp, lấy từ thời gian từng từ/đoạn) qua hộp thoại "Lưu thành" của hệ thống.
- **Lịch sử task cũ**: dialog Lịch sử liệt kê các lần ghi âm và file đã xử lý (kèm ngôn ngữ, thời lượng, đoạn mở đầu); xem lại nội dung, xuất lại .txt/.srt, hoặc xoá.
- **Chọn cặp song ngữ**: dialog Ngôn ngữ liệt kê 5 ngôn ngữ đơn + 4 cặp song ngữ (Việt–Anh/Trung/Nhật/Hàn).
- **Dịch câu-bằng-câu (v1.4; thêm cặp Trung/Nhật/Hàn ở v1.6)**: chip `Dịch: Tắt/Bật` trên hàng nút, nút `Dịch nhanh` (giữ → nói ≤30 s → nhận bản dịch), `Dịch tiếp các câu còn thiếu`, `Dịch lại các câu lỗi`, đổi/xoá file model. Xem mục [Dịch](#dịch-cần-model-litertlm) bên dưới.
- **Xuất song ngữ**: `.txt` / `.srt` có 2 dòng mỗi cue (gốc + bản dịch) khi bật Dịch.
- Model STT nằm trong APK assets, lần đầu chạy được giải nén sang `filesDir` (không cần mạng). Model dịch `.litertlm` **không** nằm trong APK — chọn file một lần qua SAF, app copy vào `filesDir/models/`.
- Luồng suy luận được ghim vào nhân CPU "big" theo `cpu_capacity` (theo khuyến cáo của tinyasr.h cho Android).

## Dịch (cần model .litertlm)
- Model: `gemma-4-E2B-it.litertlm` — 2.48 GB (2,481,831,936 bytes), Apache 2.0.
  Tải: <https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm>
- Dùng: bật chip `Dịch` → hộp thoại hiện sẵn link tải (bấm **Chép link** / **Mở link**) → tải file về máy → bấm **Chọn file model…** → chọn đúng file `.litertlm` đã tải → app copy vào bộ nhớ riêng (cần trống ≈2.5 GB). Chưa có model thì nhận dạng vẫn chạy bình thường.
- Dịch chạy sau khi câu chốt: `TranslateWorker` (1 thread, app-scope) quét các đoạn `PENDING` → mỗi câu một `Conversation` mới (stateless, temperature 0, max 256 token) → ghi bản dịch vào đúng `seg.id` → UI hiện 2 dòng gốc/dịch. Trạng thái dịch (`PENDING/RUNNING/DONE/FAILED/OFF`) lưu trong chính file transcript nên tắt app vẫn dịch tiếp được.
- Backend: GPU (OpenCL) khi có, tự fallback CPU. LiteRT-LM ghim phiên bản **0.19.1** (bản 0.20.1/0.21.0 biên dịch bằng Java 25 → không dùng được với JDK 21).
- Dịch chạy ở chế độ Song ngữ, hỗ trợ 4 cặp: **Việt ↔ Anh, Việt ↔ Trung (zh-Hans), Việt ↔ Nhật, Việt ↔ Hàn** (cả chiều xuôi và ngược, tự nhận chiều nói bằng `tinylid`). Chọn 1 ngôn ngữ thì nút Dịch bị khoá.

## Kiến trúc
- `app/src/main/jni/tinyasr_jni.c` — cầu JNI: `Native.load/sessionNew/sessionPush/sessionFinish/fileNew/filePush/fileNext/...`
- `app/src/main/java/com/manhtien/tinyasr/Native.java` — khai báo native
- `app/src/main/java/com/manhtien/tinyasr/MainActivity.java` — UI + AudioRecord + MediaExtractor/MediaCodec + resampler streaming + điều phối task (pause/cancel/progress) + chip Dịch / Dịch nhanh
- `app/src/main/java/com/manhtien/tinyasr/TinyApp.java` — Application: sở hữu `TranslateManager` ở app-scope
- `app/src/main/java/com/manhtien/tinyasr/TranslateEngine.java` — bọc LiteRT-LM (`Engine` + `Conversation` mỗi lượt, timeout/cancel, GPU → CPU)
- `app/src/main/java/com/manhtien/tinyasr/TranslateManager.java` — import model `.litertlm` qua SAF, hàng đợi dịch theo doc, settings (enabled, model path)
- `app/src/main/java/com/manhtien/tinyasr/TranscriptStore.java` — lưu task dạng text (atomic, thuần Java, test host), trạng thái dịch + xuất SRT/TXT song ngữ
- `libtinyasr_jni.so` (arm64-v8a) = tinyasr C API (Rust, `--features c-api`) liên kết tĩnh + shim JNI
- `scripts/build_native.sh` — script build đã dùng (cross-compile Rust → aarch64-linux-android bằng NDK 27)

## Build
Cần: **JDK 21** (LiteRT-LM 0.19.1 là class file v65), Android SDK 34, NDK 27.2, Rust + target `aarch64-linux-android`.
```bash
# 1) model (không commit vào repo vì ~230 MB; gz trong assets ~127 MB → APK ~130 MB)
mkdir -p app/src/main/assets/models && cd app/src/main/assets/models
for m in vi en-ru-uk zh ja ko; do
  curl -L -O https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/$m.tzf.gz
done
curl -L -O https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz
curl -L -O https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/tinypar.tpar.gz
curl -L -O https://raw.githubusercontent.com/dkaraush/tinyasr/main/models/tinylid.bin.gz
for f in *.gz; do gzip -dc "$f" > "${f%.gz}" && rm "$f"; done
# 2) native lib: scripts/build_native.sh (trong CT112) → copy /opt/build/out/libtinyasr_jni.so
#    vào app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so — sửa tinyasr_jni.c thì PHẢI build lại,
#    vì run_tests.sh không sync thư mục jniLibs (lib cũ sẽ thiếu symbol → UnsatisfiedLinkError)
# 3) ./gradlew assembleDebug
```

## Giấy phép
- TinyASR: **GPL-3.0 kèm app-store exception** (© dkaraush / Telegram). App này dùng nó nên cũng phát hành theo GPL-3.0: mã nguồn mở tại repo này.
- Model STT thuộc repo `TelegramMessenger/TinyASR` (HuggingFace).
- LiteRT-LM Android SDK (`com.google.ai.edge.litertlm:litertlm-android:0.19.1`, Apache 2.0); model dịch `litert-community/gemma-4-E2B-it-litert-lm` (Apache 2.0).
