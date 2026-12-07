/*
 * Hebrew Quiz — Android WebView wrapper around the PWA.
 * © Shimon Donen, 2026.
 */
package com.shimondonen.hebrewquiz;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public class MainActivity extends Activity implements TextToSpeech.OnInitListener {

    // The whole app is one self-contained HTML file packed into the APK
    // (CI copies hebrew-quiz.html into assets), so it works with no network.
    private static final String APP_URL = "file:///android_asset/hebrew-quiz.html";

    private static final int REQ_SAVE_FILE = 41;
    private static final int REQ_OPEN_FILE = 42;
    private String pendingSaveText;
    private ValueCallback<Uri[]> pendingFileCallback;

    private WebView webView;
    private TextToSpeech tts;
    private volatile boolean ttsReady;

    // The language ("he" / "ru") currently selected on the TTS engine, so we
    // don't call setLanguage() again for repeated speech in the same language.
    private String currentLang;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Window w = getWindow();
            w.setStatusBarColor(Color.parseColor("#3457d5"));
        }

        // Start the system TTS engine. The Hebrew / Russian voices come from
        // whatever Google TTS (or another engine) has installed.
        tts = new TextToSpeech(getApplicationContext(), this);

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setAllowFileAccess(false);
        settings.setTextZoom(Math.round(getResources().getConfiguration().fontScale * 100));

        // Expose the native TTS bridge so the JS can sidestep WebView's
        // half-implemented speechSynthesis API, and a tiny key/value store
        // bridge so progress can survive a PWA reinstall / storage wipe.
        webView.addJavascriptInterface(new TtsBridge(), "AndroidTTS");
        webView.addJavascriptInterface(new StoreBridge(), "AndroidStore");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleUrl(Uri.parse(url));
            }

            @TargetApi(Build.VERSION_CODES.N)
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUrl(request.getUrl());
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            // <input type="file"> in the page: lets the user pick a saved progress file
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (pendingFileCallback != null) pendingFileCallback.onReceiveValue(null);
                pendingFileCallback = callback;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "Файл с прогрессом"), REQ_OPEN_FILE);
                } catch (ActivityNotFoundException e) {
                    pendingFileCallback = null;
                    return false;
                }
                return true;
            }
        });

        if (savedInstanceState == null) {
            webView.loadUrl(APP_URL);
        } else {
            webView.restoreState(savedInstanceState);
        }

        setContentView(webView);
    }

    /**
     * Decides whether a navigation should stay inside the app's WebView
     * (the bundled app page) or be handed off to an external app / browser.
     */
    private boolean handleUrl(Uri uri) {
        if (uri != null && "file".equals(uri.getScheme())
                && uri.getPath() != null && uri.getPath().startsWith("/android_asset/")) {
            return false;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (Exception ignored) {
            // No app can handle this URL; just swallow the navigation.
        }
        return true;
    }

    private int ttsTries = 0;
    private volatile int lastInitStatus = 1;          // 1 = not started yet
    private volatile String pendingText, pendingLang;
    private volatile double pendingRate = 1.0;

    /** (Re)creates the speech engine; used on start-up failures and when the app comes back. */
    private void restartTts() {
        ttsReady = false;
        currentLang = null;
        try { if (tts != null) tts.shutdown(); } catch (Exception ignored) {}
        tts = new TextToSpeech(getApplicationContext(), this);
    }

    /** Locale for the app's language codes; Hebrew falls back to the old 'iw' code. */
    private static Locale[] localesFor(String lang) {
        if ("ru".equals(lang)) return new Locale[]{new Locale("ru", "RU"), new Locale("ru")};
        if ("en".equals(lang)) return new Locale[]{Locale.US, Locale.UK, Locale.ENGLISH};
        return new Locale[]{new Locale("he", "IL"), new Locale("iw", "IL"), new Locale("he"), new Locale("iw")};
    }

    @Override
    public void onInit(int status) {
        lastInitStatus = status;
        if (status != TextToSpeech.SUCCESS) {
            // the engine may still be starting right after installation: try again a few times
            if (ttsTries++ < 5 && webView != null) {
                webView.postDelayed(this::restartTts, 1500);
            }
            return;
        }
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true;
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) {}
                @Override public void onDone(String utteranceId) {}
                @Override public void onError(String utteranceId) {}
            });
            // a phrase requested while the engine was still starting is spoken now
            String t = pendingText;
            if (t != null) { pendingText = null; speakNow(t, pendingLang, pendingRate); }
        }
    }

    private boolean speakNow(String text, String lang, double rate) {
        if (tts == null || text == null || text.isEmpty()) return false;
        if (!(lang == null ? currentLang == null : lang.equals(currentLang))) {
            int result = TextToSpeech.LANG_NOT_SUPPORTED;
            for (Locale loc : localesFor(lang)) {
                result = tts.setLanguage(loc);
                if (result >= 0) break;
            }
            if (result < 0) { currentLang = null; return false; }
            currentLang = lang;
        }
        float r = (float) rate;
        if (r < 0.1f) r = 0.1f;
        if (r > 2f) r = 2f;
        tts.setSpeechRate(r);
        return tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u" + System.currentTimeMillis()) == TextToSpeech.SUCCESS;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_OPEN_FILE) {
            if (pendingFileCallback != null) {
                Uri[] result = (resultCode == RESULT_OK && data != null && data.getData() != null)
                        ? new Uri[]{data.getData()} : null;
                pendingFileCallback.onReceiveValue(result);
                pendingFileCallback = null;
            }
        } else if (requestCode == REQ_SAVE_FILE) {
            String text = pendingSaveText;
            pendingSaveText = null;
            boolean ok = false;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && text != null) {
                try (OutputStream os = getContentResolver().openOutputStream(data.getData())) {
                    if (os != null) { os.write(text.getBytes(StandardCharsets.UTF_8)); ok = true; }
                } catch (Exception ignored) { }
            }
            final String js = "window.HQ&&HQ.onFileSaved&&HQ.onFileSaved(" + ok + ")";
            webView.post(() -> webView.evaluateJavascript(js, null));
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (tts != null) tts.stop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!ttsReady && lastInitStatus != 1) { ttsTries = 0; restartTts(); }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            new AlertDialog.Builder(this)
                .setMessage("Выйти из приложения?")
                .setPositiveButton("Выйти", (d, w) -> finish())
                .setNegativeButton("Остаться", null)
                .show();
        }
    }

    @Override
    protected void onDestroy() {
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    /** JavaScript bridge: window.AndroidTTS.speak(text, lang, rate) and friends. */
    public class TtsBridge {
        @JavascriptInterface
        public boolean speak(String text, String lang, double rate) {
            if (text == null || text.isEmpty()) return false;
            if (!ttsReady || tts == null) {
                // engine not ready yet (just installed / woke up): remember the phrase and (re)start it
                pendingText = text; pendingLang = lang; pendingRate = rate;
                if (tts == null || lastInitStatus == TextToSpeech.ERROR) runOnUiThread(() -> { ttsTries = 0; restartTts(); });
                return true;
            }
            return speakNow(text, lang, rate);
        }

        /** Diagnostics for the settings screen: engine, readiness and available voices. */
        @JavascriptInterface
        public String ttsInfo() {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("ready", ttsReady);
                o.put("init", lastInitStatus);
                o.put("tries", ttsTries);
                o.put("engine", tts != null ? String.valueOf(tts.getDefaultEngine()) : "");
                for (String l : new String[]{"he", "ru", "en"}) {
                    boolean ok = false;
                    if (ttsReady && tts != null) for (Locale loc : localesFor(l)) if (tts.isLanguageAvailable(loc) >= TextToSpeech.LANG_AVAILABLE) { ok = true; break; }
                    o.put(l, ok);
                }
                return o.toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public boolean isReady() {
            return ttsReady && tts != null;
        }

        @JavascriptInterface
        public boolean hasLanguage(String lang) {
            if (!ttsReady || tts == null) return false;
            for (Locale loc : localesFor(lang)) {
                if (tts.isLanguageAvailable(loc) >= TextToSpeech.LANG_AVAILABLE) return true;
            }
            return false;
        }

        @JavascriptInterface
        public void openTtsSettings() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA));
                } catch (ActivityNotFoundException e1) {
                    try {
                        startActivity(new Intent("com.android.settings.TTS_SETTINGS"));
                    } catch (Exception e2) {
                        // No TTS settings screen available on this device; ignore.
                    }
                }
            });
        }
    }

    /**
     * JavaScript bridge: window.AndroidStore, a tiny native key/value store
     * so quiz progress can be recovered even if the PWA's own storage
     * (localStorage / IndexedDB) gets cleared by the OS or a reinstall.
     */
    public class StoreBridge {
        private SharedPreferences prefs() {
            return getSharedPreferences("hq_store", MODE_PRIVATE);
        }

        @JavascriptInterface
        public String get(String key) {
            return prefs().getString(key, null);
        }

        @JavascriptInterface
        public void set(String key, String value) {
            prefs().edit().putString(key, value).apply();
        }

        @JavascriptInterface
        public void remove(String key) {
            prefs().edit().remove(key).apply();
        }

        @JavascriptInterface
        public void clear() {
            prefs().edit().clear().apply();
        }

        @JavascriptInterface
        public String keys() {
            JSONArray arr = new JSONArray();
            for (String k : prefs().getAll().keySet()) {
                arr.put(k);
            }
            return arr.toString();
        }

        /** versionName of the installed app, shown in the page footer. */
        @JavascriptInterface
        public String appVersion() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
            catch (Exception e) { return ""; }
        }

        /** Opens the Android share sheet (WhatsApp, Telegram, e-mail…) with the text. */
        @JavascriptInterface
        public void share(String text) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_SUBJECT, "Учим иврит — код прогресса");
                i.putExtra(Intent.EXTRA_TEXT, text);
                try { startActivity(Intent.createChooser(i, "Отправить код прогресса")); }
                catch (Exception ignored) { }
            });
        }

        /** Asks where to save a text file (e.g. Downloads or Google Drive) and writes it there. */
        @JavascriptInterface
        public void saveFile(String name, String text) {
            runOnUiThread(() -> {
                pendingSaveText = text;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TITLE, name);
                try { startActivityForResult(i, REQ_SAVE_FILE); }
                catch (Exception e) {
                    pendingSaveText = null;
                    webView.evaluateJavascript("window.HQ&&HQ.onFileSaved&&HQ.onFileSaved(false)", null);
                }
            });
        }
    }
}
