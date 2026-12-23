package com.hunchin79.pttranslator;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends AppCompatActivity {

    private static final String APP_URL = "https://appassets.androidplatform.net/assets/index.html";
    private static final String REMOTE_INDEX_URL = "https://raw.githubusercontent.com/hunchin79/pt_translator/main/index.html";
    private static final String CACHED_INDEX_NAME = "cached_index.html";
    private static final String PREFS_NAME = "pt_translator_updater_prefs";
    private static final String KEY_APK_UPDATE_TIME = "apk_update_time";

    private WebView webView;
    private volatile boolean isDestroyedFlag = false;

    // Native TTS
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private String pendingSpeechText = null;
    private String pendingSpeechLang = "en-US";
    private float pendingSpeechRate = 1.0f;
    private String pendingSpeechUttId = null;

    // Native SpeechRecognizer
    private SpeechRecognizer speechRecognizer;
    private int activeSpeechSessionId = 0;
    private int pendingPermSessionId = -1;
    private String pendingPermLang = "ko-KR";
    private ActivityResultLauncher<String> recordAudioLauncher;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        clearStaleCacheIfApkUpdated();

        recordAudioLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> {
                    int sessionId = pendingPermSessionId;
                    String lang = pendingPermLang;
                    pendingPermSessionId = -1;
                    if (sessionId < 0) return;

                    if (granted) {
                        startNativeRecognizer(lang, sessionId);
                    } else {
                        emitSpeechCallback("error", "not-allowed", sessionId);
                        emitSpeechCallback("end", "", sessionId);
                    }
                }
        );

        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true;
                tts.setLanguage(Locale.KOREAN);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                        emitTtsCallback("start", utteranceId);
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        emitTtsCallback("done", utteranceId);
                    }

                    @Override
                    public void onError(String utteranceId) {
                        emitTtsCallback("error", utteranceId);
                    }

                    @Override
                    public void onError(String utteranceId, int errorCode) {
                        emitTtsCallback("error", utteranceId);
                    }

                    @Override
                    public void onStop(String utteranceId, boolean interrupted) {
                        emitTtsCallback("done", utteranceId);
                    }
                });

                if (pendingSpeechText != null) {
                    String t = pendingSpeechText;
                    String l = pendingSpeechLang;
                    float r = pendingSpeechRate;
                    String id = pendingSpeechUttId;
                    pendingSpeechText = null;
                    pendingSpeechUttId = null;
                    speakNative(t, l, r, id);
                }
            }
        });

        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);

        final WebViewAssetLoader assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (url != null
                        && "appassets.androidplatform.net".equals(url.getHost())
                        && "/assets/index.html".equals(url.getPath())) {
                    File cached = new File(getFilesDir(), CACHED_INDEX_NAME);
                    if (cached.exists() && cached.length() > 10000) {
                        try {
                            WebResourceResponse resp = new WebResourceResponse(
                                    "text/html",
                                    "UTF-8",
                                    new FileInputStream(cached)
                            );
                            Map<String, String> headers = new HashMap<>();
                            headers.put("Cache-Control", "no-store, no-cache, must-revalidate");
                            resp.setResponseHeaders(headers);
                            return resp;
                        } catch (Exception ignored) {
                            // Fall back to bundled asset
                        }
                    }
                }
                return assetLoader.shouldInterceptRequest(url);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> {
                    String[] resources = request.getResources();
                    if (resources != null
                            && Arrays.asList(resources).contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                            && ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO)
                            == PackageManager.PERMISSION_GRANTED) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                    } else {
                        request.deny();
                    }
                });
            }
        });

        webView.addJavascriptInterface(new AndroidTtsBridge(), "AndroidTTS");
        webView.addJavascriptInterface(new AndroidSpeechBridge(), "AndroidSpeech");
        webView.loadUrl(APP_URL);

        checkForWebUpdateInBackground();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finish();
                }
            }
        });
    }

    private void dispatchJs(String script) {
        if (isDestroyedFlag || webView == null) return;
        runOnUiThread(() -> {
            if (!isDestroyedFlag && webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    private void emitSpeechCallback(String eventType, String payload, int sessionId) {
        String js = "window.__androidSpeechCallback && window.__androidSpeechCallback("
                + JSONObject.quote(eventType) + ","
                + JSONObject.quote(payload != null ? payload : "") + ","
                + sessionId + ");";
        dispatchJs(js);
    }

    private void emitTtsCallback(String eventType, @Nullable String uttId) {
        String js = "window.__androidTtsCallback && window.__androidTtsCallback("
                + JSONObject.quote(eventType) + ","
                + JSONObject.quote(uttId != null ? uttId : "") + ");";
        dispatchJs(js);
    }

    private void destroySpeechRecognizer() {
        if (speechRecognizer != null) {
            try {
                speechRecognizer.cancel();
            } catch (Exception ignored) {
            }
            try {
                speechRecognizer.destroy();
            } catch (Exception ignored) {
            }
            speechRecognizer = null;
        }
    }

    private void startNativeRecognizer(String langTag, int sessionId) {
        runOnUiThread(() -> {
            if (isDestroyedFlag) return;
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                emitSpeechCallback("error", "service-not-allowed", sessionId);
                emitSpeechCallback("end", "", sessionId);
                return;
            }

            destroySpeechRecognizer();
            activeSpeechSessionId = sessionId;

            final SpeechRecognizer recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer = recognizer;

            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override
                public void onReadyForSpeech(Bundle params) {
                }

                @Override
                public void onBeginningOfSpeech() {
                }

                @Override
                public void onRmsChanged(float rmsdB) {
                }

                @Override
                public void onBufferReceived(byte[] buffer) {
                }

                @Override
                public void onEndOfSpeech() {
                }

                @Override
                public void onError(int error) {
                    if (isDestroyedFlag || sessionId != activeSpeechSessionId) return;
                    String mapped;
                    switch (error) {
                        case SpeechRecognizer.ERROR_NO_MATCH:
                        case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                            mapped = "no-speech";
                            break;
                        case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                            mapped = "not-allowed";
                            break;
                        case SpeechRecognizer.ERROR_AUDIO:
                            mapped = "audio-capture";
                            break;
                        case SpeechRecognizer.ERROR_NETWORK:
                        case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                        case SpeechRecognizer.ERROR_SERVER:
                            mapped = "network";
                            break;
                        case SpeechRecognizer.ERROR_CLIENT:
                        case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                        default:
                            mapped = "aborted";
                            break;
                    }
                    destroySpeechRecognizer();
                    emitSpeechCallback("error", mapped, sessionId);
                    emitSpeechCallback("end", "", sessionId);
                }

                @Override
                public void onResults(Bundle results) {
                    if (isDestroyedFlag || sessionId != activeSpeechSessionId) return;
                    ArrayList<String> matches = results != null
                            ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            : null;
                    String text = (matches != null && !matches.isEmpty()) ? matches.get(0) : "";
                    if (text != null && !text.trim().isEmpty()) {
                        emitSpeechCallback("final", text, sessionId);
                    }
                    destroySpeechRecognizer();
                    emitSpeechCallback("end", "", sessionId);
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                    if (isDestroyedFlag || sessionId != activeSpeechSessionId) return;
                    ArrayList<String> matches = partialResults != null
                            ? partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            : null;
                    String text = (matches != null && !matches.isEmpty()) ? matches.get(0) : "";
                    if (text != null && !text.trim().isEmpty()) {
                        emitSpeechCallback("partial", text, sessionId);
                    }
                }

                @Override
                public void onEvent(int eventType, Bundle params) {
                }
            });

            String safeLang = (langTag != null && !langTag.trim().isEmpty()) ? langTag.trim() : "ko-KR";
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, safeLang);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, safeLang);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());

            try {
                recognizer.startListening(intent);
            } catch (Exception e) {
                destroySpeechRecognizer();
                emitSpeechCallback("error", "audio-capture", sessionId);
                emitSpeechCallback("end", "", sessionId);
            }
        });
    }

    public class AndroidSpeechBridge {
        @JavascriptInterface
        public boolean isAvailable() {
            return SpeechRecognizer.isRecognitionAvailable(MainActivity.this);
        }

        @JavascriptInterface
        public void start(String langTag, int sessionId) {
            runOnUiThread(() -> {
                if (isDestroyedFlag) return;
                boolean granted = ContextCompat.checkSelfPermission(
                        MainActivity.this,
                        Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED;

                if (granted) {
                    startNativeRecognizer(langTag, sessionId);
                } else {
                    pendingPermSessionId = sessionId;
                    pendingPermLang = (langTag != null && !langTag.trim().isEmpty()) ? langTag.trim() : "ko-KR";
                    recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO);
                }
            });
        }

        @JavascriptInterface
        public void abort(int sessionId) {
            runOnUiThread(() -> {
                if (pendingPermSessionId == sessionId) {
                    pendingPermSessionId = -1;
                }
                if (sessionId <= 0 || sessionId == activeSpeechSessionId) {
                    activeSpeechSessionId += 1;
                    destroySpeechRecognizer();
                }
            });
        }
    }

    private void speakNative(String text, String langTag, float rate, String uttId) {
        if (tts == null || !ttsReady) {
            pendingSpeechText = text;
            pendingSpeechLang = langTag;
            pendingSpeechRate = rate;
            pendingSpeechUttId = uttId;
            return;
        }

        Locale locale = (langTag != null && langTag.toLowerCase(Locale.US).startsWith("en"))
                ? Locale.US
                : Locale.KOREAN;
        int langRes = tts.setLanguage(locale);
        if ((langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED)
                && Locale.US.equals(locale)) {
            tts.setLanguage(Locale.ENGLISH);
        }

        float safeRate = Math.max(0.5f, Math.min(2.0f, rate));
        tts.setSpeechRate(safeRate);
        tts.setPitch(1.0f);

        String safeUttId = (uttId != null && !uttId.isEmpty()) ? uttId : ("utt_" + System.currentTimeMillis());
        Bundle params = new Bundle();
        params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, safeUttId);

        int res = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, safeUttId);
        if (res == TextToSpeech.ERROR) {
            emitTtsCallback("error", safeUttId);
        }
    }

    public class AndroidTtsBridge {
        @JavascriptInterface
        public boolean isAvailable() {
            return tts != null;
        }

        @JavascriptInterface
        public void speak(String text, String langTag, float rate, String uttId) {
            runOnUiThread(() -> speakNative(text, langTag, rate, uttId));
        }

        @JavascriptInterface
        public void stop() {
            runOnUiThread(() -> {
                pendingSpeechText = null;
                pendingSpeechUttId = null;
                if (tts != null) {
                    tts.stop();
                }
            });
        }
    }

    private void clearStaleCacheIfApkUpdated() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            long apkUpdateTime = pi.lastUpdateTime;
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            long savedTime = prefs.getLong(KEY_APK_UPDATE_TIME, 0L);
            if (apkUpdateTime != savedTime) {
                File cached = new File(getFilesDir(), CACHED_INDEX_NAME);
                if (cached.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    cached.delete();
                }
                prefs.edit().putLong(KEY_APK_UPDATE_TIME, apkUpdateTime).apply();
            }
        } catch (Exception ignored) {
        }
    }

    private void checkForWebUpdateInBackground() {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(REMOTE_INDEX_URL + "?t=" + System.currentTimeMillis());
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(8000);
                conn.setUseCaches(false);
                conn.setRequestProperty("Cache-Control", "no-cache");
                conn.setRequestProperty("User-Agent", "PtTranslator-Android");

                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return;

                byte[] remoteBytes = readAllBytes(conn.getInputStream());
                if (remoteBytes.length < 20000) return;

                String text = new String(remoteBytes, StandardCharsets.UTF_8);
                if (!text.contains("<!DOCTYPE html>") || !text.contains("</html>")) return;

                byte[] currentBytes = readCurrentlyActiveIndexBytes();
                if (currentBytes != null && Arrays.equals(sha256(remoteBytes), sha256(currentBytes))) {
                    return;
                }

                File tmpFile = new File(getFilesDir(), CACHED_INDEX_NAME + ".tmp");
                File targetFile = new File(getFilesDir(), CACHED_INDEX_NAME);
                try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                    fos.write(remoteBytes);
                    fos.flush();
                }
                if (!tmpFile.renameTo(targetFile)) {
                    try (FileOutputStream fos = new FileOutputStream(targetFile)) {
                        fos.write(remoteBytes);
                        fos.flush();
                    }
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                }

                runOnUiThread(() -> {
                    if (!isDestroyedFlag && webView != null) {
                        Toast.makeText(this, "최신 업데이트를 반영합니다!", Toast.LENGTH_SHORT).show();
                        webView.reload();
                    }
                });
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private byte[] readCurrentlyActiveIndexBytes() {
        File cached = new File(getFilesDir(), CACHED_INDEX_NAME);
        if (cached.exists() && cached.length() > 10000) {
            try (InputStream is = new FileInputStream(cached)) {
                return readAllBytes(is);
            } catch (Exception ignored) {
            }
        }
        try (InputStream is = getAssets().open("index.html")) {
            return readAllBytes(is);
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readAllBytes(InputStream is) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = is.read(chunk)) != -1) {
            buffer.write(chunk, 0, n);
        }
        return buffer.toByteArray();
    }

    private static byte[] sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return md.digest(data);
    }

    @Override
    protected void onDestroy() {
        isDestroyedFlag = true;
        activeSpeechSessionId += 1;
        destroySpeechRecognizer();
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
