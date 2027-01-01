package com.manhtien.tinyasr;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;

/**
 * Glassmorphism building blocks for the TinyASR UI, built from platform drawables only
 * (no AndroidX / no external libs):
 *  - {@link #backdrop()}: deep navy→violet gradient with soft coloured glow blobs, the frosted backdrop
 *  - {@link #glassCard(Context, float)}: translucent white panel with bright top edge and 1dp border
 *  - {@link #glassPill(Context, boolean)}: pill button surface
 *  - {@link #accentPill(Context, int, int)}: saturated gradient pill (record button), with ripple
 */
final class GlassUi {
    private GlassUi() {}

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /** Drawable that paints the gradient backdrop plus four out-of-focus glow blobs. */
    static Drawable backdrop() {
        return new Backdrop();
    }

    private static final class Backdrop extends Drawable {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Shader[] shaders;     // cached for the current bounds size
        private int cachedW = -1, cachedH = -1;

        @Override
        public void draw(Canvas c) {
            Rect b = getBounds();
            int w = b.width(), h = b.height();
            if (w <= 0 || h <= 0) return;
            if (w != cachedW || h != cachedH) {
                shaders = buildShaders(w, h);
                cachedW = w;
                cachedH = h;
            }
            for (Shader sh : shaders) {
                p.setShader(sh);
                c.drawRect(b, p);
            }
            p.setShader(null);
        }

        private static Shader[] buildShaders(float w, float h) {
            return new Shader[]{
                    new LinearGradient(w * 0.1f, 0f, w * 0.55f, h,
                            new int[]{0xFF0B1026, 0xFF191C42, 0xFF0A1826},
                            new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP),
                    glow(w * 0.10f, h * 0.06f, w * 0.95f, 0x885B8CFF),
                    glow(w * 0.98f, h * 0.42f, w * 0.80f, 0x707A5CFF),
                    glow(w * 0.55f, h * 1.02f, w * 0.95f, 0x6600D8B4),
                    glow(w * 0.30f, h * 0.82f, w * 0.60f, 0x4DFF5C9A),
            };
        }

        private static Shader glow(float cx, float cy, float radius, int core) {
            int mid = (core & 0x00FFFFFF) | (((core >>> 24) / 2) << 24);
            int end = core & 0x00FFFFFF;
            return new RadialGradient(cx, cy, radius,
                    new int[]{core, mid, end}, new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);
        }

        @Override public void setAlpha(int alpha) { /* colours carry their own alpha */ }
        @Override public void setColorFilter(ColorFilter cf) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Frosted panel: white 16%→5% vertical fade, 1dp white 25% rim, rounded corners. */
    static GradientDrawable glassCard(Context c, float cornerDp) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x29FFFFFF, 0x0DFFFFFF});
        g.setCornerRadius(dp(c, cornerDp));
        g.setStroke(dp(c, 1), 0x40FFFFFF);
        return g;
    }

    /** Pill surface for secondary buttons. */
    static GradientDrawable glassPill(Context c, boolean pressedLook) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                pressedLook ? new int[]{0x40FFFFFF, 0x1AFFFFFF} : new int[]{0x24FFFFFF, 0x0FFFFFFF});
        g.setCornerRadius(dp(c, 24));
        g.setStroke(dp(c, 1), pressedLook ? 0x5CFFFFFF : 0x38FFFFFF);
        return g;
    }

    /** Saturated gradient pill (record button) wrapped in a ripple so taps feel alive. */
    static Drawable accentPill(Context c, int top, int bottom) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{top, bottom});
        g.setCornerRadius(dp(c, 28));
        g.setStroke(dp(c, 1), 0x66FFFFFF);
        return new RippleDrawable(ColorStateList.valueOf(0x55FFFFFF), g, null);
    }
}
