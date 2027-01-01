package com.manhtien.tinyasr;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * App-scope translation scheduler (lives in TinyApp so work continues while MainActivity is
 * destroyed): owns the gemma-4-E2B model file, loads it once on GPU/CPU, then drains PENDING
 * sentences of every doc handed to it, one at a time. Persists every result through
 * TranscriptStore and tells the UI via its listener.
 */
final class TranslateManager {

    interface Listener {
        /** Engine state changed (loading / ready / error / model present or not). */
        void onEngineChanged();
        /** A doc got translated text (or a state change). Called on the main thread. */
        void onDocChanged(TranscriptStore.Doc d);
        /** Streaming partial for the sentence currently in the model. main thread. */
        void onPartial(TranscriptStore.Doc d, String firstSegId, String soFar);
    }

    interface CopyCb { void onProgress(int pct); void onDone(boolean ok, String err); }
    interface AudioCb { void onResult(String text, String err); }

    static final String ST_MISSING = "missing";
    static final String ST_LOADING = "loading";
    static final String ST_READY = "ready";
    static final String ST_ERROR = "error";

    static final String MODEL_NAME = "gemma-4-E2B-it.litertlm";
    private static final long MIN_MODEL_BYTES = 50L * 1024 * 1024;

    private final Context ctx;
    private final TranscriptStore store;
    private final TranslateEngine engine = new TranslateEngine();
    private final Object engineLock = new Object();
    private final Object lock = new Object();
    private final Set<TranscriptStore.Doc> docs = new LinkedHashSet<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;

    private volatile Listener listener;
    private volatile boolean enabled;
    private volatile String state = ST_MISSING;
    private volatile boolean abortActive;
    private volatile TranscriptStore.Doc activeDoc;
    private volatile String activeSegId;
    private Thread worker;
    private boolean workerStarted;

