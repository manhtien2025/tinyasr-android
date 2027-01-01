package com.manhtien.tinyasr;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Persistent transcript storage: one text file per task (live recording or transcribed file) under
 * filesDir/transcripts. Every committed segment is written atomically (tmp + rename) right away, so
 * a kill mid-task keeps everything transcribed so far. Plain Java (no Android APIs) so the format,
 * text joining, translation state and TXT/SRT export are unit-tested on the host JVM.
 *
 * Format v2 (v1.4): header "TINYASR_TRANSCRIPT 2"; seg line:
 *   seg\t<id>\t<s>\t<e>\t<srcLang>\t<dstLang>\t<trState>\t<text>\t[tr]
 * Files written by v1.3 (header "TINYASR_TRANSCRIPT 1") are still parsed.
 */
final class TranscriptStore {

    static final String ST_PENDING = "PENDING";
    static final String ST_RUNNING = "RUNNING";
    static final String ST_DONE = "DONE";
    static final String ST_FAILED = "FAILED";
    static final String ST_OFF = "OFF";

    private static final AtomicLong SEG_SEQ = new AtomicLong();

    static final class Seg {
        final String id;          // stable per-document id, never the list index
        final String text;        // "\n" is a paragraph break
        final double s, e;        // seconds on the document timeline
        String srcLang = "";      // "vi" / "en" ...
        String dstLang = "";      // target language for this seg ("" = no translation wanted)
        String tr = null;         // translation, null/"" when none; only the first seg of a sentence group carries it
        String trState = ST_OFF;  // PENDING / RUNNING / DONE / FAILED / OFF

        Seg(String text, double s, double e) {
            this.id = newId();
            this.text = text;
            this.s = s;
            this.e = e;
        }

        Seg(String id, String text, double s, double e) {
            this.id = id;
            this.text = text;
            this.s = s;
            this.e = e;
        }

        boolean hasTr() { return tr != null && !tr.isEmpty(); }

        /** A real sentence piece (not a "\n" marker, not empty). */
        boolean translatable() {
            return text != null && !text.isEmpty() && !"\n".equals(text);
        }
    }

    static String newId() {
        return System.currentTimeMillis() + "-" + SEG_SEQ.incrementAndGet();
    }

    static final class Doc {
        String id = "", title = "", source = "", sourceName = "", langs = "";
        long created, updated;
        double duration;
        final List<Seg> segs = new ArrayList<>();

        /** Seg with the given id or null (called under synchronized(doc)). */
        Seg segById(String segId) {
            if (segId == null) return null;
            for (Seg g : segs) if (segId.equals(g.id)) return g;
            return null;
        }

        int countDone() {
            int n = 0;
            for (Seg g : segs) if (ST_DONE.equals(g.trState) && g.hasTr()) n++;
            return n;
        }

        int countTranslatable() {
            int n = 0;
            for (Seg g : segs) if (g.translatable()) n++;
            return n;
        }

        /** Number of sentence groups (= anchors): segs carrying a translation. */
        int translatedBlocks() { return countDone(); }

        boolean hasAnyTr() {
            for (Seg g : segs) if (g.hasTr()) return true;
            return false;
        }
    }

