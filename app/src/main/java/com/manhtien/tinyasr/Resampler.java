package com.manhtien.tinyasr;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Streaming linear-interpolation resampler: arbitrary PCM (16-bit or float, mono or multichannel)
 * to mono float at 16 kHz. Carries the interpolation phase, the previous chunk's last frame and any
 * trailing bytes of an incomplete frame across calls, so chunk boundaries are seamless even when the
 * decoder splits a stereo frame between buffers. Pure Java: unit-testable off-device.
 */
final class Resampler {
    private final int ch;
    private final double step; // input frames per output frame
    private double carry = 0.0; // next output position in this chunk's frame coordinates
    private float last = 0f;    // last frame of the previous chunk (local index -1)
    private byte[] tail = new byte[0]; // bytes of a frame split across two chunks

    Resampler(int srcRate, int channels) {
        this.ch = Math.max(1, channels);
        // unknown/zero rate: treat as 16 kHz pass-through instead of exploding the sample count
        this.step = srcRate <= 0 ? 1.0 : Math.max(0.01, srcRate / 16000.0);
    }

    /** Clamp to the legal float PCM range [-1, 1]. */
    private static float clamp(float v) {
        return v < -1f ? -1f : (v > 1f ? 1f : v);
    }

    float[] processPcm16(ByteBuffer bb, int sampleCount) {
        return process(bb, sampleCount, 2);
    }

    float[] processFloat(ByteBuffer bb, int sampleCount) {
        return process(bb, sampleCount, 4);
    }

    /** sampleCount = number of interleaved samples (channels * frames) in this chunk. */
    private float[] process(ByteBuffer bb, int sampleCount, int bytesPerSample) {
        if (sampleCount <= 0) return new float[0];
        byte[] in = new byte[sampleCount * bytesPerSample];
        bb.get(in);

        byte[] data = in;
        if (tail.length > 0) {
            data = new byte[tail.length + in.length];
            System.arraycopy(tail, 0, data, 0, tail.length);
            System.arraycopy(in, 0, data, tail.length, in.length);
            tail = new byte[0];
        }

        final int bpf = ch * bytesPerSample;          // bytes per frame
        final int frames = data.length / bpf;
        final int used = frames * bpf;
        if (used < data.length) {                     // keep the partial frame for the next call
            tail = new byte[data.length - used];
            System.arraycopy(data, used, tail, 0, tail.length);
        }
        if (frames == 0) return new float[0];

        ByteBuffer db = ByteBuffer.wrap(data, 0, used).order(ByteOrder.LITTLE_ENDIAN);
        float[] mono = new float[frames];
        if (bytesPerSample == 4) {
            for (int i = 0; i < frames; i++) {
                float sum = 0f;
                for (int c = 0; c < ch; c++) sum += db.getFloat();
                mono[i] = clamp(sum / ch);
            }
        } else {
            for (int i = 0; i < frames; i++) {
                float sum = 0f;
                for (int c = 0; c < ch; c++) sum += db.getShort() / 32768f;
                mono[i] = clamp(sum / ch);
            }
        }
        return resample(mono, frames);
    }

    float[] resample(float[] mono, int frames) {
        if (frames <= 0) return new float[0];
        List<Float> out = new ArrayList<>(Math.max(16, (int) (frames / step) + 2));
        double q = carry;
        if (q < -1.0) q = -1.0; // guard: never step before the carried frame
        while (true) {
            int i0 = (int) Math.floor(q);
            if (i0 + 1 >= frames) break;
            double frac = q - i0;
            float a = i0 < 0 ? last : mono[i0];
            float b = mono[i0 + 1];
            out.add(clamp((float) (a + frac * (b - a))));
            q += step;
        }
        carry = q - frames; // next chunk: same global time expressed relative to its first frame
        last = mono[frames - 1];
        float[] res = new float[out.size()];
        for (int i = 0; i < res.length; i++) res[i] = out.get(i);
        return res;
    }
}