    TranslateManager(Context ctx, TranscriptStore store) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.prefs = this.ctx.getSharedPreferences("translate", Context.MODE_PRIVATE);
        this.enabled = prefs.getBoolean("enabled", false);
        File m = modelFile();
        if (m.isFile() && m.length() >= MIN_MODEL_BYTES) state = ST_MISSING; // present but not loaded
        else state = ST_MISSING;
    }

    // ---------- model file ----------

    File modelDir() {
        File d = new File(ctx.getFilesDir(), "models");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    File modelFile() { return new File(modelDir(), MODEL_NAME); }

    boolean hasModel() {
        File m = modelFile();
        return m.isFile() && m.length() >= MIN_MODEL_BYTES;
    }

    long modelBytes() {
        File m = modelFile();
        return m.isFile() ? m.length() : 0;
    }

    /** Copy a user-picked .litertlm into private storage (progress in percent), then load it. */
    void importModel(Uri uri, CopyCb cb) {
        new Thread(() -> {
            File tmp = new File(modelDir(), MODEL_NAME + ".part");
            try (InputStream in = ((ContentResolver) ctx.getContentResolver()).openInputStream(uri);
                 OutputStream out = new FileOutputStream(tmp)) {
                if (in == null) throw new IllegalStateException("không mở được file");
                byte[] buf = new byte[1 << 20];
                long total = -1;
                int n;
                long done = 0;
                int lastPct = -1;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done += n;
                    if (total <= 0) total = contentSize(uri);
                    if (total > 0) {
                        int pct = (int) Math.min(100, done * 100 / total);
                        if (pct != lastPct) { lastPct = pct; cb.onProgress(pct); }
                    }
                }
                out.flush();
            } catch (Throwable t) {
                tmp.delete();
                cb.onDone(false, String.valueOf(t.getMessage()));
                return;
            }
            if (tmp.length() < MIN_MODEL_BYTES) {
                tmp.delete();
                cb.onDone(false, "file quá nhỏ (" + (tmp.length() / (1024 * 1024)) + " MB), không phải model .litertlm?");
                return;
            }
            File dst = modelFile();
            dst.delete();
            if (!tmp.renameTo(dst)) {
                tmp.delete();
                cb.onDone(false, "không lưu được model");
                return;
            }
            cb.onDone(true, null);
            if (enabled) ensureLoaded();
        }, "model-copy").start();
    }

    private long contentSize(Uri uri) {
        try (android.database.Cursor c = ctx.getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    void deleteModel() {
        synchronized (lock) {
            enabled = false;
            prefs.edit().putBoolean("enabled", false).apply();
            abortActive = true;
            docs.clear();
        }
        engine.cancelCurrent();
        Thread t = new Thread(() -> {
            synchronized (engineLock) { engine.close(); }
            modelFile().delete();
            new File(modelDir(), MODEL_NAME + ".part").delete();
            setState(ST_MISSING);
            notifyEngine();
        }, "model-delete");
        t.start();
    }

    // ---------- engine lifecycle ----------

    void setListener(Listener l) { listener = l; }

    String state() { return state; }

    boolean enabled() { return enabled; }

    String backend() { return engine.backendName(); }

    String lastError() { return engine.lastError(); }

    private void setState(String s) { state = s; }

    /** Load the model if present and not loaded yet. Safe to call from onResume. */
    void ensureLoaded() {
        if (!hasModel()) {
            setState(ST_MISSING);
            notifyEngine();
            return;
        }
        synchronized (lock) {
            if (ST_LOADING.equals(state) || ST_READY.equals(state)) return;
            setState(ST_LOADING);
        }
        notifyEngine();
        new Thread(() -> {
            boolean ok;
            synchronized (engineLock) {
                ok = engine.load(modelFile().getAbsolutePath(), new File(ctx.getCacheDir(), "litertlm"));
                setState(ok ? ST_READY : ST_ERROR);
            }
            notifyEngine();
            if (ok) startWorker();
        }, "model-load").start();
    }

    /** UI called "Dịch: Tắt/Bật". Persists the choice; marks docs pending is the caller's job. */
    void setEnabled(boolean on) {
        synchronized (lock) {
            enabled = on;
            prefs.edit().putBoolean("enabled", on).apply();
            if (!on) {
                abortActive = true;
                docs.clear();          // drop queued docs (finished work is kept in files)
            } else {
                abortActive = false;
            }
        }
        if (!on) engine.cancelCurrent();
        if (on) {
            if (!hasModel()) { setState(ST_MISSING); notifyEngine(); }
            else { ensureLoaded(); }
        }
        notifyEngine();
    }

    void resetEngineError() {
        synchronized (lock) {
            if (ST_ERROR.equals(state)) setState(ST_MISSING);
        }
        ensureLoaded();
    }

    // ---------- doc queue ----------

    /** Hand a doc to the scheduler: any PENDING segments will be translated in order. */
    void enqueue(TranscriptStore.Doc d) {
        if (d == null) return;
        store.resetRunning(d);
        synchronized (lock) {
            docs.add(d);
            abortActive = false;
            lock.notifyAll();
        }
        if (enabled) {
            if (state == ST_READY) startWorker();
            else ensureLoaded();
        }
    }

    void forget(TranscriptStore.Doc d) {
        if (d == null) return;
        synchronized (lock) {
            docs.remove(d);
            if (activeDoc == d) abortActive = true;
        }
    }

    /**
     * Abort the in-flight sentence (its segs go back to PENDING) and drop the queued docs.
     * Used when a task is wiped or replaced.
     */
    void abortDoc(TranscriptStore.Doc d) {
        if (d == null) return;
        synchronized (lock) {
            docs.remove(d);
            if (activeDoc == d) abortActive = true;
        }
        engine.cancelCurrent();
    }

    private void startWorker() {
        synchronized (lock) {
            if (workerStarted) return;
            workerStarted = true;
            worker = new Thread(this::loop, "translate-worker");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void loop() {
        for (;;) {
            Unit u = null;
            synchronized (lock) {
                if (abortActive) abortActive = false;
                if (!enabled || !ST_READY.equals(state) || docs.isEmpty()) {
                    try { lock.wait(400); } catch (InterruptedException e) { return; }
                    continue;
                }
                for (TranscriptStore.Doc d : new ArrayList<>(docs)) {
                    u = nextUnit(d);
                    if (u != null) break;
                    docs.remove(d);   // nothing left to do for this doc
                }
                if (u == null) continue;
                activeDoc = u.doc;
                activeSegId = u.firstSegId;
            }
            runUnit(u);
            TranscriptStore.Doc d = u.doc;
            synchronized (lock) {
                activeDoc = null;
                activeSegId = null;
            }
            notifyDoc(d);
        }
    }

    /** One sentence group: the first PENDING seg plus the following PENDING segs of that sentence. */
    private static final class Unit {
        TranscriptStore.Doc doc;
        String firstSegId, srcLang, dstLang, text;
        List<String> ids;
    }

    private Unit nextUnit(TranscriptStore.Doc d) {
        synchronized (d) {
            int n = d.segs.size();
            for (int i = 0; i < n; i++) {
                TranscriptStore.Seg g = d.segs.get(i);
                if (!g.translatable()) continue;
                if (!TranscriptStore.ST_PENDING.equals(g.trState)) continue;
                if (g.dstLang == null || g.dstLang.isEmpty()) continue;
                Unit u = new Unit();
                u.doc = d;
                u.firstSegId = g.id;
                u.srcLang = g.srcLang == null ? "" : g.srcLang;
                u.dstLang = g.dstLang;
                u.ids = new ArrayList<>();
                StringBuilder text = new StringBuilder();
                List<TranscriptStore.Seg> group = new ArrayList<>();
                int j = i;
                while (j < n && group.size() < 24) {
                    TranscriptStore.Seg s = d.segs.get(j);
                    if (j != i) {
                        if (!s.translatable()) break;
                        if (!TranscriptStore.ST_PENDING.equals(s.trState)) break;
                        if (s.dstLang == null || !s.dstLang.equals(u.dstLang)) break;
                        if (s.srcLang != null && !s.srcLang.isEmpty() && !s.srcLang.equals(u.srcLang)) break;
                    }
                    group.add(s);
                    u.ids.add(s.id);
                    String piece = s.text.trim();
                    if (text.length() > 0 && !(isCjkChar(text.charAt(text.length() - 1))
                            || (piece.length() > 0 && isCjkChar(piece.charAt(0))))) text.append(' ');
                    text.append(piece);
                    if (endsSentence(text) || text.length() >= 240) break;
                    j++;
                }
                u.text = text.toString();
                if (u.text.trim().isEmpty()) continue;
                for (TranscriptStore.Seg s : group) s.trState = TranscriptStore.ST_RUNNING;
                store.save(d);
                return u;
            }
        }
        return null;
    }

    /** Han, kana, hangul, CJK punctuation: run together with no space. */
    private static boolean isCjkChar(char c) {
        return (c >= 0x3000 && c <= 0x9FFF) || (c >= 0xAC00 && c <= 0xD7AF)
                || (c >= 0xF900 && c <= 0xFAFF) || (c >= 0xFF00 && c <= 0xFFEF);
    }

    private static boolean endsSentence(CharSequence s) {
        for (int i = s.length() - 1; i >= 0; i--) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) continue;
            return c == '.' || c == '!' || c == '?' || c == '…' || c == '。' || c == '？' || c == '！';
        }
        return false;
    }

    private void runUnit(final Unit u) {
        final boolean[] cancelled = {false};
        TranslateEngine.Cancel cancel = () -> {
            if (abortActive || !enabled) cancelled[0] = true;
            return cancelled[0];
        };
        try {
            String tr = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    synchronized (engineLock) {
                        if (!enabled || abortActive) throw new TranslateEngine.Cancelled();
                        tr = engine.translate(u.text, u.srcLang, u.dstLang, cancel, soFar -> {
                            Listener l = listener;
                            if (l != null) ui.post(() -> l.onPartial(u.doc, u.firstSegId, soFar));
                        });
                    }
                    break;
                } catch (Throwable t) {
                    // GPU engine may initialize fine and only fail on first use (e.g. no OpenCL):
                    // reopen the model on CPU and retry the same sentence once.
                    if (attempt == 0 && "GPU".equals(engine.backendName())
                            && TranslateEngine.isGpuUnavailable(t)) {
                        boolean ok;
                        synchronized (engineLock) { ok = engine.useCpuOnly(); }
                        if (ok) { notifyEngine(); continue; }
                    }
                    throw t;
                }
            }
            if (tr == null || tr.trim().isEmpty()) throw new IllegalStateException("bản dịch rỗng");
            synchronized (lock) {
                if (!enabled) throw new TranslateEngine.Cancelled();
            }
            store.updateTranslationGroup(u.doc, u.ids, tr.trim(), TranscriptStore.ST_DONE);
        } catch (TranslateEngine.Cancelled c) {
            // interrupted by wipe/toggle: nothing was written for the group, put it back in queue
            synchronized (u.doc) {
                for (String id : u.ids) {
                    TranscriptStore.Seg g = u.doc.segById(id);
                    if (g != null && TranscriptStore.ST_RUNNING.equals(g.trState))
                        g.trState = enabled ? TranscriptStore.ST_PENDING : TranscriptStore.ST_OFF;
                }
                store.save(u.doc);
            }
        } catch (Throwable t) {
            store.updateTranslationGroup(u.doc, u.ids, null, TranscriptStore.ST_FAILED);
        }
    }

    /** Translate a short WAV with the already-loaded model (Quick Translate). Serialized on the engine. */
    void translateAudio(final byte[] wav, final String srcCode, final String dstCode, final AudioCb cb) {
        if (!ST_READY.equals(state)) { cb.onResult(null, "model chưa sẵn sàng"); return; }
        new Thread(() -> {
            try {
                String out = null;
                for (int attempt = 0; attempt < 2; attempt++) {
                    try {
                        synchronized (engineLock) {
                            out = engine.translateAudio(wav, srcCode, dstCode, "", null, null);
                        }
                        break;
                    } catch (Throwable t) {
                        if (attempt == 0 && "GPU".equals(engine.backendName())
                                && TranslateEngine.isGpuUnavailable(t)) {
                            boolean ok;
                            synchronized (engineLock) { ok = engine.useCpuOnly(); }
                            if (ok) { notifyEngine(); continue; }
                        }
                        throw t;
                    }
                }
                if (out == null || out.trim().isEmpty()) cb.onResult(null, "không nghe rõ");
                else cb.onResult(out.trim(), null);
            } catch (Throwable t) {
                cb.onResult(null, String.valueOf(t.getMessage()));
            }
        }, "quick-translate").start();
    }

    // ---------- notifications ----------

    private void notifyEngine() {
        Listener l = listener;
        if (l != null) ui.post(l::onEngineChanged);
    }

    private void notifyDoc(TranscriptStore.Doc d) {
        Listener l = listener;
        if (l != null) ui.post(() -> l.onDocChanged(d));
    }

    /** Is there anything left to translate in this doc? (called on UI thread) */
    static boolean hasPending(TranscriptStore.Doc d) {
        synchronized (d) {
            for (TranscriptStore.Seg g : d.segs) {
                if (g.translatable() && (TranscriptStore.ST_PENDING.equals(g.trState)
                        || TranscriptStore.ST_RUNNING.equals(g.trState))) return true;
            }
        }
        return false;
    }

    static int countFailed(TranscriptStore.Doc d) {
        int n = 0;
        synchronized (d) {
            for (TranscriptStore.Seg g : d.segs) {
                if (g.translatable() && TranscriptStore.ST_FAILED.equals(g.trState)) n++;
            }
        }
        return n;
    }
}
