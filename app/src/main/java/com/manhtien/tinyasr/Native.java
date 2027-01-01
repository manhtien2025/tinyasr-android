package com.manhtien.tinyasr;

/** JNI bindings to the tinyasr C API (libtinyasr_jni.so). All inference runs on the device. */
final class Native {
    static {
        // libtinyasr_jni.so (Rust tinyasr + JNI shim) ships in the APK for arm64-v8a.
        System.loadLibrary("tinyasr_jni");
    }

    private Native() {}

    static native int version();

    static native long load(String asrPath, String vadPath, String paraPath);
    static native void freeModel(long m);

    static native int chunkMs(long m);
    static native int langCount(long m);
    static native byte[] lang(long m, int i);

    // Live streaming session
    static native long sessionNew(long m, String lang);
    static native byte[] sessionPush(long s, float[] pcm, int n);
    static native byte[] sessionFinish(long s);
    static native void sessionFree(long s);

    // Recorded-file transcription
    static native long fileNew(long m, String lang);
    static native void filePush(long f, float[] pcm, int n);
    static native byte[] fileNext(long f);
    static native float fileProgress(long f);
    static native float filePosition(long f);
    static native void fileFinish(long f);
    static native void fileFree(long f);

    // Spoken language identification (tinylid)
    static native long lidLoad(String lidPath, String vadPath, int threads);
    static native void lidFree(long lid);
    /** @return "vi|0.932" or null when no speech / no known candidate */
    static native String lidDetect(long lid, float[] pcm, int n, String candidates);
}
