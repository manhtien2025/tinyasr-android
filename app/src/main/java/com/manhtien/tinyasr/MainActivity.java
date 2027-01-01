package com.manhtien.tinyasr;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/**
 * TinyASR on-device speech-to-text demo.
 * Everything (VAD, language model pack, recognition) runs on the phone: the app has no INTERNET permission.
 * Two modes: live microphone streaming (tinyasr_session) and whole-file transcription (tinyasr_file).
 */
public class MainActivity extends Activity {

    private static final int REQ_MIC = 1;
    private static final int REQ_FILE = 2;

    // languages offered in the UI: label, tinyasr lang code, model pack asset file
    private static final String[] LANG_LABELS = {"Tiếng Việt", "English"};
    private static final String[] LANG_CODES = {"vi", "en"};
    private static final String[] LANG_MODELS = {"vi.tzf", "en-ru-uk.tzf"};

    private TextView statusView, outView;
    private Button recBtn, fileBtn, langBtn;
    private ScrollView scroller;

    private int langIdx = 0;
    private long model = 0;                      // guarded by modelLock; 0 = not loaded
    private String loadedModel = null;
    private volatile boolean engineReady = false;
    private volatile boolean destroyed = false;  // set in onDestroy: workers free the model on exit
    private final Object modelLock = new Object();

    private volatile boolean recording = false;
    private Thread recThread;

    private final Object txtLock = new Object();
    private final StringBuilder committed = new StringBuilder();
    private String partial = "";
    private boolean hasText = false;
    private boolean pendingNewline = false;

