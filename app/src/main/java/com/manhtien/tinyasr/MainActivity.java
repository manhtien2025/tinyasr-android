package com.manhtien.tinyasr;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Typeface;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;

/**
 * TinyASR on-device speech-to-text demo.
 * Everything (VAD, language model pack, recognition, language ID) runs on the phone: no INTERNET permission.
 * Modes: live microphone streaming (tinyasr_session) and whole-file transcription (tinyasr_file).
 * Transcripts are persisted continuously (TranscriptStore) and can be exported as .txt or .srt.
 */
public class MainActivity extends Activity {

    private static final int REQ_MIC = 1;
    private static final int REQ_FILE = 2;
    private static final int REQ_TXT = 3;
    private static final int REQ_SRT = 4;
    private static final int REQ_MODEL = 5;

    // languages offered in the UI: label, tinyasr lang code, model pack asset file
    private static final String[] LANG_LABELS = {"Tiếng Việt", "English", "Tiếng Trung", "Tiếng Nhật", "Tiếng Hàn"};
    private static final String[] LANG_CODES = {"vi", "en", "zh-Hans", "ja", "ko"};
    private static final String[] LANG_SHORT = {"Việt", "Anh", "Trung", "Nhật", "Hàn"};
    private static final String[] PAIR_LABELS = {
            "Song ngữ Việt–Anh", "Song ngữ Việt–Trung", "Song ngữ Việt–Nhật", "Song ngữ Việt–Hàn"};
    private static final String[] LANG_MODELS = {"vi.tzf", "en-ru-uk.tzf", "zh.tzf", "ja.tzf", "ko.tzf"};

    // ---------- UI ----------
    private TextView statusView, outView;
    private Button recBtn, fileBtn, langBtn, histBtn, saveTxtBtn, saveSrtBtn, clearBtn;
    private Button pauseBtn, cancelBtn;
    private ProgressBar progBar;
    private LinearLayout jobPanel;
    private ScrollView scroller;

    // ---------- engine state ----------
    private final boolean[] langSel = {true, false, false, false, false}; // checked = usable as a source
    private int[] selIdx = {0};                            // active selection
    private final long[] models = new long[LANG_LABELS.length]; // ASR model handle per language (0 = not loaded)
    private final Object modelLock = new Object();
    private volatile boolean engineReady = false;
    private volatile boolean destroyed = false;
    private long lid = 0;                                  // tinylid handle (bilingual only)
    private File vadFile, paraFile, lidFile;

    // ---------- jobs ----------
    private final Object workLock = new Object();
    private volatile boolean busy = false;
    private volatile boolean paused = false;
    private volatile boolean cancelled = false;
    private volatile boolean recording = false;
    private int activeLang = 0;                            // recording: language of the running session
    private volatile int fileLang = 0;                     // file job: language of the current window
    private int sessSegMark = 0, sessCharMark = 0;         // transcript marks at the start of the running live session
    private volatile int pendingLang = -1;                 // recording: switch requested by tinylid at next boundary

    // ---------- transcript state ----------
    private TranscriptStore store;
    private TranslateManager tm;
    private Button trBtn, quickBtn;                        // translation chip + quick translate
    private TranscriptStore.Doc doc;                       // current document (live or file job)
    private final Object txtLock = new Object();
    private final StringBuilder committed = new StringBuilder();
    private String partial = "";
    private boolean pendingNewline = false;
    private double liveBase = 0;                           // doc timeline offset of the running live session
    private long livePushed = 0;                           // samples pushed in the current live session
    private int sessionSessionLang = 0;
    private final ExecutorService lidExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tinyasr-lid");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean lidBusy = false;

    private String exportBody = null;

