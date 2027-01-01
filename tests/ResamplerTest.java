package com.manhtien.tinyasr;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Off-device unit tests for the streaming Resampler (run with plain `java`, no Android needed). */
public class ResamplerTest {
    private static int failures = 0;

    private static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + (detail.isEmpty() ? "" : " — " + detail));
        if (!ok) failures++;
    }

    private static float[] sine(double rate, int seconds) {
        int n = (int) (rate * seconds);
        float[] s = new float[n];
        for (int i = 0; i < n; i++) s[i] = (float) (0.5 * Math.sin(2 * Math.PI * 440.0 * i / rate));
        return s;
    }

    private static double estFreq(float[] x, double rate) {
        // count positive-going crossings of the mean over the middle 80%
        int a = x.length / 10, b = x.length - x.length / 10;
        int cross = 0;
        for (int i = a + 1; i < b; i++) if (x[i - 1] <= 0 && x[i] > 0) cross++;
        double dur = (b - a) / rate;
        return cross / dur;
    }

    private static float[] concat(java.util.List<float[]> parts) {
        int total = 0;
        for (float[] p : parts) total += p.length;
        float[] out = new float[total];
        int o = 0;
        for (float[] p : parts) { System.arraycopy(p, 0, out, o, p.length); o += p.length; }
        return out;
    }

    private static float[] runFloat(double srcRate, int channels, float[] interleaved, int chunkFrames) {
        Resampler r = new Resampler((int) srcRate, channels);
        java.util.List<float[]> parts = new java.util.ArrayList<>();
        int frames = interleaved.length / channels;
        for (int off = 0; off < frames; off += chunkFrames) {
            int n = Math.min(chunkFrames, frames - off);
            int samples = n * channels;
            ByteBuffer bb = ByteBuffer.allocate(samples * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < samples; i++) bb.putFloat(interleaved[off * channels + i]);
            bb.flip();
            parts.add(r.processFloat(bb, samples));
        }
        return concat(parts);
    }

    public static void main(String[] args) {
        // 1) 44.1 kHz mono → 16 kHz, single chunk
        float[] in44 = sine(44100, 1);
        float[] out = runFloat(44100, 1, in44, in44.length);
        check("44.1k→16k length", Math.abs(out.length - 16000) <= 40, "len=" + out.length);
        check("44.1k→16k pitch", Math.abs(estFreq(out, 16000) - 440.0) < 12.0, "f=" + estFreq(out, 16000));
        check("44.1k→16k not silent", maxAbs(out) > 0.3f, "max=" + maxAbs(out));
        check("44.1k→16k bounded", maxAbs(out) <= 0.55f, "max=" + maxAbs(out));

        // 2) chunked == unchunked (seamless boundaries)
        for (int chunk : new int[]{256, 997, 4096}) {
            float[] chunked = runFloat(44100, 1, in44, chunk);
            double worst = 0;
            int n = Math.min(out.length, chunked.length);
            for (int i = 0; i < n; i++) worst = Math.max(worst, Math.abs(out[i] - chunked[i]));
            check("44.1k chunk=" + chunk + " matches unchunked (len " + chunked.length + " vs " + out.length + ")",
                    chunked.length == out.length && worst < 1e-4, "worst=" + worst);
        }

        // 3) 48 kHz stereo PCM16 (what an Opus/AAC decoder emits) → 16 kHz mono
        int frames = 48000;
        ByteBuffer pcm = ByteBuffer.allocate(frames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < frames; i++) {
            short v = (short) (0.5 * 32767 * Math.sin(2 * Math.PI * 440.0 * i / 48000));
            pcm.putShort(v).putShort(v); // identical L/R
        }
        pcm.flip();
        Resampler rs = new Resampler(48000, 2);
        java.util.List<float[]> parts = new java.util.ArrayList<>();
        int totalShorts = frames * 2;
        while (pcm.remaining() > 0) {
            int count = Math.min(8192, pcm.remaining() / 2); // shorts per chunk
            ByteBuffer slice = pcm.slice().order(ByteOrder.LITTLE_ENDIAN);
            slice.limit(count * 2);
            parts.add(rs.processPcm16(slice, count));
            pcm.position(pcm.position() + count * 2);
        }
        float[] out48 = concat(parts);
        check("48k stereo pcm16 length", Math.abs(out48.length - 16000) <= 40, "len=" + out48.length);
        check("48k stereo pcm16 pitch", Math.abs(estFreq(out48, 16000) - 440.0) < 12.0, "f=" + estFreq(out48, 16000));
        check("48k stereo pcm16 not silent", maxAbs(out48) > 0.3f, "max=" + maxAbs(out48));

        // 4) 16 kHz mono passthrough (step == 1): must equal the input
        float[] in16 = sine(16000, 1);
        float[] out16 = runFloat(16000, 1, in16, 1600);
        double worst16 = 0;
        int n16 = Math.min(in16.length, out16.length);
        for (int i = 0; i < n16; i++) worst16 = Math.max(worst16, Math.abs(in16[i] - out16[i]));
        check("16k passthrough", Math.abs(out16.length - 16000) <= 4 && worst16 < 1e-4,
                "len=" + out16.length + " worst=" + worst16);

        // 5) 8 kHz → 16 kHz upsample
        float[] in8 = sine(8000, 1);
        float[] out8 = runFloat(8000, 1, in8, 800);
        check("8k→16k length", Math.abs(out8.length - 16000) <= 40, "len=" + out8.length);
        check("8k→16k pitch", Math.abs(estFreq(out8, 16000) - 440.0) < 12.0, "f=" + estFreq(out8, 16000));


        // 6) stereo pcm16 chunks split MID-FRAME (odd sample count) must match frame-aligned chunks
        float[] ok48 = runPcm16Stereo(8192);
        float[] mid48 = runPcm16Stereo(8193);
        double worstMid = 0;
        int nM = Math.min(ok48.length, mid48.length);
        for (int i = 0; i < nM; i++) worstMid = Math.max(worstMid, Math.abs(ok48[i] - mid48[i]));
        check("stereo pcm16 mid-frame split", ok48.length == mid48.length && worstMid < 1e-4,
                "len " + mid48.length + " vs " + ok48.length + " worst=" + worstMid);

        // 7) float samples outside [-1,1] are clamped
        Resampler rc = new Resampler(16000, 1);
        ByteBuffer big = ByteBuffer.allocate(4 * 400).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 400; i++) big.putFloat(i % 2 == 0 ? 2.5f : -3.0f);
        big.flip();
        float[] outc = rc.processFloat(big, 400);
        check("float clamped to [-1,1]", Math.abs(outc.length - 400) <= 2 && maxAbs(outc) <= 1.0f, "len=" + outc.length + " max=" + maxAbs(outc));

        // 8) malformed rate 0 must pass through, not expand 100x
        Resampler rz = new Resampler(0, 1);
        ByteBuffer bz = ByteBuffer.allocate(2 * 1000).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 1000; i++) bz.putShort((short) 1000);
        bz.flip();
        float[] outz = rz.processPcm16(bz, 1000);
        check("rate=0 pass-through", outz.length <= 1002, "len=" + outz.length);

        System.out.println(failures == 0 ? "ALL_RESAMPLER_TESTS_PASS" : ("FAILURES=" + failures));
        if (failures != 0) System.exit(1);
    }


    private static float[] runPcm16Stereo(int shortsPerChunk) {
        int frames = 48000;
        ByteBuffer pcm = ByteBuffer.allocate(frames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < frames; i++) {
            short v = (short) (0.5 * 32767 * Math.sin(2 * Math.PI * 440.0 * i / 48000));
            pcm.putShort(v).putShort((short) -v);
        }
        pcm.flip();
        Resampler rs = new Resampler(48000, 2);
        java.util.List<float[]> parts = new java.util.ArrayList<>();
        while (pcm.remaining() >= 2) {
            int count = Math.min(shortsPerChunk, pcm.remaining() / 2);
            ByteBuffer slice = pcm.slice().order(ByteOrder.LITTLE_ENDIAN);
            slice.limit(count * 2);
            parts.add(rs.processPcm16(slice, count));
            pcm.position(pcm.position() + count * 2);
        }
        return concat(parts);
    }

    private static float maxAbs(float[] x) {
        float m = 0;
        for (float v : x) m = Math.max(m, Math.abs(v));
        return m;
    }
}