    private final Object workLock = new Object(); // one heavy job (record / file) at a time
    private volatile boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF0B1026);
        getWindow().setNavigationBarColor(0xFF0A1826);

        final int MATCH = FrameLayout.LayoutParams.MATCH_PARENT;
        final int WRAP = FrameLayout.LayoutParams.WRAP_CONTENT;

        FrameLayout root = new FrameLayout(this);
        root.setBackground(GlassUi.backdrop());

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int padH = GlassUi.dp(this, 18);
        col.setPadding(padH, GlassUi.dp(this, 12), padH, GlassUi.dp(this, 10));
        root.addView(col, new FrameLayout.LayoutParams(MATCH, MATCH));

        // ---- header ----
        TextView title = new TextView(this);
        title.setText("TinyASR");
        title.setTextSize(30f);
        title.setTextColor(0xFFFFFFFF);
        title.setTypeface(Typeface.create("sans-serif-black", Typeface.NORMAL));
        title.setLetterSpacing(0.03f);
        col.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Speech to text hoàn toàn trên máy · không cần mạng");
        sub.setTextSize(12.5f);
        sub.setTextColor(0xB3FFFFFF);
        sub.setPadding(0, GlassUi.dp(this, 2), 0, GlassUi.dp(this, 12));
        col.addView(sub);

        // ---- status chip ----
        statusView = new TextView(this);
        statusView.setText("Đang khởi động…");
        statusView.setTextSize(12.5f);
        statusView.setTextColor(0xD9FFFFFF);
        statusView.setBackground(GlassUi.glassCard(this, 18));
        statusView.setPadding(GlassUi.dp(this, 14), GlassUi.dp(this, 9), GlassUi.dp(this, 14), GlassUi.dp(this, 9));
        col.addView(statusView, new LinearLayout.LayoutParams(MATCH, WRAP));

        // ---- record pill ----
        recBtn = new Button(this);
        styleButton(recBtn, 17f);
        recBtn.setEnabled(false);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(MATCH, GlassUi.dp(this, 58));
        rlp.topMargin = GlassUi.dp(this, 14);
        col.addView(recBtn, rlp);
        styleRec(false);

        // ---- file / language row ----
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(MATCH, WRAP);
        lpRow.topMargin = GlassUi.dp(this, 10);

        fileBtn = new Button(this);
        styleButton(fileBtn, 14f);
        fileBtn.setText("Chọn file");
        fileBtn.setBackground(GlassUi.glassPill(this, false));
        fileBtn.setEnabled(false);
        row.addView(fileBtn, new LinearLayout.LayoutParams(0, GlassUi.dp(this, 50), 1f));

        langBtn = new Button(this);
        styleButton(langBtn, 14f);
        langBtn.setText("Ngôn ngữ · " + LANG_LABELS[langIdx]);
        langBtn.setBackground(GlassUi.glassPill(this, false));
        LinearLayout.LayoutParams lpl = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 50), 1.3f);
        lpl.leftMargin = GlassUi.dp(this, 10);
        row.addView(langBtn, lpl);
        col.addView(row, lpRow);

        // ---- transcript glass card ----
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.glassCard(this, 26));
        int cp = GlassUi.dp(this, 16);
        card.setPadding(cp, cp, cp, cp);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(MATCH, 0, 1f);
        clp.topMargin = GlassUi.dp(this, 12);
        col.addView(card, clp);

        scroller = new ScrollView(this);
        scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroller.setVerticalScrollBarEnabled(false);
        outView = new TextView(this);
        outView.setTextSize(19f);
        outView.setTextColor(0xF2FFFFFF);
        outView.setTextIsSelectable(true);
        outView.setGravity(Gravity.START);
        outView.setLineSpacing(GlassUi.dp(this, 3), 1f);
        outView.setText("Văn bản sẽ hiện ở đây.");
        scroller.addView(outView);
        card.addView(scroller, new LinearLayout.LayoutParams(MATCH, MATCH));

        // ---- clear pill ----
        Button clearBtn = new Button(this);
        styleButton(clearBtn, 13f);
        clearBtn.setText("Xoá văn bản");
        clearBtn.setBackground(GlassUi.glassPill(this, false));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(GlassUi.dp(this, 136), GlassUi.dp(this, 42));
        blp.gravity = Gravity.CENTER_HORIZONTAL;
        blp.topMargin = GlassUi.dp(this, 12);
        blp.bottomMargin = GlassUi.dp(this, 4);
        col.addView(clearBtn, blp);

        setContentView(root);

        recBtn.setOnClickListener(v -> toggleRecord());
        fileBtn.setOnClickListener(v -> pickFile());
        langBtn.setOnClickListener(v -> switchLanguage());
        clearBtn.setOnClickListener(v -> {
            if (busy) return;
            synchronized (txtLock) { committed.setLength(0); partial = ""; hasText = false; pendingNewline = false; }
            render("", true);
        });

        new Thread(this::initEngine, "tinyasr-init").start();
    }

    /** Flat, non-uppercase buttons with translucent padding (we supply the backgrounds). */
    private void styleButton(Button b, float sizeSp) {
        b.setAllCaps(false);
        b.setTextSize(sizeSp);
        b.setTextColor(0xFFFFFFFF);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setLetterSpacing(0.01f);
        b.setStateListAnimator(null);
        b.setMinHeight(0);
        b.setMinWidth(0);
        b.setPadding(GlassUi.dp(this, 8), 0, GlassUi.dp(this, 8), 0);
        b.setIncludeFontPadding(false);
    }

    /** Swap the record button between idle (blue-violet) and recording (pink-orange) states. */
    private void styleRec(boolean recording) {
        recBtn.setBackground(recording
                ? GlassUi.accentPill(this, 0xFFFF5C7A, 0xFFFF9A5C)
                : GlassUi.accentPill(this, 0xFF4E8CFF, 0xFF7B61FF));
        recBtn.setText(recording ? "■  Dừng" : "●  Ghi âm");
        recBtn.setTextColor(0xFFFFFFFF);
    }

    // ---------- engine / assets ----------

    private void ui(Runnable r) { runOnUiThread(r); }

    private void status(String s) { ui(() -> statusView.setText(s)); }

    private void initEngine() {
        try {
            long t0 = System.currentTimeMillis();
            ensureModelsFor(langIdx);
            engineReady = true;
            int ver = Native.version();
            ui(() -> {
                recBtn.setEnabled(true);
                fileBtn.setEnabled(true);
                statusView.setText(String.format(Locale.US, "Sẵn sàng (tinyasr API v%d, %s). Model nạp trong %d.%ds.",
                        ver, LANG_LABELS[langIdx], (System.currentTimeMillis() - t0) / 1000, (System.currentTimeMillis() - t0) % 1000 / 100));
            });
        } catch (Throwable t) {
            status("Lỗi khởi động: " + t);
        }
    }

    /** Extract gzip assets to filesDir (once) and load the chosen language pack.
     *  Loads the new pack FIRST and only then swaps and frees the old one, so a failed
     *  switch leaves the previous (working) model in place instead of model == 0. */
    private void ensureModelsFor(int idx) throws IOException {
        File vad = ensureExtracted("silero_vad.onnx", "silero_vad.onnx");
        File para = ensureExtracted("tinypar.tpar", "tinypar.tpar");
        File asr = ensureExtracted(LANG_MODELS[idx], LANG_MODELS[idx]);
        status("Đang nạp model " + LANG_LABELS[idx] + "…");
        long fresh = Native.load(asr.getAbsolutePath(), vad.getAbsolutePath(), para.getAbsolutePath());
        if (fresh == 0) throw new IOException("tinyasr_load_file thất bại: " + LANG_MODELS[idx]);
        long old;
        synchronized (modelLock) {
            old = model;
            model = fresh;
            loadedModel = LANG_MODELS[idx];
        }
        if (old != 0) Native.freeModel(old);
    }

    /** Called from a worker's finally block: if the Activity is gone, free the model now that no job runs. */
    private void releaseModelIfDestroyed() {
        if (!destroyed) return;
        synchronized (modelLock) {
            if (model != 0) { Native.freeModel(model); model = 0; loadedModel = null; }
        }
    }

    private long currentModel() {
        synchronized (modelLock) { return model; }
    }

    private File ensureExtracted(String assetName, String outName) throws IOException {
        File out = new File(getFilesDir(), outName);
        if (out.exists() && out.length() > 1024) return out;
        status("Đang trích xuất " + outName + "…");
        File tmp = new File(getFilesDir(), outName + ".tmp");
        try (InputStream raw = new BufferedInputStream(getAssets().open("models/" + assetName), 1 << 16)) {
            // aapt may have gunzipped the asset for us; sniff the magic and only unwrap when it is still gzip
            raw.mark(2);
            int b0 = raw.read(), b1 = raw.read();
            raw.reset();
            try (InputStream in = (b0 == 0x1f && b1 == 0x8b) ? new GZIPInputStream(raw) : raw;
                 OutputStream os = new FileOutputStream(tmp)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
        }
        if (!tmp.renameTo(out)) throw new IOException("rename failed: " + outName);
        return out;
    }

    private void switchLanguage() {
        if (!engineReady || busy) return;
        busy = true;
        final int next = (langIdx + 1) % LANG_CODES.length;
        status("Chuyển ngôn ngữ…");
        new Thread(() -> {
            try {
                ensureModelsFor(next);
                langIdx = next;
                ui(() -> { langBtn.setText("Ngôn ngữ · " + LANG_LABELS[next]); });
                status("Sẵn sàng (" + LANG_LABELS[next] + ").");
            } catch (Throwable t) {
                status("Lỗi đổi ngôn ngữ: " + t);
            } finally {
                busy = false;
                releaseModelIfDestroyed();
            }
        }).start();
    }

    // ---------- live recording ----------

    private void toggleRecord() {
        if (!engineReady) return;
        if (recording) {
            recording = false;
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        startRecording();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) startRecording();
            else status("Chưa có quyền micro.");
        }
    }

    private void startRecording() {
        if (busy) return;
        busy = true;
        recording = true;
        styleRec(true);
        status("Đang ghi âm…");
        final int myIdx = langIdx;
        recThread = new Thread(() -> {
            long sess = 0;
            AudioRecord ar = null;
            try {
                final int sr = 16000;
                int min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT);
                int bufBytes = Math.max(min * 2, sr * 4); // >= 1 s of float mono
                ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT, bufBytes);
                if (ar.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("AudioRecord init failed");
                sess = Native.sessionNew(currentModel(), LANG_CODES[myIdx]);
                ar.startRecording();
                float[] buf = new float[1600]; // 100 ms
                while (recording) {
                    int n = ar.read(buf, 0, buf.length, AudioRecord.READ_BLOCKING);
                    if (n > 0) {
                        byte[] ev = Native.sessionPush(sess, buf, n);
                        if (ev != null) onEvents(ev, true);
                    }
                }
                byte[] ev = Native.sessionFinish(sess);
                if (ev != null) onEvents(ev, false);
            } catch (Throwable t) {
                status("Lỗi ghi âm: " + t);
            } finally {
                if (sess != 0) Native.sessionFree(sess);
                if (ar != null) { try { ar.stop(); } catch (Exception ignored) {} ar.release(); }
                recording = false;
                busy = false;
                ui(() -> styleRec(false));
                status("Đã dừng. Bấm ● Ghi âm để tiếp tục (văn bản nối tiếp).");
                releaseModelIfDestroyed();
            }
        }, "tinyasr-record");
        recThread.start();
    }

    // ---------- file transcription ----------

    private void pickFile() {
        if (!engineReady || busy) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*"});
        startActivityForResult(i, REQ_FILE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            transcribeUri(data.getData());
        }
    }

    private void transcribeUri(Uri uri) {
        if (busy) return;
        busy = true;
        final int myIdx = langIdx;
        status("Đang đọc file…");
        new Thread(() -> {
            long fh = 0;
            MediaExtractor ex = new MediaExtractor();
            String err = null;
            try {
                ex.setDataSource(this, uri, null);
                int track = -1;
                MediaFormat fmt = null;
                for (int t = 0; t < ex.getTrackCount(); t++) {
                    MediaFormat f = ex.getTrackFormat(t);
                    String mime = f.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("audio/")) { track = t; fmt = f; break; }
                }
                if (track < 0) throw new IOException("Không có track âm thanh trong file.");
                ex.selectTrack(track);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                fh = Native.fileNew(currentModel(), LANG_CODES[myIdx]);

                final long handle = fh;
                if ("audio/raw".equals(mime)) {
                    int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    int ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    int enc = fmt.containsKey(MediaFormat.KEY_PCM_ENCODING) ? fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) : 2;
                    Resampler rs = new Resampler(rate, ch);
                    ByteBuffer bb = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
                    while (true) {
                        bb.clear();
                        int sz = ex.readSampleData(bb, 0);
                        if (sz <= 0) break;
                        bb.position(0).limit(sz);
                        float[] pcm = enc == 4 ? rs.processFloat(bb, sz / 4) : rs.processPcm16(bb, sz / 2);
                        feedFile(handle, pcm);
                        ex.advance();
                    }
                } else {
                    decodeWithCodec(ex, fmt, mime, handle);
                }
                Native.fileFinish(handle);
                drainFile(handle);
                status("Xong file.");
            } catch (Throwable t) {
                err = String.valueOf(t);
            } finally {
                if (fh != 0) Native.fileFree(fh);
                ex.release();
                busy = false;
                if (err != null) status("Lỗi file: " + err);
                releaseModelIfDestroyed();
            }
        }, "tinyasr-file").start();
    }

    private void decodeWithCodec(MediaExtractor ex, MediaFormat fmt, String mime, long handle) throws IOException {
        MediaCodec dec = null;
        MediaFormat outFmt = fmt;
        Resampler rs = new Resampler(fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
        boolean sawInputEos = false, sawOutputEos = false;
        int idle = 0;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();
            while (!sawOutputEos) {
                if (!sawInputEos) {
                    int inIdx = dec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = dec.getInputBuffer(inIdx);
                        int sz = inBuf == null ? -1 : ex.readSampleData(inBuf, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            sawInputEos = true;
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sz, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int outIdx = dec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outFmt = dec.getOutputFormat();
                    rs = new Resampler(outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                            outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                    idle = 0;
                } else if (outIdx >= 0) {
                    idle = 0;
                    ByteBuffer ob = dec.getOutputBuffer(outIdx);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset).limit(info.offset + info.size);
                        int enc = outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                                ? outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING) : 2;
                        float[] pcm = enc == 4 ? rs.processFloat(ob, info.size / 4) : rs.processPcm16(ob, info.size / 2);
                        feedFile(handle, pcm);
                    }
                    dec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutputEos = true;
                } else {
                    if (++idle > 400 && sawInputEos) break; // ~4 s with no output: bail out
                }
            }
        } finally {
            if (dec != null) {
                try { dec.stop(); } catch (Exception ignored) {}
                dec.release();
            }
        }
    }

    private long lastStatusAt = 0;

    private void feedFile(long handle, float[] pcm) {
        if (pcm == null || pcm.length == 0) return;
        int off = 0;
        while (off < pcm.length) {
            int n = Math.min(4096, pcm.length - off);
            float[] chunk = pcm;
            if (off != 0 || n != pcm.length) {
                chunk = new float[n];
                System.arraycopy(pcm, off, chunk, 0, n);
            }
            Native.filePush(handle, chunk, n);
            drainFile(handle);
            off += n;
            long now = System.currentTimeMillis();
            if (now - lastStatusAt >= 100) { // ~10 Hz is plenty for a progress label
                lastStatusAt = now;
                float prog = Native.fileProgress(handle);
                float pos = Native.filePosition(handle);
                status(String.format(Locale.US, "Đang xử lý file… %d%% · %.1fs", Math.round(prog * 100), pos));
            }
        }
    }

    private void drainFile(long handle) {
        while (true) {
            byte[] ev = Native.fileNext(handle);
            if (ev == null) break;
            String s = new String(ev, StandardCharsets.UTF_8);
            try {
                JSONArray arr = new JSONArray(s);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String text = o.optString("text", "");
                    if (!text.isEmpty()) appendPiece(text);
                }
            } catch (Exception ignored) {}
        }
    }

    // ---------- events / transcript ----------

    private void onEvents(byte[] ev, boolean live) {
        String s = new String(ev, StandardCharsets.UTF_8);
        try {
            JSONArray arr = new JSONArray(s);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String type = o.optString("type");
                if ("commit".equals(type)) {
                    commitWords(o.optJSONArray("words"), false);
                } else if ("replace".equals(type)) {
                    commitWords(o.optJSONArray("words"), true);
                } else if ("partial".equals(type)) {
                    String p = wordsToText(o.optJSONArray("open")) + " " + wordsToText(o.optJSONArray("tail"));
                    synchronized (txtLock) { partial = p.trim(); }
                } else if ("eou".equals(type)) {
                    // end of utterance: break the line after this utterance's words are committed
                    if (o.optDouble("p", 0) > 0.5) synchronized (txtLock) { pendingNewline = true; }
                }
            }
        } catch (Exception e) {
            // ignore malformed event blocks
        }
        render(live ? "▍" : "", false);
    }

    private static String wordsToText(JSONArray words) {
        if (words == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.length(); i++) {
            Object w = words.opt(i);
            String t = null;
            if (w instanceof JSONObject) t = ((JSONObject) w).optString("text", "");
            else if (w != null) t = w.toString();
            if (t == null || t.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(t);
        }
        return sb.toString();
    }

    private void commitWords(JSONArray words, boolean replaceAll) {
        String t = wordsToText(words);
        if (t.isEmpty() && !replaceAll) return;
        synchronized (txtLock) {
            if (replaceAll) committed.setLength(0);
            if (t.startsWith("\n") || t.equals("\n")) {
                if (committed.length() > 0 && committed.charAt(committed.length() - 1) != '\n') committed.append('\n');
                t = t.substring(1).trim();
            }
            if (!t.isEmpty()) {
                if (pendingNewline && committed.length() > 0) {
                    committed.append('\n');
                }
                pendingNewline = false;
                if (committed.length() > 0) {
                    char last = committed.charAt(committed.length() - 1);
                    if (last != '\n' && last != ' ') committed.append(' ');
                }
                committed.append(t);
            }
            partial = "";
            hasText = committed.length() > 0;
        }
        render("", false);
    }

    private void appendPiece(String text) {
        if (text == null || text.isEmpty()) return;
        synchronized (txtLock) {
            if (text.equals("\n")) {
                if (committed.length() > 0 && committed.charAt(committed.length() - 1) != '\n') committed.append('\n');
                hasText = true;
            } else {
                if (committed.length() > 0) {
                    char last = committed.charAt(committed.length() - 1);
                    if (last != '\n' && last != ' ') committed.append(' ');
                }
                committed.append(text.trim());
                hasText = true;
            }
        }
        render("", false);
    }

    private void render(String cursor, boolean force) {
        String display;
        synchronized (txtLock) {
            StringBuilder sb = new StringBuilder(committed);
            if (!partial.isEmpty()) {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append(' ');
                sb.append(partial);
            }
            if (cursor != null && cursor.length() > 0 && (sb.length() > 0 || recording)) sb.append(cursor);
            display = sb.toString();
            if (display.isEmpty()) display = "Văn bản sẽ hiện ở đây.";
        }
        final String show = cleanSpaces(display);
        ui(() -> {
            if (outView != null) {
                outView.setText(show);
                if (scroller != null) scroller.post(() -> scroller.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    private static String cleanSpaces(String s) {
        // collapse "word ," → "word," etc. (tinyasr emits punctuation attached to words already; this is a safety net)
        return s.replaceAll(" ([,.!?;:…])", "$1").replaceAll(" {2,}", " ");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        destroyed = true;
        recording = false;
        // If a record/file/language worker is still running it holds the model; that worker frees it
        // from its own finally block (releaseModelIfDestroyed) once it has released its handles.
        if (!busy) releaseModelIfDestroyed();
    }
}
