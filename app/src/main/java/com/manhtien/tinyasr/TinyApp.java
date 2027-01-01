package com.manhtien.tinyasr;

import android.app.Application;

import java.io.File;

/** App-scope singletons: transcript store + translation manager survive Activity recreation. */
public class TinyApp extends Application {

    TranscriptStore store;
    TranslateManager tm;

    @Override
    public void onCreate() {
        super.onCreate();
        store = new TranscriptStore(new File(getFilesDir(), "transcripts"));
        tm = new TranslateManager(this, store);
    }
}
