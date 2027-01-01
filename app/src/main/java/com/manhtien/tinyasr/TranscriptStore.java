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
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Persistent transcript storage: one text file per task (live recording or transcribed file) under
 * filesDir/transcripts. Every committed segment is written atomically (tmp + rename) right away, so
 * a kill mid-task keeps everything transcribed so far. Plain Java (no Android APIs) so the format,
 * text joining and SRT export are unit-tested on the host JVM.
 */
final class TranscriptStore {

    static final class Seg {
        final String text;   // "\\n" is a paragraph break
        final double s, e;   // seconds on the document timeline

        Seg(String text, double s, double e) { this.text = text; this.s = s; this.e = e; }
    }

    static final class Doc {
        String id = "", title = "", source = "", sourceName = "", langs = "";
        long created, updated;
        double duration;
        final List<Seg> segs = new ArrayList<>();
    }

    private static final String MAGIC = "TINYASR_TRANSCRIPT 1";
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
        if ("file".equals(d.source) && d.sourceName != null && !d.sourceName.isEmpty()) return d.sourceName;
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("dd/MM HH:mm", Locale.US);
        return "Ghi âm " + f.format(new java.util.Date(d.created));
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
            try { out.add(parse(readAll(f))); } catch (Exception ignored) {}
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

    // ---------- text format (tab separated, tabs/newlines/backslashes escaped) ----------

    static String escape(String s) {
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
            sb.append("seg\t").append(String.format(Locale.US, "%.3f\t%.3f\t", s.s, s.e))
              .append(escape(s.text)).append('\n');
        }
        return sb.toString();
    }

    static Doc parse(String body) {
        String[] lines = body.split("\n");
        if (lines.length == 0 || !MAGIC.equals(lines[0].trim())) throw new IllegalArgumentException("not a tinyasr transcript");
        Doc d = new Doc();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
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
                    if (f.length == 4) {
                        d.segs.add(new Seg(unescape(f[3]), Double.parseDouble(f[1]), Double.parseDouble(f[2])));
                    } else {
                        // empty text segment
                        d.segs.add(new Seg("", Double.parseDouble(f[1]), Double.parseDouble(f[2])));
                    }
                    break;
                default: break;
            }
        }
        return d;
    }

    // ---------- derived text ----------

    /** Plain text of the document: segments joined, "\\n" segments as forced line breaks. */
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

    // ---------- SRT export ----------

    static String srtTime(double sec) {
        long ms = Math.max(0, Math.round(sec * 1000));
        return String.format(Locale.US, "%02d:%02d:%02d,%03d",
                ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60, ms % 1000);
    }

    /** SubRip cues from timed segments; untimed/blank/newline segments are skipped. */
    static String toSrt(Doc d) {
        StringBuilder sb = new StringBuilder();
        int idx = 1;
        for (Seg s : d.segs) {
            if (s.text == null || s.text.isEmpty() || s.text.equals("\n")) continue;
            if (s.e <= s.s) continue;
            sb.append(idx++).append('\n')
              .append(srtTime(s.s)).append(" --> ").append(srtTime(s.e)).append('\n')
              .append(s.text.trim().replaceAll(" ([,.!?;:…])", "$1")).append("\n\n");
        }
        return sb.toString();
    }
}
