package com.manhtien.tinyasr;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Streaming linear-interpolation resampler: arbitrary PCM (16-bit or float, mono or multichannel)
 * to mono float at 16 kHz. Carries the interpolation phase and the previous chunk's last frame
 * across calls, so chunk boundaries are seamless. Pure Java: unit-testable off-device.
 */
final class Resampler {
    private final int ch;
    private final double step; // input frames per output frame
    private double carry = 0.0; // next output position in this chunk's frame coordinates
    private float last = 0f;    // last frame of the previous chunk (local index -1)

    Resampler(int srcRate, int channels) {
        this.ch = Math.max(1, channels);
        this.step = Math.max(0.01, srcRate / 16000.0);
    }

    private float frameMono(ByteBuffer bb, boolean isFloat) {
        float sum = 0f;
        for (int c = 0; c < ch; c++) {
            if (isFloat) sum += bb.getFloat();
            else sum += bb.getShort() / 32768f;
        }
        return sum / ch;
    }

    float[] processPcm16(ByteBuffer bb, int sampleCount) {
        int frames = sampleCount / ch;
        float[] mono = new float[frames];
        for (int i = 0; i < frames; i++) mono[i] = frameMono(bb, false);
        return resample(mono, frames);
    }

    float[] processFloat(ByteBuffer bb, int sampleCount) {
        int frames = sampleCount / ch;
        float[] mono = new float[frames];
        for (int i = 0; i < frames; i++) mono[i] = frameMono(bb, true);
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
            out.add((float) (a + frac * (b - a)));
            q += step;
        }
        carry = q - frames; // next chunk: same global time expressed relative to its first frame
        last = mono[frames - 1];
        float[] res = new float[out.size()];
        for (int i = 0; i < res.length; i++) res[i] = out.get(i);
        return res;
    }
}