    // quick translate: short push-to-talk translation
    private volatile boolean quickRec = false;
    private volatile boolean quickBusy = false;
    private volatile boolean pendingQuickPerm = false;
    private long lastAutoRender = 0;
    private AudioRecord quickRecord;
    private volatile Thread quickThread;
    private final List<byte[]> quickChunks = new ArrayList<>();
    private TranslateManager.Listener tmListener;
    private String partialTrSeg = null, partialTr = null;   // streaming translation shown live

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF0B1026);
        getWindow().setNavigationBarColor(0xFF0A1826);

        TinyApp app = (TinyApp) getApplication();
        store = app.store;
        tm = app.tm;
        tmListener = new TranslateManager.Listener() {
            @Override public void onEngineChanged() {
                refreshTrUi();
                autoQueueCurrent();
                if (TranslateManager.ST_READY.equals(tm.state()) && tm.enabled()) autoRetryFailed();
                if (TranslateManager.ST_ERROR.equals(tm.state()))
                    status("Lỗi nạp model dịch — bấm chip Dịch để xem chi tiết.");
            }
            @Override public void onDocChanged(TranscriptStore.Doc d) {
                if (d == doc) { partialTrSeg = null; partialTr = null; render("", true); }
                refreshTrUi();
            }
            @Override public void onPartial(TranscriptStore.Doc d, String firstSegId, String soFar) {
                if (d == doc) { partialTrSeg = firstSegId; partialTr = soFar; render("", true); }
            }
        };
        tm.setListener(tmListener);
        if (tm.enabled() && tm.hasModel()) tm.ensureLoaded();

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

        // ---- job panel (file transcription): progress + pause + cancel ----
        jobPanel = new LinearLayout(this);
        jobPanel.setOrientation(LinearLayout.VERTICAL);
        jobPanel.setVisibility(View.GONE);
        LinearLayout.LayoutParams jlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        jlp.topMargin = GlassUi.dp(this, 8);
        col.addView(jobPanel, jlp);

        progBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progBar.setMax(1000);
        progBar.setProgressTintList(ColorStateList.valueOf(0xFF7B61FF));
        progBar.setProgressBackgroundTintList(ColorStateList.valueOf(0x33FFFFFF));
        jobPanel.addView(progBar, new LinearLayout.LayoutParams(MATCH, GlassUi.dp(this, 10)));

        LinearLayout jobRow = new LinearLayout(this);
        jobRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams jrlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        jrlp.topMargin = GlassUi.dp(this, 6);
        jobPanel.addView(jobRow, jrlp);

        pauseBtn = new Button(this);
        styleButton(pauseBtn, 13f);
        pauseBtn.setText("⏸  Tạm dừng");
        pauseBtn.setBackground(GlassUi.glassPill(this, false));
        jobRow.addView(pauseBtn, new LinearLayout.LayoutParams(0, GlassUi.dp(this, 42), 1f));

        cancelBtn = new Button(this);
        styleButton(cancelBtn, 13f);
        cancelBtn.setText("✕  Huỷ");
        cancelBtn.setBackground(GlassUi.glassPill(this, false));
        LinearLayout.LayoutParams clp2 = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 42), 1f);
        clp2.leftMargin = GlassUi.dp(this, 8);
        jobRow.addView(cancelBtn, clp2);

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
        langBtn.setText(langButtonText());
        langBtn.setBackground(GlassUi.glassPill(this, false));
        LinearLayout.LayoutParams lpl = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 50), 1.3f);
        lpl.leftMargin = GlassUi.dp(this, 10);
        row.addView(langBtn, lpl);
        col.addView(row, lpRow);

        // ---- translation row: chip + quick translate ----
        LinearLayout trow = new LinearLayout(this);
        trow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        trlp.topMargin = GlassUi.dp(this, 10);

        trBtn = new Button(this);
        styleButton(trBtn, 13f);
        trBtn.setText("Dịch: Tắt");
        trBtn.setBackground(GlassUi.glassPill(this, false));
        trow.addView(trBtn, new LinearLayout.LayoutParams(0, GlassUi.dp(this, 46), 1.4f));

        quickBtn = new Button(this);
        styleButton(quickBtn, 13f);
        quickBtn.setText("Dịch nhanh");
        quickBtn.setBackground(GlassUi.glassPill(this, false));
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 46), 1f);
        qlp.leftMargin = GlassUi.dp(this, 10);
        trow.addView(quickBtn, qlp);
        col.addView(trow, trlp);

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

        // ---- bottom action row: history / export txt / export srt / clear ----
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        r2lp.topMargin = GlassUi.dp(this, 12);
        col.addView(row2, r2lp);

        histBtn = smallPill("Lịch sử");
        saveTxtBtn = smallPill("Xuất .txt");
        saveSrtBtn = smallPill("Xuất .srt");
        clearBtn = smallPill("Xoá");
        row2.addView(histBtn, pillLp(0));
        row2.addView(saveTxtBtn, pillLp(1));
        row2.addView(saveSrtBtn, pillLp(2));
        row2.addView(clearBtn, pillLp(3));

        setContentView(root);

        recBtn.setOnClickListener(v -> toggleRecord());
        fileBtn.setOnClickListener(v -> pickFile());
        langBtn.setOnClickListener(v -> showLangDialog());
        trBtn.setOnClickListener(v -> onTrChipClick());
        quickBtn.setOnClickListener(v -> toggleQuickTranslate());
        histBtn.setOnClickListener(v -> showHistory());
        saveTxtBtn.setOnClickListener(v -> exportDoc(doc, false));
        saveSrtBtn.setOnClickListener(v -> exportDoc(doc, true));
        pauseBtn.setOnClickListener(v -> togglePause());
        cancelBtn.setOnClickListener(v -> {
            cancelled = true;
            paused = false;
            status("Đang huỷ…");
        });
        clearBtn.setOnClickListener(v -> {
            if (busy) return;
            if (doc != null) { tm.abortDoc(doc); store.save(doc); }
            store.flush();
            doc = null;
            synchronized (txtLock) {
                committed.setLength(0);
                partial = "";
                pendingNewline = false;
                liveBase = 0;
                livePushed = 0;
            }
            render("", true);
            status("Đã xoá khung soạn. Task cũ vẫn ở Lịch sử.");
        });

        new Thread(this::initEngine, "tinyasr-init").start();
    }

    private Button smallPill(String label) {
        Button b = new Button(this);
        styleButton(b, 12.5f);
        b.setText(label);
        b.setBackground(GlassUi.glassPill(this, false));
        return b;
    }

    private LinearLayout.LayoutParams pillLp(int i) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 42), i == 0 ? 1.15f : 1f);
        if (i > 0) lp.leftMargin = GlassUi.dp(this, 6);
        return lp;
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
        b.setPadding(GlassUi.dp(this, 4), 0, GlassUi.dp(this, 4), 0);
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

    private String langButtonText() {
        int[] sel = selFromChecked();
        if (sel.length >= 2) return "Ngôn ngữ · " + LANG_SHORT[sel[0]] + "–" + LANG_SHORT[sel[1]];
        if (sel.length == 1) return "Ngôn ngữ · " + LANG_LABELS[sel[0]];
        return "Ngôn ngữ · Tiếng Việt";
    }

    private String langsLabel() {
        if (selIdx.length >= 2) return "Song ngữ " + LANG_SHORT[selIdx[0]] + "–" + LANG_SHORT[selIdx[1]];
        return LANG_LABELS[selIdx[0]];
    }

    /** The other half of the current bilingual pair for language idx (vi ↔ one of en/zh/ja/ko). */
    private String otherOf(int langIdx) {
        int[] sel = selIdx;
        if (sel != null) for (int i : sel) if (i != langIdx) return LANG_CODES[i];
        return "en";
    }

    /** Index in LANG_CODES for a language code ("" or unknown → -1). */
    private int langIndex(String code) {
        if (code == null || code.isEmpty()) return -1;
        for (int i = 0; i < LANG_CODES.length; i++) if (LANG_CODES[i].equalsIgnoreCase(code)) return i;
        if ("zh".equalsIgnoreCase(code)) return 2;
        return -1;
    }

    /** Target code for a seg written in src (the partner of the current pair). */
    private String dstForCode(String src) {
        int i = langIndex(src);
        return i < 0 ? "vi" : otherOf(i);
    }

    private void initEngine() {
        try {
            long t0 = System.currentTimeMillis();
            extractCommon();
            ensureModel(0);
            engineReady = true;
            int ver = Native.version();
            ui(() -> {
                recBtn.setEnabled(true);
                fileBtn.setEnabled(true);
                statusView.setText(String.format(Locale.US, "Sẵn sàng (tinyasr API v%d · %s). Nạp model %d.%ds.",
                        ver, LANG_LABELS[0], (System.currentTimeMillis() - t0) / 1000, (System.currentTimeMillis() - t0) % 1000 / 100));
            });
        } catch (Throwable t) {
            status("Lỗi khởi động: " + t);
        }
    }

    private void extractCommon() throws IOException {
        vadFile = ensureExtracted("silero_vad.onnx", "silero_vad.onnx");
        paraFile = ensureExtracted("tinypar.tpar", "tinypar.tpar");
    }

    /** Extract gzip assets to filesDir (once) and load one language pack into models[idx]. */
    private void ensureModel(int idx) throws IOException {
        synchronized (modelLock) {
            if (models[idx] != 0) return;
            extractCommon();
            File asr = ensureExtracted(LANG_MODELS[idx], LANG_MODELS[idx]);
            status("Đang nạp model " + LANG_LABELS[idx] + "…");
            long m = Native.load(asr.getAbsolutePath(), vadFile.getAbsolutePath(), paraFile.getAbsolutePath());
            if (m == 0) throw new IOException("tinyasr_load_file thất bại: " + LANG_MODELS[idx]);
            models[idx] = m;
        }
    }

    /** Load tinylid + silero VAD for bilingual auto-detection (models[idx] must stay alive meanwhile). */
    private void ensureLid() throws IOException {
        synchronized (modelLock) {
            if (lid != 0) return;
            extractCommon();
            lidFile = ensureExtracted("tinylid.bin", "tinylid.bin");
            status("Đang nạp bộ nhận diện ngôn ngữ…");
            long l = Native.lidLoad(lidFile.getAbsolutePath(), vadFile.getAbsolutePath(), 2);
            if (l == 0) throw new IOException("tinylid_load thất bại");
            lid = l;
        }
    }

    /** Get (or load) the model for language idx. Worker threads only. */
    private long modelFor(int idx) throws IOException {
        ensureModel(idx);
        synchronized (modelLock) { return models[idx]; }
    }

    /** Called from a worker's finally block: if the Activity is gone, free everything now. */
    private void releaseModelIfDestroyed() {
        if (!destroyed) return;
        synchronized (modelLock) {
            for (int i = 0; i < models.length; i++) {
                if (models[i] != 0) { Native.freeModel(models[i]); models[i] = 0; }
            }
            if (lid != 0) { Native.lidFree(lid); lid = 0; }
        }
    }

    private void freeLid() {
        synchronized (modelLock) {
            if (lid != 0) { Native.lidFree(lid); lid = 0; }
        }
    }

    private File ensureExtracted(String assetName, String outName) throws IOException {
        File out = new File(getFilesDir(), outName);
        if (out.exists() && out.length() > 1024) return out;
        status("Đang trích xuất " + outName + "…");
        File tmp = new File(getFilesDir(), outName + ".tmp");
        String asset = "models/" + assetName;
        try {
            getAssets().open(asset).close(); // probe plain name
        } catch (IOException missing) {
            asset = asset + ".gz"; // assets may ship gzip-compressed
        }
        try (InputStream raw = new BufferedInputStream(getAssets().open(asset), 1 << 16)) {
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

    // ---------- language selection (single or bilingual) ----------

    private void showLangDialog() {
        if (busy) return;
        final String[] items = new String[LANG_LABELS.length + PAIR_LABELS.length];
        System.arraycopy(LANG_LABELS, 0, items, 0, LANG_LABELS.length);
        System.arraycopy(PAIR_LABELS, 0, items, LANG_LABELS.length, PAIR_LABELS.length);
        int cur = selIdx.length >= 2 ? LANG_LABELS.length + (selIdx[1] - 1) : selIdx[0];
        final int[] pick = {cur};
        new AlertDialog.Builder(this)
                .setTitle("Ngôn ngữ / cặp song ngữ")
                .setSingleChoiceItems(items, cur, (d, which) -> pick[0] = which)
                .setPositiveButton("Áp dụng", (d, w) -> {
                    boolean[] b = new boolean[LANG_LABELS.length];
                    if (pick[0] < LANG_LABELS.length) {
                        b[pick[0]] = true;
                    } else {
                        b[0] = true;
                        b[pick[0] - LANG_LABELS.length + 1] = true;
                    }
                    applyLangs(b);
                })
                .setNegativeButton("Huỷ", null)
                .show();
    }

    private void applyLangs(boolean[] checked) {
        int n = 0;
        for (boolean b : checked) if (b) n++;
        if (n == 0) {
            status("Phải chọn ít nhất một ngôn ngữ.");
            return;
        }
        if (n > 1 && !(n == 2 && checked[0])) {
            status("Chỉ chọn 1 ngôn ngữ, hoặc một cặp song ngữ Việt + Anh/Trung/Nhật/Hàn.");
            return;
        }
        boolean same = true;
        for (int i = 0; i < langSel.length; i++) if (checked[i] != langSel[i]) same = false;
        if (same) return;
        System.arraycopy(checked, 0, langSel, 0, langSel.length);
        final int[] want = selFromChecked();
        // Keep the active engine selection in lock-step with the button: bilingual()/Dịch reads selIdx.
        selIdx = want;
        ui(() -> { langBtn.setText(langButtonText()); refreshTrUi(); });
        if (busy) { status("Đã chọn " + langsLabel() + " — áp dụng từ việc kế tiếp."); return; }
        if (!engineReady) { status("Đã chọn " + langsLabel() + " — model sẽ nạp khi bắt đầu."); return; }
        busy = true;
        status("Đang chuẩn bị ngôn ngữ…");
        new Thread(() -> {
            try {
                for (int idx : want) ensureModel(idx);
                if (want.length >= 2) ensureLid(); else freeLid();
                synchronized (modelLock) {
                    for (int i = 0; i < models.length; i++) {
                        boolean keep = false;
                        for (int w : want) if (w == i) keep = true;
                        if (models[i] != 0 && !keep) {
                            Native.freeModel(models[i]);
                            models[i] = 0;
                        }
                    }
                }
                status("Sẵn sàng · " + langsLabel() + ".");
                if (want.length < 2 && tm.enabled()) {
                    tm.setEnabled(false);
                    ui(() -> {
                        refreshTrUi();
                        status("Đã tắt dịch: chỉ dịch được ở chế độ song ngữ.");
                    });
                } else {
                    ui(this::refreshTrUi);
                }
            } catch (Throwable t) {
                status("Lỗi đổi ngôn ngữ: " + t);
            } finally {
                busy = false;
                releaseModelIfDestroyed();
            }
        }, "tinyasr-lang").start();
    }

    private int[] selFromChecked() {
        int n = 0;
        for (boolean b : langSel) if (b) n++;
        int[] out = new int[Math.max(n, 1)];
        int k = 0;
        for (int i = 0; i < langSel.length; i++) if (langSel[i]) out[k++] = i;
        if (k == 0) out[0] = 0;
        return out;
    }

    // ---------- live recording ----------

    private void toggleRecord() {
        if (!engineReady) return;
        if (recording) {
            recording = false;
            return;
        }
        if (busy) return;
        if (quickRec || quickBusy) { status("Đang Dịch nhanh — chờ xong đã."); return; }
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
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (pendingQuickPerm) { pendingQuickPerm = false; toggleQuickTranslate(); }
                else startRecording();
            } else {
                pendingQuickPerm = false;
                status("Chưa có quyền micro.");
            }
        }
    }

    private void startRecording() {
        if (busy) return;
        busy = true;
        recording = true;
        styleRec(true);
        final int[] sel = selIdx.clone();
        final boolean bilingual = sel.length >= 2;
        status("Đang ghi âm…");

        new Thread(() -> {
            long sess = 0;
            AudioRecord ar = null;
            try {
                if (bilingual) ensureLid();
                synchronized (txtLock) {
                    if (doc == null || !"live".equals(doc.source)) {
                        doc = store.create("live", "", langsLabel());
                        committed.setLength(0);
                        partial = "";
                        pendingNewline = false;
                        render("", true);
                    }
                    liveBase = doc.duration;
                    livePushed = 0;
                }
                final int myLang = sel[0];
                activeLang = myLang;
                pendingLang = -1;
                markSessionStart();
                final int sr = 16000;
                int min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT);
                int bufBytes = Math.max(min * 2, sr * 4);
                ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT, bufBytes);
                if (ar.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("AudioRecord init failed");
                sess = Native.sessionNew(modelFor(myLang), LANG_CODES[myLang]);
                ar.startRecording();
                float[] buf = new float[1600]; // 100 ms
                float[] lidRing = bilingual ? new float[8 * sr] : null;
                int lidFill = 0, lidLen = 0;
                long lidNextAt = 16000 * 2; // first check after 2 s
                while (recording) {
                    int n = ar.read(buf, 0, buf.length, AudioRecord.READ_BLOCKING);
                    if (n > 0) {
                        livePushed += n;
                        byte[] ev = Native.sessionPush(sess, buf, n);
                        if (ev != null) onEvents(ev, true);
                        if (bilingual) {
                            // rolling 8 s window for tinylid
                            for (int i = 0; i < n; i++) {
                                lidRing[(lidFill + i) % lidRing.length] = buf[i];
                            }
                            lidFill = (lidFill + n) % lidRing.length;
                            lidLen = Math.min(lidRing.length, lidLen + n);
                            if (livePushed >= lidNextAt && lidLen >= sr && !lidBusy && lid != 0) {
                                lidNextAt = livePushed + 16000 * 2;
                                scheduleLid(snapshotRing(lidRing, lidFill, lidLen), sel, activeLang);
                            }
                            // language switch requested by tinylid → restart the session at this utterance boundary
                            int want = pendingLang;
                            if (want >= 0 && want != activeLang && sess != 0) {
                                pendingLang = -1;
                                byte[] tail = Native.sessionFinish(sess);
                                if (tail != null) onEvents(tail, false);
                                Native.sessionFree(sess);
                                synchronized (txtLock) {
                                    liveBase = liveBase + livePushed / 16000.0;
                                    livePushed = 0;
                                }
                                activeLang = want;
                                markSessionStart();
                                sess = Native.sessionNew(modelFor(want), LANG_CODES[want]);
                                status("Đã tự chuyển ngôn ngữ → " + LANG_LABELS[want] + " (" + LANG_CODES[want] + ")");
                            }
                        }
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
                synchronized (txtLock) {
                    if (doc != null && "live".equals(doc.source)) {
                        doc.duration = Math.max(doc.duration, liveBase + livePushed / 16000.0);
                    }
                }
                if (doc != null) store.save(doc);
                ui(() -> styleRec(false));
                status("Đã dừng. Bấm ● Ghi âm để tiếp tục (văn bản nối tiếp). Lưu ở Lịch sử / Xuất.");
                releaseModelIfDestroyed();
            }
        }, "tinyasr-record").start();
    }

    // ---------- live language ID ----------

    private static float[] snapshotRing(float[] ring, int fill, int len) {
        float[] out = new float[len];
        int start = (fill - len + ring.length) % ring.length;
        for (int i = 0; i < len; i++) out[i] = ring[(start + i) % ring.length];
        return out;
    }

    private void scheduleLid(final float[] pcm, final int[] sel, final int active) {
        if (lidBusy) return;
        lidBusy = true;
        final long h = lid;
        final String cands = LANG_CODES[sel[0]] + "," + LANG_CODES[sel[1]];
        lidExec.submit(() -> {
            try {
                if (h == 0 || cancelled || destroyed) return;
                String r = Native.lidDetect(h, pcm, pcm.length, cands);
                if (r == null) return;
                String[] parts = r.split("\\|");
                String code = parts[0];
                float p = parts.length > 1 ? Float.parseFloat(parts[1]) : 0f;
                if (p < 0.60f) return;
                int idx = -1;
                for (int i = 0; i < sel.length; i++) {
                    if (LANG_CODES[sel[i]].equalsIgnoreCase(code)) idx = sel[i];
                }
                if (idx < 0) return;
                status(String.format(Locale.US, "Ghi âm… nhận diện: %s (%.0f%%)", LANG_LABELS[idx], p * 100));
                pendingLang = (idx != active) ? idx : -1;
            } catch (Throwable ignored) {
            } finally {
                lidBusy = false;
            }
        });
    }

    // ---------- file transcription ----------

    private void pickFile() {
        if (!engineReady || busy) return;
        if (quickRec || quickBusy) { status("Đang Dịch nhanh — chờ xong đã."); return; }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*"});
        startActivityForResult(i, REQ_FILE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK) return;
        if (requestCode == REQ_FILE && data != null && data.getData() != null) {
            transcribeUri(data.getData());
        } else if ((requestCode == REQ_TXT || requestCode == REQ_SRT) && data != null && data.getData() != null) {
            writeExport(data.getData());
        } else if (requestCode == REQ_MODEL && data != null && data.getData() != null) {
            importModel(data.getData());
        }
    }

    private String displayName(Uri uri) {
        String name = "";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ci = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (ci >= 0) name = c.getString(ci);
            }
        } catch (Exception ignored) {}
        if (name == null || name.isEmpty()) name = "file";
        return name;
    }

    private void togglePause() {
        if (!busy) return;
        paused = !paused;
        pauseBtn.setText(paused ? "▶  Tiếp tục" : "⏸  Tạm dừng");
        status(paused ? "Đã tạm dừng. Bấm ▶ Tiếp tục để chạy tiếp." : "Đang xử lý file…");
    }

    private void showJob(boolean show, int permille) {
        ui(() -> {
            jobPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) {
                progBar.setProgress(Math.max(0, Math.min(1000, permille)));
                pauseBtn.setText("⏸  Tạm dừng");
                pauseBtn.setEnabled(true);
                cancelBtn.setEnabled(true);
            }
        });
    }

    private void postProgress(int permille) {
        int p = Math.max(0, Math.min(1000, permille));
        ui(() -> progBar.setProgress(p));
    }

    private static final class Cancelled extends RuntimeException {}

    /** Pause/cancel gate; called in every heavy loop iteration. */
    private void checkpoint() {
        if (cancelled) throw new Cancelled();
        if (paused) {
            status("Đã tạm dừng…");
            while (paused && !cancelled) {
                try { Thread.sleep(120); } catch (InterruptedException ignored) {}
            }
            if (cancelled) throw new Cancelled();
            status("Đang xử lý file…");
        }
    }

    private void transcribeUri(Uri uri) {
        if (busy) return;
        busy = true;
        cancelled = false;
        paused = false;
        final int[] sel = selIdx.clone();
        final String srcName = displayName(uri);
        synchronized (txtLock) {
            doc = store.create("file", srcName, langsLabel());
            committed.setLength(0);
            partial = "";
            pendingNewline = false;
            render("", true);
        }
        status("Đang đọc file…");
        showJob(true, 0);
        new Thread(() -> {
            File raw = new File(getCacheDir(), "dec-" + doc.id + ".f32");
            long fh = 0;
            boolean wasCancelled = false;
            try {
                if (sel.length >= 2) ensureLid();
                decodeToRaw(uri, raw, sel);
                long total = raw.length() / 4;
                if (total <= 0) throw new IOException("Không giải mã được audio.");
                double totalSec = total / 16000.0;
                try (RandomAccessFile raf = new RandomAccessFile(raw, "r")) {
                    long start = 0;
                    while (start < total) {
                        checkpoint();
                        long end = chooseCut(raf, start, total);
                        float[] pcm = readFloats(raf, start, end);
                        int li = sel.length >= 2 ? pickLang(pcm, sel) : sel[0];
                        fileLang = li;
                        fh = Native.fileNew(modelFor(li), LANG_CODES[li]);
                        final long handle = fh;
                        final double base = start / 16000.0;
                        final int pStart = (int) Math.round(150 + 850.0 * start / total);
                        final int pEnd = (int) Math.round(150 + 850.0 * end / total);
                        feedFile(handle, pcm, base, totalSec, pStart, pEnd);
                        Native.fileFinish(handle);
                        drainFile(handle, base);
                        Native.fileFree(fh);
                        fh = 0;
                        render("", true);
                        start = end;
                        postProgress((int) Math.round(150 + 850.0 * start / total));
                    }
                }
                synchronized (txtLock) { if (doc != null) doc.duration = totalSec; }
                if (doc != null) store.save(doc);
                status(String.format(Locale.US, "Xong file (%.1fs, %s). Lưu ở Lịch sử / Xuất.",
                        totalSec, sel.length >= 2 ? langsLabel() : LANG_LABELS[sel[0]]));
            } catch (Cancelled c) {
                wasCancelled = true;
            } catch (Throwable t) {
                status("Lỗi file: " + t);
            } finally {
                if (fh != 0) Native.fileFree(fh);
                raw.delete();
                if (doc != null) store.save(doc);
                busy = false;
                paused = false;
                showJob(false, 0);
                if (wasCancelled) {
                    status("Đã huỷ tác vụ. Phần văn bản đã xong được giữ lại trong Lịch sử.");
                }
                autoQueueCurrent();
                releaseModelIfDestroyed();
            }
        }, "tinyasr-file").start();
    }

    /** tinylid picks the language for one window among the selected ones; fallback = first selected. */
    private int pickLang(float[] pcm, int[] sel) {
        long h = lid;
        if (h == 0) return sel[0];
        String r = Native.lidDetect(h, pcm, pcm.length, LANG_CODES[sel[0]] + "," + LANG_CODES[sel[1]]);
        if (r == null) return sel[0];
        String[] parts = r.split("\\|");
        float p = parts.length > 1 ? Float.parseFloat(parts[1]) : 0f;
        if (p < 0.5f) return sel[0];
        for (int idx : sel) if (LANG_CODES[idx].equalsIgnoreCase(parts[0])) return idx;
        return sel[0];
    }

    /**
     * Decode the picked file into a raw little-endian float32 16 kHz mono temp file.
     * Progress: 0..150 permille (extractor sample time over the container duration when known).
     */
    private void decodeToRaw(Uri uri, File outFile, int[] sel) throws IOException {
        MediaExtractor ex = new MediaExtractor();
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
            long durUs = fmt.containsKey(MediaFormat.KEY_DURATION) ? fmt.getLong(MediaFormat.KEY_DURATION) : -1;
            String mime = fmt.getString(MediaFormat.KEY_MIME);

            try (OutputStream os = new FileOutputStream(outFile)) {
                if ("audio/raw".equals(mime)) {
                    int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    int ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    int enc = fmt.containsKey(MediaFormat.KEY_PCM_ENCODING) ? fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) : 2;
                    Resampler rs = new Resampler(rate, ch);
                    ByteBuffer bb = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
                    while (true) {
                        checkpoint();
                        bb.clear();
                        int sz = ex.readSampleData(bb, 0);
                        if (sz <= 0) break;
                        bb.position(0).limit(sz);
                        float[] pcm = enc == 4 ? rs.processFloat(bb, sz / 4) : rs.processPcm16(bb, sz / 2);
                        writeFloats(os, pcm);
                        if (durUs > 0 && ex.getSampleTime() > 0) postProgress((int) Math.min(150, 150 * ex.getSampleTime() / durUs));
                        ex.advance();
                    }
                } else {
                    decodeCodecToRaw(ex, fmt, mime, os, durUs);
                }
            }
        } finally {
            ex.release();
        }
    }

    private void decodeCodecToRaw(MediaExtractor ex, MediaFormat fmt, String mime, OutputStream os, long durUs) throws IOException {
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
                checkpoint();
                if (!sawInputEos) {
                    int inIdx = dec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = dec.getInputBuffer(inIdx);
                        int sz = inBuf == null ? -1 : ex.readSampleData(inBuf, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            sawInputEos = true;
                        } else {
                            if (durUs > 0) postProgress((int) Math.min(150, 150 * ex.getSampleTime() / durUs));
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
                        writeFloats(os, pcm);
                    }
                    dec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutputEos = true;
                } else {
                    if (++idle > 400 && sawInputEos) break;
                }
            }
        } finally {
            if (dec != null) {
                try { dec.stop(); } catch (Exception ignored) {}
                dec.release();
            }
        }
    }

    private static void writeFloats(OutputStream os, float[] pcm) throws IOException {
        if (pcm == null || pcm.length == 0) return;
        ByteBuffer bb = ByteBuffer.allocate(pcm.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        bb.asFloatBuffer().put(pcm);
        os.write(bb.array());
    }

    private static float[] readFloats(RandomAccessFile raf, long startSample, long endSample) throws IOException {
        int n = (int) (endSample - startSample);
        byte[] b = new byte[n * 4];
        raf.seek(startSample * 4);
        raf.readFully(b);
        float[] out = new float[n];
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out);
        return out;
    }

    /** Choose a window end near +25 s, snapped to the quietest 100 ms frame in ±2 s (avoids cutting words). */
    private static long chooseCut(RandomAccessFile raf, long start, long total) throws IOException {
        final long target = start + 25L * 16000L;
        if (total - target < 5L * 16000L) return total;
        long lo = Math.max(start + 5L * 16000L, target - 2L * 16000L);
        long hi = Math.min(total, target + 2L * 16000L);
        long best = target, bestRms = Long.MAX_VALUE;
        byte[] b = new byte[1600 * 4]; // 100 ms
        raf.seek(lo * 4);
        int bytesRead = raf.read(b);
        for (long pos = lo; pos + 1600 <= hi && bytesRead > 0; pos += 1600) {
            ByteBuffer bb = ByteBuffer.wrap(b, 0, 1600 * 4).order(ByteOrder.LITTLE_ENDIAN);
            double sum = 0;
            for (int i = 0; i < 1600; i++) { float v = bb.getFloat(); sum += v * v; }
            long rms = (long) (sum * 1e6 / 1600);
            if (rms < bestRms) { bestRms = rms; best = pos; }
            int r = raf.read(b);
            if (r < 1600 * 4) break;
        }
        return best;
    }

    private void feedFile(long handle, float[] pcm, double baseSec, double totalSec, int pStart, int pEnd) {
        if (pcm == null || pcm.length == 0) return;
        int off = 0;
        long lastTick = 0;
        while (off < pcm.length) {
            checkpoint();
            int n = Math.min(4096, pcm.length - off);
            float[] chunk = pcm;
            if (off != 0 || n != pcm.length) {
                chunk = new float[n];
                System.arraycopy(pcm, off, chunk, 0, n);
            }
            Native.filePush(handle, chunk, n);
            drainFile(handle, baseSec);
            off += n;
            long now = System.currentTimeMillis();
            if (now - lastTick >= 150) {
                lastTick = now;
                double pos = baseSec + Native.filePosition(handle);
                int p = totalSec > 0 ? (int) Math.round(150 + 850.0 * pos / totalSec) : pStart;
                postProgress(Math.max(pStart, Math.min(pEnd, p)));
            }
        }
    }

    private void drainFile(long handle, double baseSec) {
        while (true) {
            byte[] ev = Native.fileNext(handle);
            if (ev == null) break;
            String s = new String(ev, StandardCharsets.UTF_8);
            try {
                JSONArray arr = new JSONArray(s);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String text = o.optString("text", "");
                    if (!text.isEmpty()) {
                        double st = o.optDouble("start", -1), en = o.optDouble("end", -1);
                        appendPiece(text, baseSec + Math.max(0, st), baseSec + Math.max(0, en));
                    }
                }
            } catch (Exception ignored) {}
        }
    }

    // ---------- events / transcript ----------

    private void onEvents(byte[] ev, boolean live) {
        String s = new String(ev, StandardCharsets.UTF_8);
        double base;
        synchronized (txtLock) { base = liveBase; }
        try {
            JSONArray arr = new JSONArray(s);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String type = o.optString("type");
                if ("commit".equals(type)) {
                    commitWords(o.optJSONArray("words"), false, base);
                } else if ("replace".equals(type)) {
                    commitWords(o.optJSONArray("words"), true, base);
                } else if ("partial".equals(type)) {
                    String p = wordsToText(o.optJSONArray("open")) + " " + wordsToText(o.optJSONArray("tail"));
                    synchronized (txtLock) { partial = p.trim(); }
                } else if ("eou".equals(type)) {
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

    private static double[] wordsSpan(JSONArray words) {
        double s = -1, e = -1;
        if (words != null) {
            for (int i = 0; i < words.length(); i++) {
                Object w = words.opt(i);
                if (w instanceof JSONObject) {
                    JSONObject o = (JSONObject) w;
                    if (o.has("start")) { double v = o.optDouble("start", -1); if (v >= 0) { if (s < 0) s = v; e = Math.max(e, v); } }
                    if (o.has("end")) { double v = o.optDouble("end", -1); if (v >= 0) e = v; }
                }
            }
        }
        return new double[]{s, e};
    }

    /** Remember where the running live session begins in the transcript (for "replace" events). */
    private void markSessionStart() {
        synchronized (txtLock) {
            sessSegMark = doc != null ? doc.segs.size() : 0;
            sessCharMark = committed.length();
        }
    }

    private void commitWords(JSONArray words, boolean replaceAll, double base) {
        String t = wordsToText(words);
        double[] span = wordsSpan(words);
        if (t.isEmpty() && !replaceAll) return;
        synchronized (txtLock) {
            if (replaceAll) {
                // tinyasr's replace covers only the running session, never earlier sessions in this doc
                if (sessCharMark <= committed.length()) committed.setLength(sessCharMark);
                if (doc != null) {
                    synchronized (doc) {
                        int cut = Math.min(sessSegMark, doc.segs.size());
                        while (doc.segs.size() > cut) doc.segs.remove(doc.segs.size() - 1);
                    }
                }
                pendingNewline = false;
            }
            boolean nl = false;
            if (t.startsWith("\n") || t.equals("\n")) {
                if (committed.length() > 0 && committed.charAt(committed.length() - 1) != '\n') committed.append('\n');
                if (doc != null) synchronized (doc) { doc.segs.add(new TranscriptStore.Seg("\n", 0, 0)); }
                t = t.substring(1).trim();
                nl = true;
            }
            if (!t.isEmpty()) {
                if (pendingNewline && committed.length() > 0) {
                    committed.append('\n');
                    if (doc != null) synchronized (doc) { doc.segs.add(new TranscriptStore.Seg("\n", 0, 0)); }
                }
                pendingNewline = false;
                if (committed.length() > 0) {
                    char last = committed.charAt(committed.length() - 1);
                    if (last != '\n' && last != ' ' && !(isCjk(last) || isCjk(t.charAt(0)))) committed.append(' ');
                }
                committed.append(t);
                if (doc != null) {
                    double s = span[0] >= 0 ? base + span[0] : 0;
                    double e = span[1] >= 0 ? base + span[1] : 0;
                    synchronized (doc) {
                        doc.segs.add(newSeg(t, s, e, activeLang));
                        doc.duration = Math.max(doc.duration, base + Math.max(livePushed / 16000.0, e - base));
                    }
                }
            }
            partial = "";
            renderLocked();
        }
        if (doc != null) store.save(doc);
        if (doc != null && tm.enabled()) tm.enqueue(doc);
    }

    private void appendPiece(String text, double s, double e) {
        if (text == null || text.isEmpty()) return;
        boolean changed = false;
        synchronized (txtLock) {
            if (text.equals("\n")) {
                if (committed.length() > 0 && committed.charAt(committed.length() - 1) != '\n') committed.append('\n');
                if (doc != null) synchronized (doc) { doc.segs.add(new TranscriptStore.Seg("\n", 0, 0)); }
                changed = true;
            } else {
                if (committed.length() > 0) {
                    char last = committed.charAt(committed.length() - 1);
                    if (last != '\n' && last != ' ' && !(isCjk(last) || isCjk(text.trim().charAt(0)))) committed.append(' ');
                }
                committed.append(text.trim());
                if (doc != null) synchronized (doc) { doc.segs.add(newSeg(text.trim(), s, e, fileLang)); }
                changed = true;
            }
            renderLocked();
        }
        if (changed && doc != null) store.save(doc);
        if (changed && doc != null && tm.enabled()) tm.enqueue(doc);
        if (changed) {
            long now = System.currentTimeMillis();
            if (now - lastAutoRender >= 140) { lastAutoRender = now; render("", false); }
        }
    }

    /** Seg for a piece of ASR output, stamped for translation when the feature is on. */
    private TranscriptStore.Seg newSeg(String text, double s, double e, int langIdx) {
        TranscriptStore.Seg g = new TranscriptStore.Seg(text, s, e);
        if ("\n".equals(text)) return g;
        if (langIdx >= 0 && langIdx < LANG_CODES.length) g.srcLang = LANG_CODES[langIdx];
        if (tm.enabled() && g.srcLang != null && !g.srcLang.isEmpty()) {
            g.dstLang = otherOf(langIdx);
            g.trState = TranscriptStore.ST_PENDING;
        }
        return g;
    }

    private void renderLocked() { /* display is pushed by render() below */ }

    private void render(String cursor, boolean force) {
        String display;
        synchronized (txtLock) { display = buildDisplay(cursor); }
        pushDisplay(display);
    }

    private String buildDisplay(String cursor) {
        final TranscriptStore.Doc d = doc;
        if (d != null && bilingualExport(d)) {
            StringBuilder sb = new StringBuilder();
            List<TranscriptStore.Seg> copy;
            synchronized (d) { copy = new ArrayList<>(d.segs); }
            String prevState = null;
            for (TranscriptStore.Seg g : copy) {
                appendSegDisplay(sb, g, prevState);
                prevState = g.trState;
            }
            if (!partial.isEmpty()) {
                appendSep(sb);
                sb.append(partial);
            }
            if (cursor != null && cursor.length() > 0 && (sb.length() > 0 || recording)) {
                appendSep(sb);
                sb.append(cursor);
            }
            String display = sb.toString().trim();
            return display.isEmpty() ? "Văn bản sẽ hiện ở đây." : display;
        }
        StringBuilder sb = new StringBuilder(committed);
        if (!partial.isEmpty()) {
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append(' ');
            sb.append(partial);
        }
        if (cursor != null && cursor.length() > 0 && (sb.length() > 0 || recording)) sb.append(cursor);
        String display = sb.toString();
        if (display.isEmpty()) display = "Văn bản sẽ hiện ở đây.";
        return display;
    }

    /** Bilingual view: every sentence piece followed by its translated line, when there is one. */
    private void appendSegDisplay(StringBuilder sb, TranscriptStore.Seg g, String prevState) {
        if (g.text == null || g.text.isEmpty()) return;
        if ("\n".equals(g.text)) {
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
            return;
        }
        appendSep(sb);
        sb.append(g.text.trim());
        String st = g.trState == null ? "(off)" : g.trState;
        if (g.hasTr()) {
            sb.append("\n↳ ").append(g.tr.trim());
        } else if (partialTr != null && g.id != null && g.id.equals(partialTrSeg)) {
            sb.append("\n↳ ").append(partialTr.trim());
        } else if (TranscriptStore.ST_RUNNING.equals(st) && !TranscriptStore.ST_RUNNING.equals(prevState)) {
            sb.append("\n↳ …");
        } else if (TranscriptStore.ST_FAILED.equals(st)) {
            sb.append("\n↳ (lỗi dịch)");
        }
    }

    /** Whitespace between blocks; a translated line forces the next piece onto a new line. */
    /** CJK scripts (Han, kana, hangul, CJK punctuation) run together without spaces. */
    private static boolean isCjk(char c) {
        return (c >= 0x3000 && c <= 0x9FFF) || (c >= 0xAC00 && c <= 0xD7AF)
                || (c >= 0xF900 && c <= 0xFAFF) || (c >= 0xFF00 && c <= 0xFFEF);
    }

    private static void appendSep(StringBuilder sb) {
        if (sb.length() == 0) return;
        char last = sb.charAt(sb.length() - 1);
        if (last == '\n') return;
        int nl = sb.lastIndexOf("\n");
        String line = sb.substring(nl + 1);
        if (line.startsWith("↳ ")) { sb.append('\n'); return; }
        if (last != ' ') sb.append(' ');
    }

    private void pushDisplay(final String display) {
        final String show = cleanSpaces(display);
        ui(() -> {
            if (outView != null) {
                outView.setText(show);
                if (scroller != null) scroller.post(() -> scroller.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    private static String cleanSpaces(String s) {
        return s.replaceAll(" ([,.!?;:…])", "$1").replaceAll(" {2,}", " ");
    }

    // ---------- translation: UI glue, model picker, quick translate ----------

    private boolean bilingual() { return selIdx != null && selIdx.length >= 2; }

    /** Translations are visible/exported when Dịch is on or the task already carries some. */
    private boolean bilingualExport(TranscriptStore.Doc d) {
        return d != null && (tm.enabled() || d.hasAnyTr());
    }

    private String chipStateText() {
        String st = tm.state();
        if (!tm.enabled()) return "Tắt";
        if (TranslateManager.ST_LOADING.equals(st)) return "Đang nạp…";
        if (TranslateManager.ST_READY.equals(st)) return "Sẵn sàng " + (tm.backend().isEmpty() ? "?" : tm.backend());
        if (TranslateManager.ST_ERROR.equals(st)) return "Lỗi model";
        return "thiếu model";
    }

    private void refreshTrUi() {
        runOnUiThread(() -> {
            if (trBtn == null) return;
            String label = "Dịch: " + chipStateText();
            TranscriptStore.Doc d = doc;
            if (d != null && tm.enabled()) {
                int done, total;
                synchronized (d) { done = d.countDone(); total = d.countTranslatable(); }
                if (total > 0) label += " " + done + "/" + total;
            }
            trBtn.setText(label);
            trBtn.setBackground(GlassUi.glassPill(this, tm.enabled()));
            if (quickBtn != null && !quickRec) quickBtn.setText("Dịch nhanh");
        });
    }

    private void autoQueueCurrent() {
        TranscriptStore.Doc d = doc;
        if (d == null || !tm.enabled() || !TranslateManager.ST_READY.equals(tm.state())) return;
        tm.enqueue(d);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (tmListener != null) tm.setListener(tmListener);
        refreshTrUi();
        if (tm.enabled() && tm.hasModel()) {
            tm.ensureLoaded();
            autoQueueCurrent();
        }
    }

    private void onTrChipClick() {
        if (busy) { status("Đang ghi/xử lý — thử lại khi xong."); return; }
        if (!bilingual()) {
            status("Chỉ dịch được ở chế độ song ngữ — chọn cặp Việt + Anh/Trung/Nhật/Hàn rồi bấm Áp dụng.");
            showLangDialog();
            return;
        }
        if (!tm.hasModel()) {
            showModelDialog();
            return;
        }
        if (!tm.enabled()) {
            tm.setEnabled(true);
            TranscriptStore.Doc d = doc;
            if (d != null) {
                store.markPending(d);
                stampPendingLangs(d);
                tm.enqueue(d);
            }
            render("", true);
            refreshTrUi();
            status("Đã bật dịch — " + chipStateText() + ".");
        } else {
            showTrDialog();
        }
    }

    /** Older segs may carry no dstLang: fill it from a known srcLang (never guess unknown). */
    private void stampPendingLangs(TranscriptStore.Doc d) {
        synchronized (d) {
            for (TranscriptStore.Seg g : d.segs) {
                if (!g.translatable() || g.hasTr()) continue;
                if (g.srcLang == null || g.srcLang.isEmpty()) continue;
                if (g.dstLang == null || g.dstLang.isEmpty()) g.dstLang = dstForCode(g.srcLang);
            }
            store.save(d);
        }
    }

    static final String MODEL_URL =
            "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm";

    private void showModelDialog() {
        float dp = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * dp);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, (int) (8 * dp), pad, 0);

        TextView msg = new TextView(this);
        msg.setText("App không nhúng model và không dùng mạng.\n\n"
                + "1. Tải file model (≈2.6 GB): bấm “Chép link” rồi dán vào trình duyệt, hoặc bấm “Mở link”.\n"
                + "2. Bấm “Chọn file model…” rồi chọn đúng file .litertlm vừa tải.\n"
                + "3. App copy vào bộ nhớ riêng (cần trống ≈2.6 GB).\n\n"
                + "Chưa có model thì nhận dạng vẫn chạy bình thường.");
        box.addView(msg);

        // Link tải điền sẵn — bấm vào link là chép cả URL
        TextView url = new TextView(this);
        url.setText(MODEL_URL);
        url.setTextSize(12);
        url.setTypeface(Typeface.MONOSPACE);
        url.setPadding((int) (8 * dp), (int) (8 * dp), (int) (8 * dp), (int) (8 * dp));
        url.setBackgroundColor(0x228C9EFF);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = (int) (8 * dp);
        url.setOnClickListener(v -> copyModelLink());
        box.addView(url, ulp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button copyBtn = new Button(this);
        copyBtn.setText("Chép link");
        copyBtn.setOnClickListener(v -> copyModelLink());
        Button openBtn = new Button(this);
        openBtn.setText("Mở link");
        openBtn.setOnClickListener(v -> openModelLink());
        row.addView(copyBtn);
        row.addView(openBtn);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = (int) (8 * dp);
        box.addView(row, rlp);

        new AlertDialog.Builder(this)
                .setTitle("Cần model dịch (.litertlm)")
                .setView(box)
                .setPositiveButton("Chọn file model…", (dg, w) -> pickModelFile())
                .setNegativeButton("Đóng", null)
                .show();
    }

    private void copyModelLink() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("model-url", MODEL_URL));
        Toast.makeText(this, "Đã chép link model — dán vào trình duyệt để tải.", Toast.LENGTH_LONG).show();
    }

    private void openModelLink() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(MODEL_URL)));
        } catch (Exception e) {
            copyModelLink();
        }
    }

    private void pickModelFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_MODEL);
    }

    private void importModel(Uri uri) {
        status("Đang copy model…");
        tm.importModel(uri, new TranslateManager.CopyCb() {
            @Override public void onProgress(int pct) { ui(() -> status("Đang copy model… " + pct + "%")); }
            @Override public void onDone(boolean ok, String err) {
                ui(() -> {
                    if (!ok) status("Lỗi copy model: " + err);
                    else status("Đã lưu model (" + (tm.modelBytes() / (1024 * 1024)) + " MB).");
                    if (ok && tm.enabled()) tm.ensureLoaded();
                    refreshTrUi();
                });
            }
        });
    }

    private void showTrDialog() {
        final boolean err = TranslateManager.ST_ERROR.equals(tm.state());
        final String[] items = err
                ? new String[]{"Xem lỗi & thử nạp lại", "Đổi file model…", "Tắt dịch",
                        "Xoá model (giải phóng ~2.6 GB)"}
                : new String[]{"Dịch tiếp các câu còn thiếu", "Dịch lại các câu lỗi", "Đổi file model…",
                        "Tắt dịch", "Xoá model (giải phóng ~2.6 GB)"};
        new AlertDialog.Builder(this)
                .setTitle("Dịch · " + chipStateText())
                .setItems(items, (dg, which) -> {
                    if (err) {
                        if (which == 0) showEngineErrorDialog();
                        else if (which == 1) pickModelFile();
                        else if (which == 2) disableTranslation();
                        else confirmDeleteModel();
                    } else {
                        if (which == 0) resumeTranslation();
                        else if (which == 1) retryFailed();
                        else if (which == 2) pickModelFile();
                        else if (which == 3) disableTranslation();
                        else confirmDeleteModel();
                    }
                })
                .setNegativeButton("Đóng", null)
                .show();
    }

    /** Show the raw loader error (GPU + CPU attempts) with Retry / Copy. */
    private void showEngineErrorDialog() {
        String e0 = tm.lastError();
        final String e = (e0 == null || e0.trim().isEmpty()) ? "(không có chi tiết)" : e0;
        new AlertDialog.Builder(this)
                .setTitle("Lỗi nạp model")
                .setMessage(e)
                .setPositiveButton("Thử lại", (dg, w) -> {
                    tm.resetEngineError();
                    refreshTrUi();
                    status("Đang thử nạp lại model…");
                })
                .setNeutralButton("Chép lỗi", (dg, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("translate-error", e));
                    Toast.makeText(this, "Đã chép chi tiết lỗi.", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Đóng", null)
                .show();
    }

    private void resumeTranslation() {
        TranscriptStore.Doc d = doc;
        int n = 0;
        if (d != null) {
            synchronized (d) {
                for (TranscriptStore.Seg g : d.segs) {
                    if (!g.translatable() || g.hasTr()) continue;
                    int si = langIndex(g.srcLang);
                    if (si >= 0) {
                        if (g.dstLang == null || g.dstLang.isEmpty())
                            g.dstLang = otherOf(si);
                        if (!TranscriptStore.ST_PENDING.equals(g.trState)
                                && !TranscriptStore.ST_RUNNING.equals(g.trState)) {
                            g.trState = TranscriptStore.ST_PENDING;
                            n++;
                        }
                    }
                }
                store.save(d);
            }
            tm.enqueue(d);
        }
        status(d == null ? "Chưa có văn bản."
                : (n > 0 ? "Đã đưa " + n + " đoạn vào hàng đợi dịch." : "Không còn đoạn nào cần dịch."));
        refreshTrUi();
    }

    /** When the engine becomes ready, put previously failed sentences back in the queue once. */
    private void autoRetryFailed() {
        TranscriptStore.Doc d = doc;
        if (d == null || TranslateManager.hasPending(d)) return;
        int n = 0;
        synchronized (d) {
            for (TranscriptStore.Seg g : d.segs) {
                if (g.translatable() && TranscriptStore.ST_FAILED.equals(g.trState)) {
                    g.trState = TranscriptStore.ST_PENDING;
                    n++;
                }
            }
            if (n > 0) store.save(d);
        }
        if (n > 0) tm.enqueue(d);
    }

    private void retryFailed() {
        TranscriptStore.Doc d = doc;
        if (d == null) return;
        int n = 0;
        synchronized (d) {
            for (TranscriptStore.Seg g : d.segs) {
                if (g.translatable() && TranscriptStore.ST_FAILED.equals(g.trState)) {
                    g.trState = TranscriptStore.ST_PENDING;
                    n++;
                }
            }
            if (n > 0) store.save(d);
        }
        if (n > 0) tm.enqueue(d);
        status(n > 0 ? "Dịch lại " + n + " đoạn lỗi." : "Không có đoạn lỗi.");
        refreshTrUi();
    }

    private void disableTranslation() {
        tm.setEnabled(false);
        if (doc != null) store.markOff(doc);
        partialTr = null;
        partialTrSeg = null;
        render("", true);
        refreshTrUi();
        status("Đã tắt dịch.");
    }

    private void confirmDeleteModel() {
        new AlertDialog.Builder(this)
                .setTitle("Xoá model dịch?")
                .setMessage("Sẽ tắt Dịch và xoá file model khỏi bộ nhớ app (bản dịch đã có được giữ)."
                        + " Cần chọn lại file .litertlm để dùng tiếp.")
                .setPositiveButton("Xoá", (dg, w) -> {
                    tm.deleteModel();
                    if (doc != null) store.markOff(doc);
                    partialTr = null;
                    partialTrSeg = null;
                    render("", true);
                    refreshTrUi();
                    status("Đã xoá model.");
                })
                .setNegativeButton("Huỷ", null)
                .show();
    }

    // ---------- quick translate (hold-to-talk, ≤ 30 s) ----------

    private void toggleQuickTranslate() {
        if (quickBusy) return;
        if (busy || recording) { status("Đang ghi/xử lý — đóng tác vụ hiện tại trước."); return; }
        if (!bilingual()) { status("Dịch nhanh cần chọn cặp song ngữ (Việt + Anh/Trung/Nhật/Hàn)."); return; }
        if (!tm.hasModel()) { showModelDialog(); return; }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingQuickPerm = true;
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        if (!TranslateManager.ST_READY.equals(tm.state())) {
            if (TranslateManager.ST_ERROR.equals(tm.state())) tm.resetEngineError();
            else tm.ensureLoaded();
            status("Model dịch chưa sẵn sàng (" + chipStateText() + "), thử lại sau khi nạp xong.");
            return;
        }
        if (!quickRec) startQuickRec(); else stopQuickRec();
    }

    private void startQuickRec() {
        try {
            int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            final AudioRecord rec = new AudioRecord(MediaRecorder.AudioSource.MIC, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(4096, min * 2));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rec.release();
                status("Không mở được micro.");
                return;
            }
            quickRecord = rec;
            synchronized (quickChunks) { quickChunks.clear(); }
            quickRec = true;
            rec.startRecording();
            quickBtn.setText("Dừng…");
            status("Đang nghe… (tối đa 30 giây)");
            final long t0 = System.currentTimeMillis();
            quickThread = new Thread(() -> {
                byte[] buf = new byte[3200];
                long lastTick = 0;
                boolean tooLong = false;
                while (quickRec) {
                    int n;
                    try { n = rec.read(buf, 0, buf.length); } catch (Throwable t) { break; }
                    if (n <= 0) continue;
                    synchronized (quickChunks) { quickChunks.add(Arrays.copyOf(buf, n)); }
                    long now = System.currentTimeMillis();
                    if (now - t0 >= 30000) { tooLong = true; break; }
                    if (now - lastTick >= 400) {
                        lastTick = now;
                        final int sec = (int) ((now - t0) / 1000);
                        ui(() -> { if (quickRec) quickBtn.setText("Dừng " + sec + "s"); });
                    }
                }
                if (tooLong) ui(() -> { status("Tối đa 30 giây — dừng ghi."); stopQuickRec(); });
            }, "quick-rec");
            quickThread.start();
        } catch (Throwable t) {
            quickRec = false;
            quickBtn.setText("Dịch nhanh");
            status("Lỗi micro: " + t.getMessage());
        }
    }

    /** Stop capture, build the WAV, hand it to the engine (result arrives on the UI thread). */
    private void stopQuickRec() {
        if (!quickRec) return;
        quickRec = false;
        try { quickRecord.stop(); } catch (Throwable ignored) {}
        quickBusy = true;
        quickBtn.setText("Đang dịch…");
        quickBtn.setBackground(GlassUi.glassPill(this, true));
        status("Đang nghe lại và dịch…");
        final Thread th = quickThread;
        quickThread = null;
        new Thread(() -> {
            try { if (th != null) th.join(1500); } catch (InterruptedException ignored) {}
            byte[] pcm;
            int bytes = 0;
            synchronized (quickChunks) {
                for (byte[] c : quickChunks) bytes += c.length;
                pcm = new byte[bytes];
                int off = 0;
                for (byte[] c : quickChunks) { System.arraycopy(c, 0, pcm, off, c.length); off += c.length; }
                quickChunks.clear();
            }
            final AudioRecord rec = quickRecord;
            quickRecord = null;
            if (rec != null) { try { rec.release(); } catch (Throwable ignored) {} }
            if (bytes < 3200) {
                ui(() -> finishQuick(null, "Đoạn ghi quá ngắn."));
                return;
            }
            String src = LANG_CODES[1];
            String dst = LANG_CODES[0];
            if (bilingual()) {
                int foreign = selIdx[1];
                src = LANG_CODES[foreign];
                dst = LANG_CODES[0];
                int det = quickDetectLang(pcm);
                if (det >= 0) {
                    src = LANG_CODES[det];
                    dst = LANG_CODES[det == foreign ? 0 : foreign];
                }
            }
            tm.translateAudio(wavFromPcm(pcm, 16000), src, dst, (text, err) -> ui(() -> finishQuick(text, err)));
        }, "quick-stop").start();
    }

    /** Spoken language of a quick clip (PCM 16-bit mono 16 kHz) via tinylid; -1 when unsure. */
    private int quickDetectLang(byte[] pcm) {
        try {
            int n = pcm.length / 2;
            if (n < 16000) return -1;
            long h = lid;
            if (h == 0) { ensureLid(); h = lid; }
            if (h == 0) return -1;
            float[] f = new float[n];
            for (int i = 0; i < n; i++) {
                short s = (short) ((pcm[2 * i] & 0xff) | (pcm[2 * i + 1] << 8));
                f[i] = s / 32768f;
            }
            String r = Native.lidDetect(h, f, n,
                    bilingual() ? LANG_CODES[selIdx[0]] + "," + LANG_CODES[selIdx[1]] : "vi,en");
            if (r == null) return -1;
            String[] parts = r.split("\\|");
            float p = parts.length > 1 ? Float.parseFloat(parts[1]) : 0f;
            if (p < 0.60f) return -1;
            for (int i = 0; i < LANG_CODES.length; i++) {
                if (LANG_CODES[i].equalsIgnoreCase(parts[0])) return i;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private void finishQuick(String text, String err) {
        quickBusy = false;
        if (quickBtn != null) {
            quickBtn.setBackground(GlassUi.glassPill(this, false));
            quickBtn.setText("Dịch nhanh");
        }
        if (err != null || text == null || text.trim().isEmpty()) {
            status("Dịch nhanh lỗi: " + (err == null ? "không nghe rõ" : err));
            return;
        }
        // a quick result is a task of its own: save it to history right away
        TranscriptStore.Doc d = store.create("quick", "",
                bilingual() ? LANG_CODES[selIdx[0]] + "+" + LANG_CODES[selIdx[1]] : LANG_CODES[0]);
        synchronized (d) {
            d.segs.add(new TranscriptStore.Seg(text.trim(), 0, 0));
        }
        store.save(d);
        doc = d;
        synchronized (txtLock) {
            committed.setLength(0);
            committed.append(text.trim());
            partial = "";
        }
        render("", true);
        refreshTrUi();
        status("Đã dịch nhanh và lưu vào Lịch sử.");
    }

    private static byte[] wavFromPcm(byte[] pcm, int rate) {
        int len = pcm.length;
        ByteBuffer b = ByteBuffer.allocate(44 + len).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        b.putInt(36 + len);
        b.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        b.putInt(16);
        b.putShort((short) 1);
        b.putShort((short) 1);
        b.putInt(rate);
        b.putInt(rate * 2);
        b.putShort((short) 2);
        b.putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII));
        b.putInt(len);
        b.put(pcm);
        return b.array();
    }

    // ---------- export ----------

    private void exportDoc(TranscriptStore.Doc d, boolean srt) {
        if (d == null) {
            status("Chưa có văn bản để xuất.");
            return;
        }
        final String body;
        synchronized (d) {
            boolean bi = bilingualExport(d);
            body = srt ? TranscriptStore.toSrt(d, bi) : TranscriptStore.toTxt(d, bi);
        }
        if (body.trim().isEmpty()) {
            status("Chưa có văn bản để xuất.");
            return;
        }
        exportBody = body;
        String base = d.title == null ? "transcript" : d.title;
        base = base.replaceAll("[^\\p{L}\\p{N}_-]+", "_");
        if (base.length() > 40) base = base.substring(0, 40);
        if (base.isEmpty()) base = "transcript";
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TITLE, base + (srt ? ".srt" : ".txt"));
        startActivityForResult(i, srt ? REQ_SRT : REQ_TXT);
    }

    private void writeExport(Uri uri) {
        final String body = exportBody;
        if (body == null) return;
        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
            if (os == null) throw new IOException("openOutputStream returned null");
            os.write(body.getBytes(StandardCharsets.UTF_8));
            os.flush();
            status("Đã lưu file xuất.");
        } catch (Throwable t) {
            status("Lỗi lưu file: " + t);
        }
    }

    // ---------- history ----------

    private void showHistory() {
        if (busy) return;
        if (doc != null && !doc.segs.isEmpty()) store.save(doc);
        store.flush();
        final List<TranscriptStore.Doc> docs = store.list();
        if (docs.isEmpty()) {
            status("Chưa có task nào trong lịch sử.");
            return;
        }
        String[] labels = new String[docs.size()];
        for (int i = 0; i < docs.size(); i++) {
            TranscriptStore.Doc d = docs.get(i);
            String kind = "file".equals(d.source) ? "File" : "Ghi âm";
            String prev = TranscriptStore.previewOf(d, 34);
            labels[i] = d.title + " · " + (d.langs.isEmpty() ? "?" : d.langs) + " · " + kind
                    + " · " + TranscriptStore.fmtClock(d.duration) + "\n" + (prev.isEmpty() ? "(trống)" : prev);
        }
        new AlertDialog.Builder(this)
                .setTitle("Task cũ (" + docs.size() + ")")
                .setItems(labels, (dlg, which) -> showDocDialog(docs.get(which)))
                .setNegativeButton("Đóng", null)
                .show();
    }

    private void showDocDialog(final TranscriptStore.Doc d) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = GlassUi.dp(this, 16);
        box.setPadding(pad, GlassUi.dp(this, 8), pad, pad);

        TextView head = new TextView(this);
        head.setText(d.title + "\n" + d.langs + " · " + TranscriptStore.fmtClock(d.duration)
                + (d.segs.isEmpty() ? "" : " · " + d.segs.size() + " đoạn"));
        head.setTextSize(15f);
        head.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(head);

        ScrollView sv = new ScrollView(this);
        TextView body = new TextView(this);
        body.setText(TranscriptStore.textOf(d, bilingualExport(d)));
        body.setTextSize(14f);
        body.setTextIsSelectable(true);
        body.setPadding(0, GlassUi.dp(this, 8), 0, GlassUi.dp(this, 8));
        sv.addView(body);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 240));
        box.addView(sv, slp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button open = smallPill("Mở");
        Button et = smallPill("Xuất .txt");
        Button es = smallPill("Xuất .srt");
        Button del = smallPill("Xoá");
        row.addView(open, new LinearLayout.LayoutParams(0, GlassUi.dp(this, 42), 0.8f));
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 42), 1f);
        l1.leftMargin = GlassUi.dp(this, 6);
        row.addView(et, l1);
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 42), 1f);
        l2.leftMargin = GlassUi.dp(this, 6);
        row.addView(es, l2);
        LinearLayout.LayoutParams l3 = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 42), 0.8f);
        l3.leftMargin = GlassUi.dp(this, 6);
        row.addView(del, l3);
        box.addView(row);

        final AlertDialog dlg = new AlertDialog.Builder(this).setView(box)
                .setNegativeButton("Đóng", null).create();
        open.setOnClickListener(v -> { dlg.dismiss(); openDoc(d); });
        et.setOnClickListener(v -> { dlg.dismiss(); exportDoc(d, false); });
        es.setOnClickListener(v -> { dlg.dismiss(); exportDoc(d, true); });
        del.setOnClickListener(v -> {
            tm.forget(d);
            if (doc == d) tm.abortDoc(d);
            store.flush();
            store.delete(d.id);
            if (doc == d) {
                doc = null;
                synchronized (txtLock) { committed.setLength(0); partial = ""; }
                render("", true);
            }
            dlg.dismiss();
            status("Đã xoá task: " + d.title);
        });
        dlg.getWindow();
        dlg.show();
        // dim background / limit height on small screens
        if (dlg.getWindow() != null) {
            dlg.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
    }

    private void openDoc(TranscriptStore.Doc d) {
        if (busy) { status("Đang xử lý — không mở task khác lúc này."); return; }
        if (doc != null && doc != d) { store.save(doc); tm.abortDoc(doc); }
        doc = d;
        synchronized (txtLock) {
            committed.setLength(0);
            committed.append(TranscriptStore.textOf(d, false));
            partial = "";
        }
        partialTr = null;
        partialTrSeg = null;
        tm.enqueue(d);   // marks nothing by itself; drains pending segs if Dịch is on
        render("", true);
        refreshTrUi();
        status("Đã mở task: " + d.title);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        destroyed = true;
        recording = false;
        cancelled = true;
        paused = false;
        if (doc != null) store.save(doc);
        store.flush();
        tm.setListener(null);
        lidExec.shutdownNow();
        // If a record/file/language worker is still running it holds the models; that worker frees them
        // from its own finally block (releaseModelIfDestroyed) once it has released its handles.
        if (!busy) releaseModelIfDestroyed();
    }
}
