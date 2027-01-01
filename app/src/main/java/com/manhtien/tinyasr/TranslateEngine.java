package com.manhtien.tinyasr;

import com.google.ai.edge.litertlm.Backend;
import com.google.ai.edge.litertlm.Channel;
import com.google.ai.edge.litertlm.Content;
import com.google.ai.edge.litertlm.Contents;
import com.google.ai.edge.litertlm.Conversation;
import com.google.ai.edge.litertlm.ConversationConfig;
import com.google.ai.edge.litertlm.Engine;
import com.google.ai.edge.litertlm.EngineConfig;
import com.google.ai.edge.litertlm.Message;
import com.google.ai.edge.litertlm.MessageCallback;
import com.google.ai.edge.litertlm.SamplerConfig;
import com.google.ai.edge.litertlm.ThinkingConfig;
import com.google.ai.edge.litertlm.ToolProvider;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Thin wrapper around LiteRT-LM (gemma-4-E2B-it.litertlm): loads the model on GPU with a CPU
 * fallback and runs one-shot translations. Each call creates a fresh Conversation with the
 * instruction as system prompt, so translations never bleed context into the next sentence.
 * No Android APIs here beyond what LiteRT-LM needs: safe to unit-test the prompt helpers on host.
 */
final class TranslateEngine {

    interface ChunkCb { void onChunk(String fullSoFar); }
    interface Cancel { boolean cancelled(); }

    static final class Cancelled extends Exception {
        Cancelled() { super("cancelled"); }
    }

    private static final int MAX_TOKENS = 256;
    private static final int MAX_SEQ = 2048;
    private static final long TIMEOUT_MS = 90_000;

    private Engine engine;
    private String backend = "";
    private String lastError = "";
    private Conversation current;
    private String modelPathSaved;
    private File cacheDirSaved;
    private static int sOpenCl = -1;

    /** Some phones ship no libOpenCL.so: LiteRT GPU then fails on first use, not at initialize(). */
    static synchronized boolean hasOpenCl() {
        if (sOpenCl < 0) {
            boolean ok = false;
            try {
                System.loadLibrary("OpenCL");
                ok = true;
            } catch (Throwable ignored) {}
            sOpenCl = ok ? 1 : 0;
        }
        return sOpenCl == 1;
    }

    static boolean isGpuUnavailable(Throwable t) {
        String m = t == null ? "" : String.valueOf(t.getMessage()).toLowerCase(java.util.Locale.ROOT);
        return m.contains("opencl") || m.contains("gpu") || m.contains("accelerator");
    }

    static String langName(String code) {
        if ("vi".equals(code)) return "Vietnamese";
        if ("en".equals(code)) return "English";
        if ("zh".equals(code) || "zh-Hans".equals(code)) return "Simplified Chinese";
        if ("zh-Hant".equals(code)) return "Traditional Chinese";
        if ("ja".equals(code)) return "Japanese";
        if ("ko".equals(code)) return "Korean";
        return code == null || code.isEmpty() ? "the source language" : code;
    }

    static String systemPrompt(String srcName, String dstName) {
        return "You are a translation engine. Translate the user's message from " + srcName
                + " into " + dstName + ". Keep the meaning natural and idiomatic. "
                + "Reply with the translation only: no quotes, no explanations, no notes, "
                + "no original text.";
    }

