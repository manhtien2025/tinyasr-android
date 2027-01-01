package com.manhtien.tinyasr;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

public class TranscriptStoreTest {
    static int fails = 0;
    static void check(boolean ok, String msg) {
        if (!ok) { fails++; System.out.println("FAIL " + msg); } else System.out.println("ok " + msg);
    }
    public static void main(String[] args) throws Exception {
        // --- textOf joining ---
        List<TranscriptStore.Seg> segs = new ArrayList<>();
        segs.add(new TranscriptStore.Seg("Xin chào.", 0.5, 1.2));
        segs.add(new TranscriptStore.Seg("Hôm nay trời đẹp", 1.4, 3.0));
        segs.add(new TranscriptStore.Seg("\n", 0, 0));
        segs.add(new TranscriptStore.Seg("Second paragraph", 4.0, 5.5));
        String txt = TranscriptStore.textOf(segs);
        check(txt.equals("Xin chào. Hôm nay trời đẹp\nSecond paragraph"), "textOf joins with space and honors newline seg: " + txt);

        // --- preview / clocks ---
        check(TranscriptStore.fmtClock(65.4).equals("01:05"), "fmtClock 65.4s");
        check(TranscriptStore.srtTime(3723.456).equals("01:02:03,456"), "srtTime 3723.456");

        // --- SRT ---
        TranscriptStore.Doc d = new TranscriptStore.Doc();
        d.id = "x"; d.title = "Test"; d.created = 1; d.updated = 1; d.langs = "vi"; d.source = "file";
        d.segs.addAll(segs);
        String srt = TranscriptStore.toSrt(d);
        check(srt.contains("1\n00:00:00,500 --> 00:00:01,200\nXin chào.\n\n"), "srt cue 1");
        check(srt.contains("2\n00:00:01,400 --> 00:00:03,000\nHôm nay trời đẹp\n\n"), "srt cue 2");
        check(srt.contains("3\n00:00:04,000 --> 00:00:05,500\nSecond paragraph"), "srt cue 3 skips newline seg");
        // untimed segs are skipped in SRT
        TranscriptStore.Doc d2 = new TranscriptStore.Doc();
        d2.id = "y"; d2.segs.add(new TranscriptStore.Seg("no timing", 0, 0));
        check(TranscriptStore.toSrt(d2).isEmpty(), "srt skips untimed segs");

        // --- serialize / parse roundtrip with special chars ---
        TranscriptStore.Doc r = new TranscriptStore.Doc();
        r.id = "123-abc"; r.title = "Ghi âm\tđặc biệt\\x"; r.created = 1234567890L; r.updated = 1234567999L;
        r.duration = 42.125; r.langs = "Song ngữ Việt–Anh"; r.source = "file"; r.sourceName = "a b\nc.mp3";
        r.segs.add(new TranscriptStore.Seg("tab\there", 1.0, 2.0));
        r.segs.add(new TranscriptStore.Seg("back\\slash", 2.0, 3.0));
        String body = TranscriptStore.serialize(r);
        TranscriptStore.Doc p = TranscriptStore.parse(body);
        check(p.id.equals(r.id), "roundtrip id");
        check(p.title.equals(r.title), "roundtrip title escaping");
        check(p.sourceName.equals(r.sourceName), "roundtrip sourceName newline escaping");
        check(p.duration == r.duration, "roundtrip duration");
        check(p.segs.size() == 2, "roundtrip segs count");
        check(p.segs.get(0).text.equals("tab\there") && p.segs.get(0).s == 1.0 && p.segs.get(0).e == 2.0, "roundtrip seg tab");
        check(p.segs.get(1).text.equals("back\\slash"), "roundtrip seg backslash");

        // --- store on disk ---
        File dir = Files.createTempDirectory("tt-store").toFile();
        TranscriptStore st = new TranscriptStore(dir);
        TranscriptStore.Doc c = st.create("live", "", "Tiếng Việt");
        check(c.title.startsWith("Ghi âm "), "live title: " + c.title);
        c.segs.add(new TranscriptStore.Seg("Một hai ba", 0.0, 1.0));
        st.save(c); st.flush();
        check(st.list().size() == 1, "store lists saved doc");
        TranscriptStore.Doc loaded = st.load(c.id);
        check(loaded.segs.size() == 1 && TranscriptStore.textOf(loaded.segs).equals("Một hai ba"), "store load content");
        c.segs.add(new TranscriptStore.Seg("tiếp theo", 1.0, 2.0));
        st.save(c); st.flush();
        check(TranscriptStore.textOf(st.load(c.id).segs).equals("Một hai ba tiếp theo"), "store second save replaces file");
        check(new File(dir, c.id + ".txt").exists(), "file exists on disk");
        st.delete(c.id);
        check(st.list().isEmpty(), "delete");
        st.shutdown();

        System.out.println(fails == 0 ? "ALL_STORE_TESTS_PASSED" : ("STORE_TESTS_FAILED=" + fails));
        if (fails != 0) System.exit(1);
    }
}