    static final String MAGIC1 = "TINYASR_TRANSCRIPT 1";
    static final String MAGIC = "TINYASR_TRANSCRIPT 2";
    private final File dir;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "transcript-save");
        t.setDaemon(true);
        return t;
    });

    TranscriptStore(File dir) {
        this.dir = dir;
        if (!dir.exists()) dir.mkdirs();
    }

    Doc create(String source, String sourceName, String langs) {
        Doc d = new Doc();
        long now = System.currentTimeMillis();
        d.created = now;
        d.updated = now;
        d.id = String.format(Locale.US, "%d-%04x", now, (int) (Math.random() * 0xFFFF));
        d.source = source;
        d.sourceName = sourceName == null ? "" : sourceName;
        d.langs = langs == null ? "" : langs;
        d.title = titleFor(d);
        return d;
    }

    /** "Ghi âm 01/01 11:46" for live, the original file name for file tasks. */
    static String titleFor(Doc d) {
        if (("file".equals(d.source) || "quick".equals(d.source)) && d.sourceName != null && !d.sourceName.isEmpty()) {
            return d.sourceName;
        }
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("dd/MM HH:mm", Locale.US);
        return ("quick".equals(d.source) ? "Dịch nhanh " : "Ghi âm ") + f.format(new java.util.Date(d.created));
    }

    // ---------- persistence ----------

    /** Serialize under the doc's monitor so a concurrent append can't tear the snapshot. */
    void save(Doc d) {
        final String body;
        synchronized (d) {
            d.updated = System.currentTimeMillis();
            if (d.title == null || d.title.isEmpty()) d.title = titleFor(d);
            body = serialize(d);
        }
        final File f = fileFor(d.id);
        writer.submit(() -> writeAtomic(f, body));
    }

    /** Block until queued writes are on disk (tests, export, onDestroy). */
    void flush() {
        try {
            writer.submit(() -> { }).get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {}
    }

    void shutdown() { writer.shutdown(); }

    File fileFor(String id) { return new File(dir, id + ".txt"); }

    private static void writeAtomic(File f, String body) {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (OutputStream os = new FileOutputStream(tmp)) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            return;
        }
        if (!tmp.renameTo(f)) tmp.delete();
    }

    List<Doc> list() {
        File[] fs = dir.listFiles((d, n) -> n.endsWith(".txt"));
        List<Doc> out = new ArrayList<>();
        if (fs != null) for (File f : fs) {
            try {
                Doc d = parse(readAll(f));
                if (d.id == null || d.id.isEmpty()) d.id = f.getName().replace(".txt", "");
                out.add(d);
            } catch (Exception ignored) {}
        }
        Collections.sort(out, (a, b) -> Long.compare(b.created, a.created));
        return out;
    }

    Doc load(String id) throws IOException { return parse(readAll(fileFor(id))); }

    void delete(String id) { fileFor(id).delete(); }

    private static String readAll(File f) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    // ---------- translation state helpers (mutate under synchronized(doc), then save) ----------

    /**
     * Apply a translation result to one seg by id. Returns false when the seg no longer exists
     * (e.g. wiped by a live "replace") so a late result can never land on the wrong sentence.
     * Mutates under the doc monitor and saves the whole doc through the single writer.
     */
    boolean updateTranslation(Doc d, String segId, String tr, String state) {
        boolean found = false;
        synchronized (d) {
            Seg g = d.segById(segId);
            if (g != null) {
                g.tr = (tr == null || tr.isEmpty()) ? null : tr;
                g.trState = validState(state, g.tr != null);
                found = true;
            }
            if (found) save(d);
        }
        return found;
    }

    /** Apply a whole sentence group: the first seg carries `tr`, all segs go to `state`. */
    void updateTranslationGroup(Doc d, List<String> segIds, String tr, String state) {
        if (segIds == null || segIds.isEmpty()) return;
        synchronized (d) {
            boolean touched = false;
            for (int i = 0; i < segIds.size(); i++) {
                Seg g = d.segById(segIds.get(i));
                if (g == null) continue;
                if (i == 0) g.tr = (tr == null || tr.isEmpty()) ? null : tr;
                g.trState = validState(state, i == 0 && g.tr != null);
                touched = true;
            }
            if (touched) save(d);
        }
    }

    /**
     * Enable translation for an existing doc: every sentence seg that has no usable translation
     * yet (OFF/FAILED/#) becomes PENDING. Segs already DONE are left alone. Returns count queued.
     */
    int markPending(Doc d) {
        int n = 0;
        synchronized (d) {
            for (Seg g : d.segs) {
                if (!g.translatable()) continue;
                if (g.hasTr()) continue;
                g.trState = ST_PENDING;
                n++;
            }
            if (n > 0) save(d);
        }
        return n;
    }

    /** Disable translation: drop queued work but keep finished translations. */
    void markOff(Doc d) {
        synchronized (d) {
            for (Seg g : d.segs) {
                if (ST_PENDING.equals(g.trState) || ST_RUNNING.equals(g.trState)) {
                    g.trState = g.hasTr() ? ST_DONE : ST_OFF;
                }
            }
            save(d);
        }
    }

    /** After a process kill, segs left RUNNING never finish: make them PENDING again. */
    int resetRunning(Doc d) {
        int n = 0;
        synchronized (d) {
            for (Seg g : d.segs) {
                if (ST_RUNNING.equals(g.trState)) { g.trState = ST_PENDING; n++; }
            }
            if (n > 0) save(d);
        }
        return n;
    }

    static String validState(String s, boolean hasTr) {
        if (ST_PENDING.equals(s) || ST_RUNNING.equals(s) || ST_DONE.equals(s)
                || ST_FAILED.equals(s) || ST_OFF.equals(s)) return s;
        return hasTr ? ST_DONE : ST_OFF;
    }

    // ---------- text format (tab separated, tabs/newlines/backslashes escaped) ----------

    static String escape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '\t': sb.append("\\t"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    static String unescape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 't') sb.append('\t');
                else if (n == 'n') sb.append('\n');
                else if (n == 'r') sb.append('\r');
                else if (n == '\\') sb.append('\\');
                else sb.append('\\').append(n);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static String serialize(Doc d) {
        StringBuilder sb = new StringBuilder(512);
        sb.append(MAGIC).append('\n');
        sb.append("id\t").append(d.id).append('\n');
        sb.append("title\t").append(escape(d.title)).append('\n');
        sb.append("created\t").append(d.created).append('\n');
        sb.append("updated\t").append(d.updated).append('\n');
        sb.append("duration\t").append(String.format(Locale.US, "%.3f", d.duration)).append('\n');
        sb.append("langs\t").append(escape(d.langs)).append('\n');
        sb.append("source\t").append(escape(d.source)).append('\n');
        sb.append("source_name\t").append(escape(d.sourceName)).append('\n');
        for (Seg s : d.segs) {
            sb.append("seg\t")
              .append(s.id == null ? "" : s.id).append('\t')
              .append(String.format(Locale.US, "%.3f", s.s)).append('\t')
              .append(String.format(Locale.US, "%.3f", s.e)).append('\t')
              .append(s.srcLang == null ? "" : s.srcLang).append('\t')
              .append(s.dstLang == null ? "" : s.dstLang).append('\t')
              .append(s.trState == null ? ST_OFF : s.trState).append('\t')
              .append(escape(s.text)).append('\t')
              .append(escape(s.tr))
              .append('\n');
        }
        return sb.toString();
    }

    static Doc parse(String body) {
        String[] lines = body.split("\n");
        if (lines.length == 0) throw new IllegalArgumentException("not a tinyasr transcript");
        String head = lines[0].trim();
        boolean v1;
        if (MAGIC.equals(head)) v1 = false;
        else if (MAGIC1.equals(head)) v1 = true;
        else throw new IllegalArgumentException("not a tinyasr transcript");
        Doc d = new Doc();
        int seq = 0;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
            if (v1) {
                String[] f = line.split("\t", 4);
                switch (f[0]) {
                    case "id": d.id = f[1]; break;
                    case "title": d.title = unescape(f.length > 1 ? f[1] : ""); break;
                    case "created": d.created = Long.parseLong(f[1]); break;
                    case "updated": d.updated = Long.parseLong(f[1]); break;
                    case "duration": d.duration = Double.parseDouble(f[1]); break;
                    case "langs": d.langs = unescape(f.length > 1 ? f[1] : ""); break;
                    case "source": d.source = unescape(f.length > 1 ? f[1] : ""); break;
                    case "source_name": d.sourceName = unescape(f.length > 1 ? f[1] : ""); break;
                    case "seg":
                        if (f.length < 3) break;
                        String text = f.length == 4 ? unescape(f[3]) : "";
                        Seg g1 = new Seg("s" + (seq++), text,
                                Double.parseDouble(f[1]), Double.parseDouble(f[2]));
                        g1.trState = ST_OFF;   // v1.3 files carry no translations
                        d.segs.add(g1);
                        break;
                    default: break;
                }
            } else {
                String[] f = line.split("\t", 9);
                switch (f[0]) {
                    case "id": d.id = f.length > 1 ? f[1] : ""; break;
                    case "title": d.title = unescape(f.length > 1 ? f[1] : ""); break;
                    case "created": d.created = parseLong(f.length > 1 ? f[1] : "", 0); break;
                    case "updated": d.updated = parseLong(f.length > 1 ? f[1] : "", 0); break;
                    case "duration": d.duration = parseDouble(f.length > 1 ? f[1] : "", 0); break;
                    case "langs": d.langs = unescape(f.length > 1 ? f[1] : ""); break;
                    case "source": d.source = unescape(f.length > 1 ? f[1] : ""); break;
                    case "source_name": d.sourceName = unescape(f.length > 1 ? f[1] : ""); break;
                    case "seg":
                        if (f.length < 4) break;
                        String id = f.length > 1 && !f[1].isEmpty() ? f[1] : ("s" + (seq++));
                        double s = parseDouble(f.length > 2 ? f[2] : "", 0);
                        double e = parseDouble(f.length > 3 ? f[3] : "", 0);
                        Seg g = new Seg(id, f.length > 7 ? unescape(f[7]) : "", s, e);
                        g.srcLang = f.length > 4 ? f[4] : "";
                        g.dstLang = f.length > 5 ? f[5] : "";
                        g.tr = f.length > 8 && !f[8].isEmpty() ? unescape(f[8]) : null;
                        g.trState = validState(f.length > 6 ? f[6] : "", g.tr != null);
                        d.segs.add(g);
                        break;
                    default: break;
                }
            }
        }
        return d;
    }

    private static long parseLong(String s, long def) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return def; }
    }

    private static double parseDouble(String s, double def) {
        try { return Double.parseDouble(s.trim()); } catch (Exception e) { return def; }
    }

    // ---------- derived text ----------

    /** Plain text of the document: segments joined, "\n" segments as forced line breaks. */
    static String textOf(List<Seg> segs) {
        StringBuilder sb = new StringBuilder();
        for (Seg s : segs) {
            if (s.text == null || s.text.isEmpty()) continue;
            if (s.text.equals("\n")) {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                continue;
            }
            if (sb.length() > 0) {
                char last = sb.charAt(sb.length() - 1);
                if (last != '\n' && last != ' ') sb.append(' ');
            }
            sb.append(s.text.trim());
        }
        return sb.toString();
    }

    /** Plain text, optionally with the translation under each translated sentence (toggled view). */
    static String textOf(Doc d, boolean bilingual) {
        if (!bilingual || !d.hasAnyTr()) return textOf(d.segs);
        StringBuilder sb = new StringBuilder();
        StringBuilder orig = new StringBuilder();
        for (Seg g : d.segs) {
            if (g.text == null || g.text.isEmpty()) continue;
            if ("\n".equals(g.text)) {
                flushBlock(sb, orig, null);
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                continue;
            }
            appendWord(orig, g.text);
            if (g.hasTr()) flushBlock(sb, orig, g.tr);
        }
        flushBlock(sb, orig, null);
        return sb.toString().trim().length() == 0 ? "" : sb.toString().replaceAll("\\n{3,}", "\n\n").trim();
    }

    private static void appendWord(StringBuilder sb, String w) {
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n' && sb.charAt(sb.length() - 1) != ' ') sb.append(' ');
        sb.append(w.trim());
    }

    private static void flushBlock(StringBuilder sb, StringBuilder orig, String tr) {
        if (orig.length() == 0) { if (tr != null) sb.append(tr).append('\n'); return; }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
        sb.append(orig).append('\n');
        if (tr != null && !tr.isEmpty()) sb.append(tr).append('\n');
        orig.setLength(0);
    }

    /** One-line preview for list rows. */
    static String previewOf(Doc d, int max) {
        String t = textOf(d.segs).replace('\n', ' ').replaceAll(" {2,}", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    static String fmtClock(double sec) {
        if (sec < 0) sec = 0;
        int t = (int) Math.round(sec);
        return String.format(Locale.US, "%02d:%02d", t / 60, t % 60);
    }

    // ---------- export ----------

    /** Plain .txt body (always newline terminated). */
    static String toTxt(Doc d, boolean bilingual) {
        String t = bilingual && d.hasAnyTr() ? textOf(d, true) : textOf(d.segs);
        if (t.isEmpty()) return "";
        return t.endsWith("\n") ? t : t + "\n";
    }

    static String srtTime(double sec) {
        long ms = Math.max(0, Math.round(sec * 1000));
        return String.format(Locale.US, "%02d:%02d:%02d,%03d",
                ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60, ms % 1000);
    }

    /** SubRip cues from timed segments; untimed/blank/newline segments are skipped. */
    static String toSrt(Doc d) { return toSrt(d, false); }

    /**
     * SubRip export. Bilingual mode groups the word-level segs of one translated sentence into a
     * single cue (span = first..last seg of the group) with the translation on a second line.
     */
    static String toSrt(Doc d, boolean bilingual) {
        if (!bilingual || !d.hasAnyTr()) return toSrtPlain(d);
        StringBuilder sb = new StringBuilder();
        int idx = 1;
        StringBuilder groupText = new StringBuilder();
        StringBuilder groupTr = null;
        double gs = 0, ge = 0;
        boolean open = false;
        for (Seg s : d.segs) {
            if (s.text == null || s.text.isEmpty() || "\n".equals(s.text)) continue;
            if (s.e <= s.s) {
                if (open) { appendWord(groupText, s.text); if (s.hasTr()) groupTr = new StringBuilder(s.tr); }
                continue;
            }
            if (s.hasTr()) {
                if (open && groupText.length() > 0) {
                    idx = emitCue(sb, idx, gs, ge, groupText.toString(), groupTr == null ? null : groupTr.toString());
                }
                open = true; gs = s.s; ge = s.e; groupText.setLength(0); groupTr = null;
                appendWord(groupText, s.text);
                groupTr = new StringBuilder(s.tr);
            } else if (open) {
                appendWord(groupText, s.text);
                ge = Math.max(ge, s.e);
            } else {
                open = true; gs = s.s; ge = s.e; groupText.setLength(0); groupTr = null;
                appendWord(groupText, s.text);
            }
        }
        if (open && groupText.length() > 0) {
            emitCue(sb, idx, gs, ge, groupText.toString(), groupTr == null ? null : groupTr.toString());
        }
        return sb.toString();
    }

    private static int emitCue(StringBuilder sb, int idx, double s, double e, String text, String tr) {
        if (e <= s) e = s + 0.1;
        sb.append(idx).append('\n')
          .append(srtTime(s)).append(" --> ").append(srtTime(e)).append('\n')
          .append(cleanCue(text)).append('\n');
        if (tr != null && !tr.trim().isEmpty()) sb.append(cleanCue(tr)).append('\n');
        sb.append('\n');
        return idx + 1;
    }

    private static String cleanCue(String t) {
        return t.trim().replaceAll(" ([,.!?;:…])", "$1");
    }

    private static String toSrtPlain(Doc d) {
        StringBuilder sb = new StringBuilder();
        int idx = 1;
        for (Seg s : d.segs) {
            if (s.text == null || s.text.isEmpty() || s.text.equals("\n")) continue;
            if (s.e <= s.s) continue;
            idx = emitCue(sb, idx, s.s, s.e, s.text, null);
        }
        return sb.toString();
    }
}