    static String audioPrompt(String srcName, String dstName, String hint) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are a translation engine. Listen to the audio and translate what was said from ")
          .append(srcName).append(" into ").append(dstName)
          .append(". Reply with the translation only: no quotes, no explanations, no original text.");
        if (hint != null && !hint.isEmpty()) sb.append(" Context: ").append(hint).append('.');
        return sb.toString();
    }

    /** Load the model into memory. Tries GPU first, falls back to CPU. Blocking (10-40 s). */
    synchronized boolean load(String modelPath, File cacheDir) {
        close();
        lastError = "";
        modelPathSaved = modelPath;
        cacheDirSaved = cacheDir;
        String gpuWhy = null;
        if (hasOpenCl()) {
            try {
                open(modelPath, cacheDir, true);
                backend = "GPU";
                return true;
            } catch (Throwable gpuErr) {
                gpuWhy = oneLine(gpuErr);
                close();
            }
        } else {
            gpuWhy = "bỏ qua: máy không có OpenCL (chỉ CPU)";
        }
        try {
            open(modelPath, cacheDir, false);
            backend = "CPU";
            return true;
        } catch (Throwable cpuErr) {
            lastError = "GPU: " + gpuWhy + " | CPU: " + oneLine(cpuErr);
            close();
            return false;
        }
    }

    /** GPU path loaded but failed at first use: reopen the model on CPU only. */
    synchronized boolean useCpuOnly() {
        if (modelPathSaved == null || "CPU".equals(backend)) return engine != null && "CPU".equals(backend);
        close();
        try {
            open(modelPathSaved, cacheDirSaved, false);
            backend = "CPU";
            return true;
        } catch (Throwable t) {
            lastError = "CPU: " + oneLine(t);
            close();
            return false;
        }
    }

    private static String oneLine(Throwable t) {
        if (t == null) return "?";
        String m = t.getMessage();
        String s = t.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : ": " + m);
        return s.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private void open(String modelPath, File cacheDir, boolean gpu) {
        Backend main = gpu ? new Backend.GPU() : new Backend.CPU();
        Backend aux = new Backend.CPU();
        String cachePath = null;
        if (cacheDir != null) {
            // LiteRT-LM refuses to initialize when its cache dir is missing/unwritable.
            if (!cacheDir.isDirectory()) cacheDir.mkdirs();
            cachePath = cacheDir.getAbsolutePath();
        }
        EngineConfig cfg = new EngineConfig(modelPath, main, aux, aux, MAX_SEQ, 1, cachePath);
        Engine e = new Engine(cfg);
        e.initialize();
        engine = e;
    }

    synchronized boolean isLoaded() { return engine != null; }

    synchronized String backendName() { return backend; }

    synchronized String lastError() { return lastError; }

    synchronized void close() {
        cancelCurrent();
        if (engine != null) {
            try { engine.close(); } catch (Throwable ignored) {}
            engine = null;
        }
        backend = "";
    }

    synchronized void cancelCurrent() {
        Conversation c = current;
        if (c != null) {
            try { c.cancelProcess(); } catch (Throwable ignored) {}
        }
    }

    private static String textOf(Message m) {
        if (m == null || m.getContents() == null) return "";
        StringBuilder sb = new StringBuilder();
        List<Content> list = m.getContents().getContents();
        if (list != null) {
            for (Content c : list) {
                if (c instanceof Content.Text) {
                    String t = ((Content.Text) c).getText();
                    if (t != null) sb.append(t);
                }
            }
        }
        return sb.toString();
    }

    /** Translate plain text. Returns the raw model reply (whitespace-trimmed, first-line safe). */
    String translate(String text, String srcCode, String dstCode, Cancel cancel, ChunkCb cb)
            throws Exception {
        String system = systemPrompt(langName(srcCode), langName(dstCode));
        return run(system, Message.Companion.user(Contents.Companion.of(text)), cancel, cb, MAX_TOKENS);
    }

    /** Translate short speech (WAV bytes, 16 kHz mono 16-bit) into dstCode. */
    String translateAudio(byte[] wav, String srcCode, String dstCode, String hint, Cancel cancel, ChunkCb cb)
            throws Exception {
        String system = audioPrompt(langName(srcCode), langName(dstCode), hint);
        Content[] parts = new Content[]{new Content.AudioBytes(wav), new Content.Text("[audio above]")};
        return run(system, Message.Companion.user(Contents.Companion.of(parts)), cancel, cb, MAX_TOKENS);
    }

    private String run(String system, Message userMsg, Cancel cancel, ChunkCb cb, int maxTokens) throws Exception {
        final Engine e;
        synchronized (this) {
            e = engine;
        }
        if (e == null) throw new IllegalStateException("model not loaded");

        ConversationConfig cc = new ConversationConfig(
                Contents.Companion.of(system),
                Collections.<Message>emptyList(),
                Collections.<ToolProvider>emptyList(),
                new SamplerConfig(1, 1.0, 0.0, -1),
                false,
                Collections.<Channel>emptyList(),
                Collections.<String, Object>emptyMap(),
                null,
                true,
                maxTokens,
                new ThinkingConfig(false),
                false,
                Boolean.FALSE,
                null);
        final Conversation conv = e.createConversation(cc);
        synchronized (this) { current = conv; }
        final StringBuilder out = new StringBuilder();
        final Throwable[] err = new Throwable[1];
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        MessageCallback mc = new MessageCallback() {
            @Override public void onMessage(Message message) {
                String t = textOf(message);
                if (t == null || t.isEmpty()) return;
                // Some builds stream deltas, others the full accumulated text: handle both.
                String cur = out.toString();
                if (!cur.isEmpty() && t.startsWith(cur)) out.setLength(0);
                out.append(t);
                if (cb != null) {
                    try { cb.onChunk(out.toString()); } catch (Throwable ignored) {}
                }
            }
            @Override public void onDone() { done.countDown(); }
            @Override public void onError(Throwable t) { err[0] = t; done.countDown(); }
        };
        try {
            conv.sendMessageAsync(userMsg, mc);
            long deadline = System.currentTimeMillis() + TIMEOUT_MS;
            while (!done.await(150, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (cancel != null && cancel.cancelled()) {
                    try { conv.cancelProcess(); } catch (Throwable ignored) {}
                    throw new Cancelled();
                }
                if (System.currentTimeMillis() > deadline) {
                    try { conv.cancelProcess(); } catch (Throwable ignored) {}
                    throw new IllegalStateException("dịch quá lâu");
                }
            }
        } finally {
            synchronized (this) { if (current == conv) current = null; }
            try { conv.close(); } catch (Throwable ignored) {}
        }
        if (err[0] != null) throw new Exception(String.valueOf(err[0].getMessage()));
        return clean(out.toString());
    }

    /** Post-process a raw reply: strip markdown fences, surrounding quotes and role echoes. */
    static String clean(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        // drop ``` fences
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            s = nl > 0 ? s.substring(nl + 1) : s.substring(3);
            int end = s.lastIndexOf("```");
            if (end >= 0) s = s.substring(0, end);
            s = s.trim();
        }
        // drop a leading "Translation:" style label
        String[] labels = {"Translation:", "Bản dịch:", "Dịch:"};
        for (String l : labels) {
            if (s.regionMatches(true, 0, l, 0, l.length())) {
                s = s.substring(l.length()).trim();
            }
        }
        // strip one layer of wrapping quotes
        if (s.length() >= 2) {
            char a = s.charAt(0), b = s.charAt(s.length() - 1);
            if ((a == '"' && b == '"') || (a == '“' && b == '”') || (a == '«' && b == '»')) {
                s = s.substring(1, s.length() - 1).trim();
            }
        }
        return s;
    }
}
