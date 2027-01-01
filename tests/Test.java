package com.manhtien.tinyasr;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class Test {
    public static void main(String[] a) throws Exception {
        System.load(a[0]);
        System.out.println("version=" + Native.version());
        long m = Native.load(a[1], a[2], a[3]);
        System.out.println("chunkMs=" + Native.chunkMs(m) + " langCount=" + Native.langCount(m)
                + " lang0=" + new String(Native.lang(m, 0), StandardCharsets.UTF_8));
        byte[] all = Files.readAllBytes(Path.of(a[4]));
        int n = (all.length - 44) / 2;
        ByteBuffer bb = ByteBuffer.wrap(all, 44, n * 2).order(ByteOrder.LITTLE_ENDIAN);
        float[] pcm = new float[n];
        for (int i = 0; i < n; i++) pcm[i] = bb.getShort() / 32768f;

        long f = Native.fileNew(m, "en");
        int off = 0;
        while (off < n) {
            int c = Math.min(4096, n - off);
            float[] ch = new float[c];
            System.arraycopy(pcm, off, ch, 0, c);
            Native.filePush(f, ch, c);
            off += c;
            byte[] ev;
            while ((ev = Native.fileNext(f)) != null) System.out.println("FILE " + new String(ev, StandardCharsets.UTF_8));
        }
        Native.fileFinish(f);
        byte[] ev;
        while ((ev = Native.fileNext(f)) != null) System.out.println("FILE " + new String(ev, StandardCharsets.UTF_8));
        System.out.printf("progress=%.2f pos=%.2f%n", Native.fileProgress(f), Native.filePosition(f));
        Native.fileFree(f);

        long s = Native.sessionNew(m, "en");
        long t0 = System.currentTimeMillis();
        for (off = 0; off < n; off += 1600) {
            int c = Math.min(1600, n - off);
            float[] ch = new float[c];
            System.arraycopy(pcm, off, ch, 0, c);
            byte[] e = Native.sessionPush(s, ch, c);
            if (e != null) System.out.println("SESS " + new String(e, StandardCharsets.UTF_8));
        }
        byte[] e = Native.sessionFinish(s);
        if (e != null) System.out.println("FIN " + new String(e, StandardCharsets.UTF_8));
        System.out.println("elapsed_ms=" + (System.currentTimeMillis() - t0));
        Native.sessionFree(s);
        Native.freeModel(m);

        if (a.length > 5) {
            long l = Native.lidLoad(a[5], a[2], 2);
            System.out.println("lidLoad=" + (l != 0));
            if (l != 0) {
                String r = Native.lidDetect(l, pcm, n, "en,vi");
                System.out.println("LID=" + r);
                String r2 = Native.lidDetect(l, pcm, n, "vi,de");
                System.out.println("LID2=" + r2);
                long t1 = System.currentTimeMillis();
                String r3 = Native.lidDetect(l, pcm, n, "en,vi");
                System.out.println("LID_MS=" + (System.currentTimeMillis() - t1) + " r=" + r3);
                // extra pairs: a[6],a[7] = wav path, candidate list -> LIDX
                for (int i = 6; i + 1 < a.length; i += 2) {
                    byte[] w = Files.readAllBytes(Path.of(a[i]));
                    int nn = (w.length - 44) / 2;
                    ByteBuffer wb = ByteBuffer.wrap(w, 44, nn * 2).order(ByteOrder.LITTLE_ENDIAN);
                    float[] wp = new float[nn];
                    for (int k = 0; k < nn; k++) wp[k] = wb.getShort() / 32768f;
                    System.out.println("LIDX " + a[i] + " cands=" + a[i + 1] + " -> " + Native.lidDetect(l, wp, nn, a[i + 1]));
                }
                Native.lidFree(l);
            }
        }
        System.out.println("HOST_JNI_OK");
    }
}
