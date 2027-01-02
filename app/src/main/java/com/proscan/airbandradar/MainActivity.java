package com.proscan.airbandradar;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.UiModeManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private static final int REQ_LOAD_JSON = 901;
    private static final int REQ_INSTALL_UNKNOWN = 902;
    private static final String DEFAULT_LOCAL_URL = "http://192.168.1.31:5080";
    private static final String DEFAULT_TAILSCALE_URL = "http://100.85.223.120:5080";
    private static final String GITHUB_RELEASES_API = "https://api.github.com/repos/tfjackson2000-sudo/airband-radar-apk/releases/tags/latest-apk";
    private static final String FALLBACK_APK_URL = "https://github.com/tfjackson2000-sudo/airband-radar-apk/releases/download/latest-apk/Airband-Radar.apk";

    private static volatile MainActivity sActiveInstance = null;
    private static volatile boolean sPhoneLiveAudioActive = false;
    private static volatile String sLastWorkingBaseUrl = "";

    private WebView webView;
    private LinearLayout splashOverlay;
    private TextView splashStatus;
    private Button splashRetryBtn;
    private Button splashTailscaleBtn;
    private SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private volatile String activeUrl = "";
    private volatile String activeMode = "LOCAL";
    private volatile boolean bgAudioActive = false;
    private volatile boolean isActivityResumed = false;
    private AudioManager audioManager = null;
    private BroadcastReceiver noisyReceiver = null;
    private volatile boolean waitingForTailscaleReturn = false;
    private volatile boolean usedTailscaleThisSession = false;
    private volatile boolean isOfflineOverlayVisible = false;
    private volatile int connectAttemptSeq = 0;
    private ConnectivityManager connectivityManager = null;
    private ConnectivityManager.NetworkCallback networkCallback = null;
    private File pendingInstallApkFile = null;
    private TextToSpeech tts = null;
    private volatile boolean ttsReady = false;
    private String lastSpokenText = "";
    private long lastSpokenMs = 0L;

    public static boolean isPhoneLiveAudioActive() {
        return sPhoneLiveAudioActive;
    }

    public static boolean isActivityActiveStatic() {
        return sActiveInstance != null;
    }

    public static String getActiveBaseUrlStatic(SharedPreferences sp) {
        if (sLastWorkingBaseUrl != null && !sLastWorkingBaseUrl.isEmpty()) {
            return sLastWorkingBaseUrl;
        }
        if (sp != null) {
            String ts = sp.getString("tailscale_url", DEFAULT_TAILSCALE_URL);
            if (ts != null && !ts.trim().isEmpty()) return ts.trim();
            String loc = sp.getString("local_url", DEFAULT_LOCAL_URL);
            if (loc != null && !loc.trim().isEmpty()) return loc.trim();
        }
        return DEFAULT_LOCAL_URL;
    }

    public static void stopPhoneAudioFromAuto() {
        final MainActivity inst = sActiveInstance;
        if (inst == null) return;
        inst.mainHandler.post(inst::stopPhoneAudioAndTtsFromExternal);
    }

    private void stopPhoneAudioAndTtsFromExternal() {
        bgAudioActive = false;
        sPhoneLiveAudioActive = false;
        stopNativeTts();
        abandonSharedAppAudioFocusIfIdle();
        if (webView != null) {
            try {
                webView.evaluateJavascript("try{if(window.__stopAirbandAudioFromNotif)window.__stopAirbandAudioFromNotif();}catch(e){}", null);
            } catch (Exception ignored) {}
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        try {
            int darkBg = Color.parseColor("#050A12");
            getWindow().setBackgroundDrawable(new ColorDrawable(darkBg));
            if (Build.VERSION.SDK_INT >= 21) {
                getWindow().setStatusBarColor(darkBg);
                getWindow().setNavigationBarColor(darkBg);
            }
        } catch (Exception ignored) {}
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        registerNoisyAudioReceiver();
        prefs = getSharedPreferences("airband_radar_prefs", MODE_PRIVATE);
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 102);
            } catch (Exception ignored) {}
        }
        AudioKeepAliveService.setStopAudioCallback(() -> mainHandler.post(this::stopPhoneAudioAndTtsFromExternal));

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#050A12"));

        webView = new WebView(this) {
            @Override
            protected void onWindowVisibilityChanged(int visibility) {
                super.onWindowVisibilityChanged(bgAudioActive ? View.VISIBLE : visibility);
            }
        };
        webView.setBackgroundColor(Color.parseColor("#050A12"));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= 21) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        webView.addJavascriptInterface(new RadarBridge(), "AirbandApp");
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                hideSplash();
                injectAppControls(view);
                if (isTelevisionDevice()) {
                    mainHandler.postDelayed(() -> dispatchJsRemoteKey("init"), 550L);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) {
                    mainHandler.post(() -> showOfflineRetry("Could not reach " + activeUrl));
                }
            }
        });
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        splashOverlay = buildSplashOverlay();
        root.addView(splashOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        sActiveInstance = this;
        setContentView(root);
        applyImmersiveMode();
        initTTS();
        registerNetworkFailoverCallback();
        connectSmart();
    }

    private float getSavedTtsVolume() {
        int pct = (prefs != null) ? prefs.getInt("tts_volume_pct", 55) : 55;
        pct = Math.max(10, Math.min(100, pct));
        return pct / 100.0f;
    }

    private void ensureWebViewAudioAlive() {
        mainHandler.post(() -> {
            if (webView != null) {
                try {
                    webView.evaluateJavascript("try{if(window.__ensureLiveAudioAlive)window.__ensureLiveAudioAlive();}catch(e){}", null);
                } catch (Exception ignored) {}
            }
        });
    }

    private synchronized void initTTS() {
        try {
            if (tts != null) {
                try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {}
                tts = null;
            }
            ttsReady = false;
            tts = new TextToSpeech(getApplicationContext(), status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    boolean langOk = false;
                    Locale[] tryLocales = new Locale[]{ Locale.UK, Locale.US, Locale.ENGLISH, Locale.getDefault() };
                    for (Locale loc : tryLocales) {
                        try {
                            int lr = tts.setLanguage(loc);
                            if (lr != TextToSpeech.LANG_MISSING_DATA && lr != TextToSpeech.LANG_NOT_SUPPORTED) {
                                langOk = true;
                                break;
                            }
                        } catch (Exception ignored) {}
                    }
                    try { tts.setSpeechRate(1.05f); } catch (Exception ignored) {}
                    if (Build.VERSION.SDK_INT >= 21) {
                        try {
                            tts.setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build());
                        } catch (Exception ignored) {}
                    }
                    try {
                        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                            @Override
                            public void onStart(String utteranceId) {}

                            @Override
                            public void onDone(String utteranceId) {
                                ensureWebViewAudioAlive();
                            }

                            @Override
                            public void onError(String utteranceId) {
                                ensureWebViewAudioAlive();
                            }
                        });
                    } catch (Exception ignored) {}
                    ttsReady = langOk;
                } else {
                    ttsReady = false;
                }
            });
        } catch (Exception ignored) {}
    }

    // ==================== SINGLE SHARED APP-WIDE AUDIO FOCUS MANAGER ====================
    // Using one static AudioFocusRequest + OnAudioFocusChangeListener across MainActivity,
    // AirbandAutoMediaService, and TTS guarantees internal components NEVER steal focus from each other!
    private static AudioManager sSharedAudioManager = null;
    private static AudioFocusRequest sSharedAudioFocusReq = null;
    private static final Handler sSharedFocusHandler = new Handler(Looper.getMainLooper());
    private static volatile boolean sSharedHasFocus = false;
    private static volatile boolean sSharedFocusDucked = false;
    private static volatile boolean sSharedFocusTransientLost = false;
    private static volatile long sLastPhoneAudioStartMs = 0L;
    private static volatile Context sSharedAppCtx = null;

    private static final AudioManager.OnAudioFocusChangeListener sSharedAudioFocusListener = change -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            sSharedFocusDucked = true;
            MainActivity inst = sActiveInstance;
            if (inst != null) {
                inst.stopNativeTts();
                inst.dispatchWebAudioFocusState("duck");
            }
            AirbandAutoMediaService.onSharedAppAudioFocusChange(change);
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            sSharedFocusTransientLost = true;
            sSharedFocusDucked = false;
            MainActivity inst = sActiveInstance;
            if (inst != null) {
                inst.stopNativeTts();
                inst.dispatchWebAudioFocusState("mute");
            }
            AirbandAutoMediaService.onSharedAppAudioFocusChange(change);
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            sSharedHasFocus = true;
            sSharedFocusDucked = false;
            sSharedFocusTransientLost = false;
            MainActivity inst = sActiveInstance;
            if (inst != null) {
                inst.dispatchWebAudioFocusState("normal");
                inst.ensureWebViewAudioAlive();
            }
            AirbandAutoMediaService.onSharedAppAudioFocusChange(change);
        } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
            // Guard against Chromium WebView's own AudioContext grabbing internal focus right after live PCM starts
            if (sPhoneLiveAudioActive
                    && !AirbandAutoMediaService.isAnyAutoAudioActive()
                    && (System.currentTimeMillis() - sLastPhoneAudioStartMs) < 2800L) {
                sSharedHasFocus = true;
                sSharedFocusDucked = false;
                sSharedFocusTransientLost = false;
                sSharedFocusHandler.postDelayed(() -> {
                    if (sPhoneLiveAudioActive && !AirbandAutoMediaService.isAnyAutoAudioActive()) {
                        requestSharedAppAudioFocus(sSharedAppCtx);
                    }
                }, 700L);
                return;
            }
            sSharedHasFocus = false;
            sSharedFocusDucked = false;
            sSharedFocusTransientLost = false;
            MainActivity inst = sActiveInstance;
            if (inst != null) {
                inst.stopNativeTts();
                inst.dispatchWebAudioFocusLost();
            }
            AirbandAutoMediaService.onSharedAppAudioFocusChange(change);
            abandonSharedAppAudioFocusForce();
        }
    };

    public static boolean hasSharedAudioFocus() {
        return sSharedHasFocus;
    }

    public static boolean isSharedFocusDucked() {
        return sSharedFocusDucked;
    }

    public static boolean isSharedFocusTransientLost() {
        return sSharedFocusTransientLost;
    }

    public static synchronized int requestSharedAppAudioFocus(Context ctx) {
        try {
            if (ctx != null) {
                sSharedAppCtx = ctx.getApplicationContext();
                if (sSharedAudioManager == null) {
                    sSharedAudioManager = (AudioManager) sSharedAppCtx.getSystemService(Context.AUDIO_SERVICE);
                }
            }
            if (sSharedAudioManager == null) {
                sSharedHasFocus = true;
                return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            }
            int res;
            if (Build.VERSION.SDK_INT >= 26) {
                if (sSharedAudioFocusReq == null) {
                    AudioAttributes attrs = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build();
                    sSharedAudioFocusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(attrs)
                            .setWillPauseWhenDucked(false)
                            .setAcceptsDelayedFocusGain(true)
                            .setOnAudioFocusChangeListener(sSharedAudioFocusListener, sSharedFocusHandler)
                            .build();
                }
                res = sSharedAudioManager.requestAudioFocus(sSharedAudioFocusReq);
            } else {
                res = sSharedAudioManager.requestAudioFocus(
                        sSharedAudioFocusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
            if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                sSharedHasFocus = true;
                sSharedFocusDucked = false;
                sSharedFocusTransientLost = false;
            } else if (res == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
                sSharedHasFocus = false;
                sSharedFocusTransientLost = true;
            } else {
                sSharedHasFocus = false;
            }
            return res;
        } catch (Exception ignored) {
            sSharedHasFocus = true;
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
    }

    public static synchronized void abandonSharedAppAudioFocusForce() {
        sSharedHasFocus = false;
        sSharedFocusDucked = false;
        sSharedFocusTransientLost = false;
        try {
            if (sSharedAudioManager != null) {
                if (Build.VERSION.SDK_INT >= 26 && sSharedAudioFocusReq != null) {
                    sSharedAudioManager.abandonAudioFocusRequest(sSharedAudioFocusReq);
                } else {
                    sSharedAudioManager.abandonAudioFocus(sSharedAudioFocusListener);
                }
            }
        } catch (Exception ignored) {}
    }

    public static synchronized void abandonSharedAppAudioFocusIfIdle() {
        boolean anyActive = sPhoneLiveAudioActive || AirbandAutoMediaService.isAnyAutoAudioActive();
        if (!anyActive) {
            abandonSharedAppAudioFocusForce();
        }
    }

    private void dispatchWebAudioFocusState(final String mode) {
        mainHandler.post(() -> {
            if (webView != null) {
                try {
                    webView.evaluateJavascript(
                            "try{if(window.__setAudioFocusState)window.__setAudioFocusState(" + JSONObject.quote(mode) + ");}catch(e){}",
                            null
                    );
                } catch (Exception ignored) {}
            }
        });
    }

    private void dispatchWebAudioFocusLost() {
        mainHandler.post(() -> {
            bgAudioActive = false;
            sPhoneLiveAudioActive = false;
            if (!AirbandAutoMediaService.isAnyAutoAudioActive()) {
                AudioKeepAliveService.stopServiceSafely(this);
            }
            if (webView != null) {
                try {
                    webView.evaluateJavascript(
                            "try{if(window.__onAudioFocusLost)window.__onAudioFocusLost();}catch(e){}",
                            null
                    );
                } catch (Exception ignored) {}
            }
        });
    }

    private void registerNoisyAudioReceiver() {
        try {
            noisyReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent != null && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                        if (bgAudioActive) {
                            stopNativeTts();
                            dispatchWebAudioFocusLost();
                            abandonSharedAppAudioFocusIfIdle();
                        }
                    }
                }
            };
            IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(noisyReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(noisyReceiver, f);
            }
        } catch (Exception ignored) {}
    }

    private void speakNativeTts(final String rawText, final boolean force) {
        if (rawText == null) return;
        final String clean = rawText.trim();
        if (clean.isEmpty()) return;
        if (!force) {
            if (sSharedFocusTransientLost || sSharedFocusDucked) return;
            if (bgAudioActive) {
                if (!sSharedHasFocus) return;
            } else {
                // If live audio is OFF, only allow TTS when app is visible AND no other audio/radio app is active
                if (!isActivityResumed) return;
                try {
                    if (audioManager != null && audioManager.isMusicActive()) return;
                } catch (Exception ignored) {}
            }
        }
        long now = System.currentTimeMillis();
        if (!force && clean.equalsIgnoreCase(lastSpokenText) && (now - lastSpokenMs) < 1500L) {
            return;
        }
        lastSpokenText = clean;
        lastSpokenMs = now;
        if (tts == null || !ttsReady) {
            initTTS();
            mainHandler.postDelayed(() -> speakDirect(clean), 800L);
            return;
        }
        speakDirect(clean);
    }

    private void speakDirect(final String clean) {
        if (tts == null || !ttsReady) return;
        try {
            int res;
            if (Build.VERSION.SDK_INT >= 21) {
                Bundle params = new Bundle();
                params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, getSavedTtsVolume());
                res = tts.speak(clean, TextToSpeech.QUEUE_FLUSH, params, "airband_tts_" + System.currentTimeMillis());
            } else {
                res = tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null);
            }
            if (res != TextToSpeech.SUCCESS) {
                initTTS();
            }
        } catch (Exception ignored) {}
    }

    private void stopNativeTts() {
        try {
            if (tts != null) tts.stop();
        } catch (Exception ignored) {}
    }

    private void styleSplashTvButton(Button btn, int normalBg, int focusedBg) {
        float d = getResources().getDisplayMetrics().density;
        GradientDrawable norm = new GradientDrawable();
        norm.setColor(normalBg);
        norm.setCornerRadius(10f * d);
        norm.setStroke((int) (1.5f * d), Color.parseColor("#475569"));

        GradientDrawable foc = new GradientDrawable();
        foc.setColor(focusedBg);
        foc.setCornerRadius(10f * d);
        foc.setStroke((int) (3.5f * d), Color.parseColor("#FACC15"));

        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_focused}, foc);
        sld.addState(new int[]{android.R.attr.state_pressed}, foc);
        sld.addState(new int[]{}, norm);

        btn.setBackground(sld);
        btn.setTextColor(Color.WHITE);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setFocusable(true);
        btn.setFocusableInTouchMode(false);
        btn.setPadding((int) (16 * d), (int) (10 * d), (int) (16 * d), (int) (10 * d));
    }

    private LinearLayout buildSplashOverlay() {
        float d = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(Color.parseColor("#050A12"));
        box.setPadding((int) (24 * d), (int) (24 * d), (int) (24 * d), (int) (24 * d));

        TextView title = new TextView(this);
        title.setText("SWANSEA AIRBAND RADAR");
        title.setTextColor(Color.parseColor("#38BDF8"));
        title.setTextSize(19f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        box.addView(title);

        splashStatus = new TextView(this);
        splashStatus.setText("Finding local / Tailscale radar server...");
        splashStatus.setTextColor(Color.parseColor("#94A3B8"));
        splashStatus.setTextSize(13f);
        splashStatus.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) (10 * d);
        lp.bottomMargin = (int) (18 * d);
        box.addView(splashStatus, lp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);

        splashRetryBtn = new Button(this);
        splashRetryBtn.setText("RETRY");
        styleSplashTvButton(splashRetryBtn, Color.parseColor("#1E293B"), Color.parseColor("#0284C7"));
        splashRetryBtn.setOnClickListener(v -> connectSmart());
        row.addView(splashRetryBtn);

        Button cfgBtn = new Button(this);
        cfgBtn.setText("SERVER URLS");
        styleSplashTvButton(cfgBtn, Color.parseColor("#1E293B"), Color.parseColor("#0284C7"));
        cfgBtn.setOnClickListener(v -> showServerConfigDialog());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = (int) (10 * d);
        row.addView(cfgBtn, clp);

        Button exitBtn = new Button(this);
        exitBtn.setText("EXIT");
        styleSplashTvButton(exitBtn, Color.parseColor("#991B1B"), Color.parseColor("#DC2626"));
        exitBtn.setOnClickListener(v -> closeAndExitApp());
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        elp.leftMargin = (int) (10 * d);
        row.addView(exitBtn, elp);

        box.addView(row);

        splashTailscaleBtn = new Button(this);
        splashTailscaleBtn.setText("OPEN TAILSCALE & CONNECT");
        styleSplashTvButton(splashTailscaleBtn, Color.parseColor("#0369A1"), Color.parseColor("#0EA5E9"));
        splashTailscaleBtn.setVisibility(View.GONE);
        splashTailscaleBtn.setOnClickListener(v -> openTailscaleAppForConnect());
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = (int) (14 * d);
        box.addView(splashTailscaleBtn, tlp);

        return box;
    }

    private void hideSplash() {
        mainHandler.post(() -> {
            isOfflineOverlayVisible = false;
            waitingForTailscaleReturn = false;
            if (splashTailscaleBtn != null) splashTailscaleBtn.setVisibility(View.GONE);
            if (splashOverlay != null) splashOverlay.setVisibility(View.GONE);
        });
    }

    private void showOfflineRetry(String msg) {
        showOfflineRetry(msg, !cleanUrl(prefs.getString("tailscale_url", DEFAULT_TAILSCALE_URL)).isEmpty());
    }

    private void showOfflineRetry(String msg, boolean showTailscaleButton) {
        mainHandler.post(() -> {
            isOfflineOverlayVisible = true;
            if (splashOverlay != null) splashOverlay.setVisibility(View.VISIBLE);
            if (splashStatus != null) splashStatus.setText(msg);
            if (splashTailscaleBtn != null) {
                splashTailscaleBtn.setVisibility(showTailscaleButton ? View.VISIBLE : View.GONE);
            }
            if (splashRetryBtn != null) {
                splashRetryBtn.requestFocus();
            }
        });
    }

    private void setSplashProgress(final String msg) {
        mainHandler.post(() -> {
            if (splashOverlay != null) splashOverlay.setVisibility(View.VISIBLE);
            if (splashStatus != null) splashStatus.setText(msg);
            if (splashTailscaleBtn != null) splashTailscaleBtn.setVisibility(View.GONE);
        });
    }

    private String cleanUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replaceAll("/+$", "");
        if (!s.isEmpty() && !s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://" + s;
        }
        return s;
    }

    private boolean isVpnActive() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    for (Network net : cm.getAllNetworks()) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private Network findActiveWifiNetwork() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    for (Network net : cm.getAllNetworks()) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                            return net;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private boolean sendTailscaleConnectBroadcast() {
        try {
            usedTailscaleThisSession = true;
            Intent i = new Intent("com.tailscale.ipn.CONNECT_VPN");
            i.setComponent(new ComponentName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"));
            i.setPackage("com.tailscale.ipn");
            sendBroadcast(i);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean sendTailscaleDisconnectBroadcast() {
        try {
            Intent i = new Intent("com.tailscale.ipn.DISCONNECT_VPN");
            i.setComponent(new ComponentName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"));
            i.setPackage("com.tailscale.ipn");
            sendBroadcast(i);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void openTailscaleAppForConnect() {
        waitingForTailscaleReturn = true;
        sendTailscaleConnectBroadcast();
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage("com.tailscale.ipn");
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
                Toast.makeText(this, "Turn Tailscale ON, then switch back to Airband Radar", Toast.LENGTH_LONG).show();
                return;
            }
        } catch (Exception ignored) {}
        Toast.makeText(this, "Tailscale app not found — please install or enable Tailscale", Toast.LENGTH_LONG).show();
    }

    private boolean probeRadarServer(String baseUrl, int timeoutMs, Network boundNetwork) {
        if (baseUrl == null || baseUrl.isEmpty()) return false;
        HttpURLConnection c = null;
        try {
            URL u = new URL(baseUrl + "/api/state");
            c = (boundNetwork != null && Build.VERSION.SDK_INT >= 21)
                    ? (HttpURLConnection) boundNetwork.openConnection(u)
                    : (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setUseCaches(false);
            c.setRequestMethod("GET");
            if (c.getResponseCode() == 200) return true;
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        Socket sock = null;
        try {
            URL u = new URL(baseUrl);
            String host = u.getHost();
            int port = u.getPort() != -1 ? u.getPort() : (u.getProtocol().equalsIgnoreCase("https") ? 443 : 80);
            sock = (boundNetwork != null && Build.VERSION.SDK_INT >= 21)
                    ? boundNetwork.getSocketFactory().createSocket()
                    : new Socket();
            sock.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (sock != null) {
                try { sock.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void registerNetworkFailoverCallback() {
        try {
            connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager != null && Build.VERSION.SDK_INT >= 24) {
                networkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        handleNetworkTransition();
                    }

                    @Override
                    public void onLost(Network network) {
                        handleNetworkTransition();
                    }
                };
                connectivityManager.registerDefaultNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) {}
    }

    private void handleNetworkTransition() {
        mainHandler.removeCallbacks(networkTransitionTask);
        mainHandler.postDelayed(networkTransitionTask, 1100L);
    }

    private final Runnable networkTransitionTask = () -> {
        if (isFinishing() || isDestroyed()) return;
        if (isOfflineOverlayVisible) {
            connectSmart();
            return;
        }
        final String cur = activeUrl;
        if (cur == null || cur.isEmpty()) return;
        executor.execute(() -> {
            // Check if current URL is still reachable; if not (e.g. left home Wi-Fi onto 4G/5G), fail over automatically!
            if (probeRadarServer(cur, 1800, null)) {
                mainHandler.post(() -> {
                    if (webView != null) {
                        try {
                            webView.evaluateJavascript("try{if(window.__onNetworkReconnected)window.__onNetworkReconnected();}catch(e){}", null);
                        } catch (Exception ignored) {}
                    }
                });
            } else {
                mainHandler.post(this::connectSmart);
            }
        });
    };

    private void connectSmart() {
        final int myAttempt = ++connectAttemptSeq;
        final String localUrl = cleanUrl(prefs.getString("local_url", DEFAULT_LOCAL_URL));
        final String tsUrl = cleanUrl(prefs.getString("tailscale_url", DEFAULT_TAILSCALE_URL));
        setSplashProgress("Checking Local Wi-Fi / Tailscale...");

        executor.execute(() -> {
            if (myAttempt != connectAttemptSeq) return;
            Network wifiNet = findActiveWifiNetwork();

            // 1. Only probe Local LAN IP when actually on Wi-Fi (saves ~1.5s on 4G/5G mobile data!)
            if (wifiNet != null && !localUrl.isEmpty()) {
                setSplashProgress("Checking Home Wi-Fi (" + localUrl + ")...");
                if (probeRadarServer(localUrl, 1500, wifiNet)) {
                    if (myAttempt != connectAttemptSeq) return;
                    loadConnectedUrl(localUrl, "LOCAL");
                    return;
                }
            }

            // 2. Local failed or on mobile data -> try Tailscale (auto-starting VPN if currently OFF!)
            if (!tsUrl.isEmpty()) {
                if (isVpnActive()) {
                    setSplashProgress("Connecting via Tailscale (" + tsUrl + ")...");
                    if (probeRadarServer(tsUrl, 2600, null)) {
                        if (myAttempt != connectAttemptSeq) return;
                        loadConnectedUrl(tsUrl, "TAILSCALE");
                        return;
                    }
                } else {
                    setSplashProgress("Away from home — starting Tailscale VPN...");
                    sendTailscaleConnectBroadcast();
                    long deadline = System.currentTimeMillis() + 7500L;
                    while (System.currentTimeMillis() < deadline) {
                        if (myAttempt != connectAttemptSeq) return;
                        try { Thread.sleep(750L); } catch (InterruptedException ignored) { break; }
                        if (isVpnActive()) {
                            setSplashProgress("Tailscale active — connecting to radar...");
                            if (probeRadarServer(tsUrl, 2400, null)) {
                                if (myAttempt != connectAttemptSeq) return;
                                loadConnectedUrl(tsUrl, "TAILSCALE");
                                return;
                            }
                        }
                    }
                }
            }

            if (myAttempt != connectAttemptSeq) return;
            boolean vpnNow = isVpnActive();
            if (!tsUrl.isEmpty() && !vpnNow) {
                showOfflineRetry(
                        "Tailscale VPN is OFF.\nTap 'OPEN TAILSCALE & CONNECT' below — Airband Radar will connect automatically when you switch back.",
                        true
                );
            } else {
                showOfflineRetry(
                        "Could not reach Airband Radar on Local Wi-Fi or Tailscale.\nCheck PC radar (:5080) or Tailscale.",
                        !tsUrl.isEmpty()
                );
            }
        });
    }

    private void loadConnectedUrl(final String url, final String mode) {
        activeUrl = url;
        activeMode = mode;
        if ("TAILSCALE".equals(mode)) usedTailscaleThisSession = true;
        sLastWorkingBaseUrl = url;
        mainHandler.post(() -> {
            isOfflineOverlayVisible = false;
            if (splashStatus != null) splashStatus.setText("Loading (" + mode + "): " + url);
            if (webView != null) webView.loadUrl(url);
        });
    }

    private String getInstalledVersionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null && pi.versionName != null && !pi.versionName.trim().isEmpty()) {
                return pi.versionName.trim();
            }
        } catch (Exception ignored) {}
        return "1.0.0";
    }

    private void injectAppControls(WebView wv) {
        String savedCfg = prefs.getString("saved_radar_cfg_json", "");
        String js = "(function(){"
                + "try{"
                + "var wb=document.getElementById('btn-wake');"
                + "if(wb){wb.textContent='AWAKE';wb.classList.add('on');}"
                + "var host=document.getElementById('app-win-controls')||document.querySelector('.pills');"
                + "if(host){"
                + "  if(host.id==='app-win-controls')host.style.display='flex';"
                + "  var nb=document.getElementById('btn-apk-net');"
                + "  if(!nb){"
                + "    nb=document.createElement('button');"
                + "    nb.id='btn-apk-net';nb.type='button';nb.className='win-btn net-btn';"
                + "    nb.onclick=function(){if(window.AirbandApp)window.AirbandApp.openServerDialog();};"
                + "    host.appendChild(nb);"
                + "  }"
                + "  nb.textContent=" + JSONObject.quote(activeMode) + ";"
                + "  if(!document.getElementById('btn-apk-min')){"
                + "    var mb=document.createElement('button');"
                + "    mb.id='btn-apk-min';mb.type='button';mb.className='win-btn min-btn';"
                + "    mb.textContent='MIN';mb.title='Minimise App';"
                + "    mb.onclick=function(){"
                + "      if(navigator.vibrate)try{navigator.vibrate(20);}catch(e){}"
                + "      if(window.AirbandApp&&window.AirbandApp.minimizeApp)window.AirbandApp.minimizeApp();"
                + "    };"
                + "    host.appendChild(mb);"
                + "  }"
                + "  if(!document.getElementById('btn-apk-exit')){"
                + "    var eb=document.createElement('button');"
                + "    eb.id='btn-apk-exit';eb.type='button';eb.className='win-btn exit-btn';"
                + "    eb.textContent='EXIT';eb.title='Clean Exit App';"
                + "    eb.onclick=function(){"
                + "      if(typeof window.__airbandCleanExit==='function'){window.__airbandCleanExit();return;}"
                + "      try{var la=document.getElementById('live-audio');if(la){la.pause();la.removeAttribute('src');la.load();}}catch(e){}"
                + "      try{var ra=document.getElementById('rec-audio');if(ra){ra.pause();ra.removeAttribute('src');}}catch(e){}"
                + "      if(navigator.vibrate)try{navigator.vibrate(25);}catch(e){}"
                + "      if(window.AirbandApp&&window.AirbandApp.exitApp)window.AirbandApp.exitApp();"
                + "    };"
                + "    host.appendChild(eb);"
                + "  }"
                + "}"
                + "var savedJson=" + JSONObject.quote(savedCfg) + ";"
                + "if(savedJson&&typeof window.__applyRestoredSettingsJson==='function'){"
                + "  window.__applyRestoredSettingsJson(savedJson,false);"
                + "}"
                + "if(typeof window.__syncAirbandApkUi==='function'){"
                + "  window.__syncAirbandApkUi();"
                + "}else{"
                + "  var card=document.querySelector('#cfg-modal .cfg-card');"
                + "  if(card&&!document.getElementById('cfg-apk-sec')){"
                + "    var sec=document.createElement('div');"
                + "    sec.id='cfg-apk-sec';sec.className='cfg-sec';sec.style.marginTop='11px';sec.style.marginBottom='0';"
                + "    sec.innerHTML='<div class=\"cfg-lbl\">ANDROID APP (v'+" + JSONObject.quote(getInstalledVersionName()) + "+')</div>'"
                + "      +'<div class=\"cfg-row\">'"
                + "      +'<button class=\"cfg-chip on\" id=\"cfg-check-update\" type=\"button\">CHECK FOR UPDATES</button>'"
                + "      +'<button class=\"cfg-chip\" id=\"cfg-server-urls\" type=\"button\">SERVER URLS</button>'"
                + "      +'</div>'"
                + "      +'<div class=\"cfg-row\" style=\"margin-top:6px\">'"
                + "      +'<button class=\"cfg-chip\" id=\"cfg-min-app\" type=\"button\" style=\"border-color:#fcd34d;background:rgba(180,83,9,0.65);color:#fff\">MINIMISE</button>'"
                + "      +'<button class=\"cfg-chip\" id=\"cfg-exit-app\" type=\"button\" style=\"border-color:#fca5a5;background:rgba(185,28,28,0.55);color:#fff\">EXIT APP</button>'"
                + "      +'</div>';"
                + "    card.appendChild(sec);"
                + "    var ub=document.getElementById('cfg-check-update');"
                + "    if(ub)ub.onclick=function(){var m=document.getElementById('cfg-modal');if(m)m.classList.remove('open');if(window.AirbandApp&&window.AirbandApp.checkAppUpdate)window.AirbandApp.checkAppUpdate();};"
                + "    var sb=document.getElementById('cfg-server-urls');"
                + "    if(sb)sb.onclick=function(){var m=document.getElementById('cfg-modal');if(m)m.classList.remove('open');if(window.AirbandApp)window.AirbandApp.openServerDialog();};"
                + "    var mib=document.getElementById('cfg-min-app');"
                + "    if(mib)mib.onclick=function(){var m=document.getElementById('cfg-modal');if(m)m.classList.remove('open');if(window.AirbandApp&&window.AirbandApp.minimizeApp)window.AirbandApp.minimizeApp();};"
                + "    var xb=document.getElementById('cfg-exit-app');"
                + "    if(xb)xb.onclick=function(){if(window.AirbandApp&&window.AirbandApp.exitApp)window.AirbandApp.exitApp();};"
                + "  }"
                + "}"
                + "}catch(e){}"
                + "})();";
        wv.evaluateJavascript(js, null);
    }

    private void saveBackupJsonToDownloads(final String cfgJson, final boolean showToast) {
        try {
            String cleanCfg = (cfgJson != null && !cfgJson.trim().isEmpty())
                    ? cfgJson.trim()
                    : prefs.getString("saved_radar_cfg_json", "{}");
            JSONObject cfgObj;
            try {
                cfgObj = new JSONObject(cleanCfg);
            } catch (Exception ignored) {
                cfgObj = new JSONObject();
            }

            JSONObject root = new JSONObject();
            root.put("app", "AirbandRadar");
            root.put("version", getInstalledVersionName());
            root.put("saved_at", System.currentTimeMillis());
            root.put("local_url", prefs.getString("local_url", DEFAULT_LOCAL_URL));
            root.put("tailscale_url", prefs.getString("tailscale_url", DEFAULT_TAILSCALE_URL));
            root.put("tts_enabled", prefs.getBoolean("tts_enabled", cfgObj.optBoolean("ttsOn", false)));
            root.put("tts_volume_pct", Math.max(10, Math.min(100, prefs.getInt("tts_volume_pct", cfgObj.optInt("ttsVolPct", 55)))));
            root.put("radar_settings", cfgObj);

            prefs.edit()
                    .putString("saved_radar_cfg_json", cfgObj.toString())
                    .putString("last_backup_json", root.toString())
                    .apply();

            byte[] bytes = root.toString(2).getBytes(StandardCharsets.UTF_8);
            boolean written = false;
            if (Build.VERSION.SDK_INT >= 29) {
                Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                try {
                    Cursor c = getContentResolver().query(
                            collection,
                            new String[]{MediaStore.MediaColumns._ID},
                            MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                            new String[]{"airband_radar_backup%"},
                            null
                    );
                    if (c != null) {
                        while (c.moveToNext()) {
                            long id = c.getLong(0);
                            Uri delUri = ContentUris.withAppendedId(collection, id);
                            try { getContentResolver().delete(delUri, null, null); } catch (Exception ignored) {}
                        }
                        c.close();
                    }
                } catch (Exception ignored) {}

                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, "airband_radar_backup.json");
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);

                Uri uri = getContentResolver().insert(collection, values);
                if (uri != null) {
                    try (OutputStream os = getContentResolver().openOutputStream(uri, "w")) {
                        if (os != null) {
                            os.write(bytes);
                            written = true;
                        }
                    }
                    values.clear();
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    getContentResolver().update(uri, values, null, null);
                }
            }

            if (!written) {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists()) dir.mkdirs();
                File file = new File(dir, "airband_radar_backup.json");
                if (file.exists()) file.delete();
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    fos.write(bytes);
                }
            }

            if (showToast) {
                Toast.makeText(this, "Saved settings & URLs to Downloads/airband_radar_backup.json", Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            if (showToast) {
                Toast.makeText(this, "Backup error: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }

    private void openBackupJsonPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_LOAD_JSON);
        } catch (Exception e) {
            Toast.makeText(this, "Could not open file picker", Toast.LENGTH_SHORT).show();
        }
    }

    private void restoreFromJsonString(final String jsonStr) {
        try {
            JSONObject root = new JSONObject(jsonStr);
            String loc = cleanUrl(root.optString("local_url", ""));
            String ts = cleanUrl(root.optString("tailscale_url", ""));
            JSONObject radarCfg = root.optJSONObject("radar_settings");
            if (radarCfg == null && (root.has("mapMode") || root.has("zoomMode") || root.has("ttsMode"))) {
                radarCfg = root;
            }

            String prevLoc = prefs.getString("local_url", DEFAULT_LOCAL_URL);
            String prevTs = prefs.getString("tailscale_url", DEFAULT_TAILSCALE_URL);
            boolean urlsChanged = false;

            SharedPreferences.Editor ed = prefs.edit();
            if (!loc.isEmpty()) {
                ed.putString("local_url", loc);
                if (!loc.equals(prevLoc)) urlsChanged = true;
            }
            if (!ts.isEmpty()) {
                ed.putString("tailscale_url", ts);
                if (!ts.equals(prevTs)) urlsChanged = true;
            }
            if (root.has("tts_enabled")) {
                ed.putBoolean("tts_enabled", root.optBoolean("tts_enabled", false));
            } else if (radarCfg != null && radarCfg.has("ttsOn")) {
                ed.putBoolean("tts_enabled", radarCfg.optBoolean("ttsOn", false));
            }
            if (root.has("tts_volume_pct")) {
                ed.putInt("tts_volume_pct", Math.max(10, Math.min(100, root.optInt("tts_volume_pct", 55))));
            } else if (radarCfg != null && radarCfg.has("ttsVolPct")) {
                ed.putInt("tts_volume_pct", Math.max(10, Math.min(100, radarCfg.optInt("ttsVolPct", 55))));
            }
            String cfgStr = "";
            if (radarCfg != null) {
                cfgStr = radarCfg.toString();
                ed.putString("saved_radar_cfg_json", cfgStr);
            }
            ed.putString("last_backup_json", root.toString());
            ed.apply();

            Toast.makeText(this, "Airband Radar settings restored!", Toast.LENGTH_SHORT).show();
            if (urlsChanged) {
                connectSmart();
            } else if (webView != null && !cfgStr.isEmpty()) {
                final String applyJs = "try{if(typeof window.__applyRestoredSettingsJson==='function')window.__applyRestoredSettingsJson("
                        + JSONObject.quote(cfgStr) + ",true);}catch(e){}";
                webView.evaluateJavascript(applyJs, null);
            }
        } catch (Exception e) {
            Toast.makeText(this, "Invalid Airband Radar JSON backup file", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_INSTALL_UNKNOWN) {
            if (pendingInstallApkFile != null && pendingInstallApkFile.exists()) {
                File f = pendingInstallApkFile;
                pendingInstallApkFile = null;
                if (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls()) {
                    launchApkInstaller(f);
                } else {
                    Toast.makeText(this, "Install permission not enabled yet", Toast.LENGTH_SHORT).show();
                }
            }
            return;
        }
        if (requestCode == REQ_LOAD_JSON && resultCode == RESULT_OK && data != null && data.getData() != null) {
            try (InputStream is = getContentResolver().openInputStream(data.getData())) {
                if (is != null) {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line);
                    }
                    restoreFromJsonString(sb.toString());
                }
            } catch (Exception e) {
                Toast.makeText(this, "Failed to read backup file", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void showServerConfigDialog() {
        float d = getResources().getDisplayMetrics().density;
        LinearLayout lay = new LinearLayout(this);
        lay.setOrientation(LinearLayout.VERTICAL);
        lay.setPadding((int) (18 * d), (int) (12 * d), (int) (18 * d), (int) (6 * d));

        TextView l1 = new TextView(this);
        l1.setText("Home Wi-Fi URL:");
        lay.addView(l1);
        final EditText edLoc = new EditText(this);
        edLoc.setText(prefs.getString("local_url", DEFAULT_LOCAL_URL));
        edLoc.setSingleLine(true);
        lay.addView(edLoc);

        TextView l2 = new TextView(this);
        l2.setText("Tailscale URL:");
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = (int) (8 * d);
        lay.addView(l2, lp2);
        final EditText edTs = new EditText(this);
        edTs.setText(prefs.getString("tailscale_url", DEFAULT_TAILSCALE_URL));
        edTs.setSingleLine(true);
        lay.addView(edTs);

        new AlertDialog.Builder(this)
                .setTitle("Airband Radar Server (" + activeMode + ")")
                .setView(lay)
                .setPositiveButton("Save & Connect", (dlg, w) -> {
                    prefs.edit()
                            .putString("local_url", cleanUrl(edLoc.getText().toString()))
                            .putString("tailscale_url", cleanUrl(edTs.getText().toString()))
                            .apply();
                    connectSmart();
                })
                .setNeutralButton("Check APK Update", (dlg, w) -> checkForApkUpdate())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void checkForApkUpdate() {
        Toast.makeText(this, "Checking GitHub Releases...", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            String installedVer = getInstalledVersionName();
            int installedBuild = 0;
            try {
                Matcher im = Pattern.compile("(\\d+)\\s*$").matcher(installedVer);
                if (im.find()) installedBuild = Integer.parseInt(im.group(1));
            } catch (Exception ignored) {}

            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(GITHUB_RELEASES_API).openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(7000);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "Airband-Radar-APK");
                int code = conn.getResponseCode();
                if (code != 200) {
                    final int fCode = code;
                    mainHandler.post(() -> Toast.makeText(MainActivity.this, "Update check failed (HTTP " + fCode + ")", Toast.LENGTH_LONG).show());
                    return;
                }
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                JSONObject rel = new JSONObject(sb.toString());
                String body = rel.optString("body", "");
                String remoteVer = "Latest";
                int remoteBuild = -1;
                Matcher rm = Pattern.compile("Version\\s+([0-9]+\\.[0-9]+\\.([0-9]+))").matcher(body);
                if (rm.find()) {
                    remoteVer = rm.group(1);
                    remoteBuild = Integer.parseInt(rm.group(2));
                }
                String downloadUrl = FALLBACK_APK_URL;
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a != null && a.optString("name", "").toLowerCase(Locale.ROOT).endsWith(".apk")) {
                            String dl = a.optString("browser_download_url", "");
                            if (!dl.isEmpty()) {
                                downloadUrl = dl;
                                break;
                            }
                        }
                    }
                }
                final String fInstalled = installedVer;
                final String fRemote = remoteVer;
                final boolean hasNewer = (remoteBuild > 0 && remoteBuild > installedBuild);
                final String fUrl = downloadUrl;
                mainHandler.post(() -> {
                    AlertDialog.Builder dlg = new AlertDialog.Builder(MainActivity.this);
                    if (hasNewer) {
                        dlg.setTitle("Update Available: v" + fRemote)
                                .setMessage("A newer Airband Radar APK is ready.\n\nInstalled: v" + fInstalled + "\nLatest on GitHub: v" + fRemote + "\n\nTap Download & Install to update inside the app.")
                                .setPositiveButton("Download & Install", (d, w) -> startInAppApkDownload(fUrl, fRemote))
                                .setNegativeButton("Later", null);
                    } else {
                        dlg.setTitle("Up to Date (v" + fInstalled + ")")
                                .setMessage("You already have the latest release.\n\nInstalled: v" + fInstalled + "\nGitHub Release: v" + fRemote)
                                .setPositiveButton("OK", null)
                                .setNeutralButton("Re-download & Install", (d, w) -> startInAppApkDownload(fUrl, fRemote));
                    }
                    dlg.show();
                });
            } catch (Exception e) {
                mainHandler.post(() -> Toast.makeText(MainActivity.this, "Update check error: " + e.getMessage(), Toast.LENGTH_LONG).show());
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
            }
        });
    }

    private HttpURLConnection openWithRedirects(String urlStr, int connectMs, int readMs) throws IOException {
        String current = urlStr;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setRequestMethod("GET");
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setRequestProperty("User-Agent", "Airband-Radar-APK/" + getInstalledVersionName());
            c.setRequestProperty("Cache-Control", "no-cache");
            int status = c.getResponseCode();
            if (status == HttpURLConnection.HTTP_MOVED_PERM
                    || status == HttpURLConnection.HTTP_MOVED_TEMP
                    || status == HttpURLConnection.HTTP_SEE_OTHER
                    || status == 307
                    || status == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) throw new IOException("Redirect without Location");
                current = new URL(new URL(current), loc).toString();
            } else {
                return c;
            }
        }
        throw new IOException("Too many redirects");
    }

    private boolean isValidApkFile(File f) {
        if (f == null || !f.exists() || f.length() < 5000L) return false;
        try (FileInputStream fis = new FileInputStream(f)) {
            return fis.read() == 'P' && fis.read() == 'K';
        } catch (Exception e) {
            return false;
        }
    }

    private void startInAppApkDownload(final String apkUrl, final String versionLabel) {
        final float d = getResources().getDisplayMetrics().density;
        LinearLayout lay = new LinearLayout(this);
        lay.setOrientation(LinearLayout.VERTICAL);
        lay.setPadding((int) (20 * d), (int) (16 * d), (int) (20 * d), (int) (8 * d));

        final TextView statusTv = new TextView(this);
        statusTv.setText("Connecting to GitHub Releases...");
        statusTv.setTextSize(14f);
        lay.addView(statusTv);

        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(true);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = (int) (12 * d);
        lay.addView(bar, blp);

        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AlertDialog progDlg = new AlertDialog.Builder(this)
                .setTitle("Downloading v" + (versionLabel != null ? versionLabel : "Latest"))
                .setView(lay)
                .setCancelable(false)
                .setNegativeButton("Cancel", (dlg, w) -> cancelled.set(true))
                .create();
        progDlg.show();

        executor.execute(() -> {
            HttpURLConnection conn = null;
            File tmpFile = null;
            try {
                File dir = new File(getCacheDir(), ApkFileProvider.APK_DIR);
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create updates folder");
                tmpFile = new File(dir, ApkFileProvider.APK_NAME + ".tmp");
                File outFile = new File(dir, ApkFileProvider.APK_NAME);
                if (tmpFile.exists()) tmpFile.delete();

                conn = openWithRedirects(apkUrl, 15000, 45000);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) throw new IOException("HTTP " + code);

                long total = Build.VERSION.SDK_INT >= 24 ? conn.getContentLengthLong() : conn.getContentLength();
                long read = 0L;
                int lastPct = -1;
                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream out = new FileOutputStream(tmpFile)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (cancelled.get()) throw new IOException("Download cancelled");
                        out.write(buf, 0, n);
                        read += n;
                        final long fRead = read;
                        final long fTotal = total;
                        final int pct = fTotal > 0 ? (int) Math.min(100, (fRead * 100L) / fTotal) : -1;
                        if (pct != lastPct || fTotal <= 0) {
                            lastPct = pct;
                            mainHandler.post(() -> {
                                if (fTotal > 0) {
                                    bar.setIndeterminate(false);
                                    bar.setProgress(pct);
                                    statusTv.setText(String.format(Locale.UK, "Downloading... %d%% (%d KB / %d KB)",
                                            pct, Math.max(1, fRead / 1024), Math.max(1, fTotal / 1024)));
                                } else {
                                    statusTv.setText(String.format(Locale.UK, "Downloading... %d KB", Math.max(1, fRead / 1024)));
                                }
                            });
                        }
                    }
                    out.flush();
                }

                if (!isValidApkFile(tmpFile)) {
                    tmpFile.delete();
                    throw new IOException("Downloaded file is not a valid APK");
                }
                if (outFile.exists()) outFile.delete();
                if (!tmpFile.renameTo(outFile)) throw new IOException("Could not save downloaded APK");

                final File readyFile = outFile;
                mainHandler.post(() -> {
                    try { progDlg.dismiss(); } catch (Exception ignored) {}
                    installDownloadedApk(readyFile);
                });
            } catch (Exception e) {
                if (tmpFile != null && tmpFile.exists()) {
                    try { tmpFile.delete(); } catch (Exception ignored) {}
                }
                final boolean wasCancelled = cancelled.get();
                final String errMsg = e.getMessage();
                mainHandler.post(() -> {
                    try { progDlg.dismiss(); } catch (Exception ignored) {}
                    if (!wasCancelled) {
                        Toast.makeText(MainActivity.this, "Update download failed: " + errMsg, Toast.LENGTH_LONG).show();
                    }
                });
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
            }
        });
    }

    private void installDownloadedApk(final File apkFile) {
        if (apkFile == null || !apkFile.exists()) return;
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            pendingInstallApkFile = apkFile;
            new AlertDialog.Builder(this)
                    .setTitle("Allow App Updates")
                    .setMessage("Please enable \"Allow from this source\" for Airband Radar so it can install updates directly inside the app.")
                    .setPositiveButton("Open Settings", (d, w) -> {
                        try {
                            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + getPackageName()));
                            startActivityForResult(i, REQ_INSTALL_UNKNOWN);
                        } catch (Exception e) {
                            Toast.makeText(this, "Could not open install settings", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        launchApkInstaller(apkFile);
    }

    private void launchApkInstaller(final File apkFile) {
        try {
            Uri apkUri = ApkFileProvider.getApkUri();
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Could not launch installer: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void setBgServiceRunning(final boolean enable) {
        if (enable) {
            sLastPhoneAudioStartMs = System.currentTimeMillis();
            bgAudioActive = true;
            sPhoneLiveAudioActive = true;
            AirbandAutoMediaService.stopAutoStreamIfPhoneActive();
            int res = requestSharedAppAudioFocus(this);
            if (res == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
                dispatchWebAudioFocusLost();
                return;
            }
            dispatchWebAudioFocusState(sSharedFocusTransientLost ? "mute" : (sSharedFocusDucked ? "duck" : "normal"));
            AudioKeepAliveService.updateNotificationState(
                    this,
                    "Airband Radar • Live Audio (" + activeMode + ")",
                    "Live scanner audio & TTS active in background",
                    true
            );
        } else {
            bgAudioActive = false;
            sPhoneLiveAudioActive = false;
            stopNativeTts();
            abandonSharedAppAudioFocusIfIdle();
            if (!AirbandAutoMediaService.isAnyAutoAudioActive()) {
                AudioKeepAliveService.stopServiceSafely(this);
            }
        }
    }

    private volatile boolean exitingApp = false;

    private JSONObject fetchScannerBanksJson(String baseUrl) {
        String[] paths = new String[] { "/api/banks", "/api/state" };
        for (String path : paths) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(baseUrl + path).openConnection();
                conn.setConnectTimeout(3500);
                conn.setReadTimeout(4500);
                conn.setUseCaches(false);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                if (code == 404) continue;
                if (code != 200) return null;
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int n;
                    while ((n = br.read(buf)) != -1) sb.append(buf, 0, n);
                }
                JSONObject st = new JSONObject(sb.toString());
                JSONObject banks = st.optJSONObject("scannerBanks");
                if (banks != null) return banks;
            } catch (Exception ignored) {
                if ("/api/banks".equals(path)) return null;
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
            }
        }
        return null;
    }

    private String revertScannerToAwaySync(String baseUrl) {
        if (baseUrl == null || baseUrl.isEmpty()) return "offline";
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(baseUrl + "/api/banks").openConnection();
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(4500);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            byte[] body = "{\"action\":\"set\",\"banks\":[\"6\",\"7\",\"8\",\"9\",\"0\"],\"onlyIfBank1\":true}".getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
                os.flush();
            }
            if (conn.getResponseCode() != 200) return "offline";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[1024];
                int n;
                while ((n = br.read(buf)) != -1) sb.append(buf, 0, n);
            }
            JSONObject resp = new JSONObject(sb.toString());
            if (!resp.optBoolean("ok", false)) {
                String msg = resp.optString("msg", "").trim();
                if (msg.toLowerCase().contains("already in progress")) return "skipped";
                return "err:" + (msg.isEmpty() ? "Request rejected" : msg);
            }
        } catch (Exception ignored) {
            return "offline";
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }

        // Poll tiny /api/banks (~150B) until PC finishes toggling & verifying the UBCD260DN LCD (typically 4-6s)
        long deadline = System.currentTimeMillis() + 24000L;
        int consecErrors = 0;
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(600L); } catch (InterruptedException ignored) { break; }
            JSONObject banks = fetchScannerBanksJson(baseUrl);
            if (banks == null) {
                if (++consecErrors >= 6) return "lost_poll";
                continue;
            }
            consecErrors = 0;
            if (banks.optBoolean("busy", false)) {
                continue;
            }
            if (banks.optBoolean("skipped", false)) {
                return "skipped";
            }
            String lastErr = banks.optString("lastErr", "").trim();
            if (!lastErr.isEmpty()) {
                return "err:" + lastErr;
            }
            JSONArray active = banks.optJSONArray("active");
            StringBuilder joined = new StringBuilder();
            boolean has6 = false, has7 = false, has8 = false, has9 = false, has0 = false;
            int count = (active != null) ? active.length() : 0;
            for (int i = 0; i < count; i++) {
                String b = active.optString(i, "").trim();
                joined.append(b);
                if ("6".equals(b)) has6 = true;
                else if ("7".equals(b)) has7 = true;
                else if ("8".equals(b)) has8 = true;
                else if ("9".equals(b)) has9 = true;
                else if ("0".equals(b)) has0 = true;
            }
            if (count == 5 && has6 && has7 && has8 && has9 && has0) {
                return "confirmed:" + joined.toString();
            }
            if (joined.length() > 0) {
                return "mismatch:" + joined.toString();
            }
            return "err:LCD banks unreadable";
        }
        return "timeout";
    }

    private void finishExitFinal(final boolean shouldDisconnectTs, final long extraDelayMs) {
        setBgServiceRunning(false);
        if (shouldDisconnectTs) {
            sendTailscaleDisconnectBroadcast();
        }
        long waitMs = Math.max(shouldDisconnectTs ? 350L : 0L, extraDelayMs);
        if (waitMs > 0L) {
            mainHandler.postDelayed(() -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    finishAndRemoveTask();
                } else {
                    finish();
                }
                System.exit(0);
            }, waitMs);
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            finishAndRemoveTask();
        } else {
            finish();
        }
        System.exit(0);
    }

    private void closeAndExitApp() {
        if (exitingApp) return;
        exitingApp = true;
        sPhoneLiveAudioActive = false;
        abandonSharedAppAudioFocusIfIdle();
        AudioKeepAliveService.setStopAudioCallback(null);
        final String exitBase = activeUrl;
        final boolean shouldRevertAway = !AirbandAutoMediaService.isAnyAutoAudioActive()
                && exitBase != null && !exitBase.isEmpty();
        final boolean shouldDisconnectTs = (usedTailscaleThisSession || "TAILSCALE".equals(activeMode))
                && isVpnActive()
                && !AirbandAutoMediaService.isAnyAutoAudioActive();
        try { executor.shutdownNow(); } catch (Exception ignored) {}
        try { if (tts != null) { tts.stop(); tts.shutdown(); tts = null; } } catch (Exception ignored) {}
        if (webView != null) {
            try {
                webView.loadUrl("about:blank");
                webView.stopLoading();
                webView.destroy();
                webView = null;
            } catch (Exception ignored) {}
        }
        if (shouldRevertAway) {
            // Keep a brief foreground service alive while off-screen so Android never blocks background network polling!
            bgAudioActive = true;
            AudioKeepAliveService.updateNotificationState(
                    this,
                    "Airband Radar • Exiting",
                    "Confirming scanner AWAY / REC (67890)...",
                    true
            );
            // Take the app off screen immediately while confirming the scanner LCD in the background!
            try { moveTaskToBack(true); } catch (Exception ignored) {}
            Thread t = new Thread(() -> {
                final String res = revertScannerToAwaySync(exitBase);
                mainHandler.post(() -> {
                    if (res.startsWith("confirmed:")) {
                        String banks = res.substring("confirmed:".length());
                        Toast.makeText(getApplicationContext(), "Scanner confirmed AWAY / REC (" + banks + ") ✓", Toast.LENGTH_LONG).show();
                        finishExitFinal(shouldDisconnectTs, 450L);
                    } else if (res.startsWith("mismatch:")) {
                        String banks = res.substring("mismatch:".length());
                        Toast.makeText(getApplicationContext(), "Scanner banks now: " + banks + " (expected 67890)", Toast.LENGTH_LONG).show();
                        finishExitFinal(shouldDisconnectTs, 450L);
                    } else if (res.startsWith("err:")) {
                        String err = res.substring("err:".length());
                        Toast.makeText(getApplicationContext(), "Scanner revert failed: " + err, Toast.LENGTH_LONG).show();
                        finishExitFinal(shouldDisconnectTs, 450L);
                    } else if ("timeout".equals(res)) {
                        Toast.makeText(getApplicationContext(), "Scanner revert timed out — check ProScan", Toast.LENGTH_LONG).show();
                        finishExitFinal(shouldDisconnectTs, 450L);
                    } else if ("lost_poll".equals(res)) {
                        Toast.makeText(getApplicationContext(), "AWAY revert sent — lost connection while confirming", Toast.LENGTH_LONG).show();
                        finishExitFinal(shouldDisconnectTs, 450L);
                    } else if ("offline".equals(res)) {
                        Toast.makeText(getApplicationContext(), "PC unreachable — scanner banks unchanged", Toast.LENGTH_SHORT).show();
                        finishExitFinal(shouldDisconnectTs, 450L);
                    } else {
                        finishExitFinal(shouldDisconnectTs, 0L);
                    }
                });
            }, "AirbandExitRevertAway");
            t.setDaemon(true);
            t.start();
            return;
        }
        setBgServiceRunning(false);
        finishExitFinal(shouldDisconnectTs, 0L);
    }

    private boolean isTelevisionDevice() {
        try {
            UiModeManager um = (UiModeManager) getSystemService(UI_MODE_SERVICE);
            if (um != null && um.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION) {
                return true;
            }
        } catch (Exception ignored) {}
        try {
            PackageManager pm = getPackageManager();
            if (pm != null && (pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
                    || pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                    || pm.hasSystemFeature("amazon.hardware.fire_tv"))) {
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void dispatchJsRemoteKey(final String action) {
        if (webView == null) return;
        final String js = "try{if(typeof window.__onTvRemoteKey==='function')window.__onTvRemoteKey("
                + JSONObject.quote(action) + ");}catch(e){}";
        webView.evaluateJavascript(js, null);
    }

    private void showExitConfirmDialog() {
        new AlertDialog.Builder(this)
                .setTitle("Exit Airband Radar?")
                .setMessage("Close Airband Radar and stop audio?")
                .setPositiveButton("Exit", (d, w) -> closeAndExitApp())
                .setNegativeButton("Cancel", null)
                .show();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null) {
            int code = event.getKeyCode();
            int action = event.getAction();
            boolean splashUp = (splashOverlay != null && splashOverlay.getVisibility() == View.VISIBLE);

            boolean isDpadOrNav = (code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT
                    || code == KeyEvent.KEYCODE_DPAD_UP
                    || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_CENTER
                    || (code == KeyEvent.KEYCODE_ENTER && isTelevisionDevice()));
            boolean isMediaShortcut = (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                    || code == KeyEvent.KEYCODE_MEDIA_PLAY
                    || code == KeyEvent.KEYCODE_MEDIA_PAUSE
                    || code == KeyEvent.KEYCODE_MEDIA_STOP
                    || code == KeyEvent.KEYCODE_MENU
                    || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                    || code == KeyEvent.KEYCODE_MEDIA_REWIND);

            if (!splashUp && (isDpadOrNav || isMediaShortcut)) {
                // Consume ACTION_UP too so WebView never steals or resets D-pad focus!
                if (action == KeyEvent.ACTION_UP) {
                    return true;
                }
                if (action == KeyEvent.ACTION_DOWN) {
                    // Pause / Stop media keys MUST immediately stop playback & TTS (never toggle audio ON!)
                    if (code == KeyEvent.KEYCODE_MEDIA_PAUSE || code == KeyEvent.KEYCODE_MEDIA_STOP) {
                        if (bgAudioActive || sPhoneLiveAudioActive) {
                            stopPhoneAudioAndTtsFromExternal();
                        } else {
                            stopNativeTts();
                        }
                        return true;
                    }
                    // Never auto-start audio on unsolicited KEYCODE_MEDIA_PLAY from car Bluetooth / Android Auto!
                    if (code == KeyEvent.KEYCODE_MEDIA_PLAY) {
                        if (isTelevisionDevice()) {
                            dispatchJsRemoteKey("audio");
                        }
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                        if (isTelevisionDevice()) {
                            dispatchJsRemoteKey("audio");
                        } else if (bgAudioActive || sPhoneLiveAudioActive) {
                            stopPhoneAudioAndTtsFromExternal();
                        }
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_MENU) {
                        dispatchJsRemoteKey("settings");
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
                        dispatchJsRemoteKey("tts");
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_MEDIA_REWIND) {
                        dispatchJsRemoteKey("home");
                        return true;
                    }
                    // Handle DPAD_* unconditionally (not gated on isTelevisionDevice) so Firestick / BT remotes always work!
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) { dispatchJsRemoteKey("left"); return true; }
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { dispatchJsRemoteKey("right"); return true; }
                    if (code == KeyEvent.KEYCODE_DPAD_UP) { dispatchJsRemoteKey("up"); return true; }
                    if (code == KeyEvent.KEYCODE_DPAD_DOWN) { dispatchJsRemoteKey("down"); return true; }
                    if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                        dispatchJsRemoteKey("ok");
                        return true;
                    }
                }
            }

            if (code == KeyEvent.KEYCODE_BACK) {
                if (action == KeyEvent.ACTION_UP) {
                    return true;
                }
                if (action == KeyEvent.ACTION_DOWN) {
                    if (splashUp) {
                        closeAndExitApp();
                        return true;
                    }
                    if (webView != null) {
                        webView.evaluateJavascript(
                                "(function(){var m=document.getElementById('cfg-modal');if(m&&m.classList.contains('open')){if(window.__onTvRemoteKey)window.__onTvRemoteKey('close_modal');else m.classList.remove('open');return 'closed';}return 'open';})();",
                                val -> {
                                    if (val == null || !val.contains("closed")) {
                                        if (isTelevisionDevice()) showExitConfirmDialog();
                                        else moveTaskToBack(true);
                                    }
                                }
                        );
                        return true;
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void applyImmersiveMode() {
        try {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            );
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController ic = getWindow().getInsetsController();
                if (ic != null) {
                    ic.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    ic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveMode();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (exitingApp) {
            try { moveTaskToBack(true); } catch (Exception ignored) {}
            return;
        }
        isActivityResumed = true;
        applyImmersiveMode();
        if (waitingForTailscaleReturn || (isOfflineOverlayVisible && isVpnActive())) {
            waitingForTailscaleReturn = false;
            connectSmart();
        }
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onPause() {
        isActivityResumed = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        isActivityResumed = false;
        if (sActiveInstance == this) sActiveInstance = null;
        sPhoneLiveAudioActive = false;
        mainHandler.removeCallbacks(networkTransitionTask);
        try {
            if (noisyReceiver != null) {
                unregisterReceiver(noisyReceiver);
                noisyReceiver = null;
            }
        } catch (Exception ignored) {}
        try {
            if (connectivityManager != null && networkCallback != null && Build.VERSION.SDK_INT >= 24) {
                connectivityManager.unregisterNetworkCallback(networkCallback);
                networkCallback = null;
            }
        } catch (Exception ignored) {}
        setBgServiceRunning(false);
        abandonSharedAppAudioFocusIfIdle();
        AudioKeepAliveService.setStopAudioCallback(null);
        try { executor.shutdownNow(); } catch (Exception ignored) {}
        try { if (tts != null) { tts.stop(); tts.shutdown(); tts = null; } } catch (Exception ignored) {}
        if (webView != null) {
            try { webView.destroy(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    private final class RadarBridge {
        @JavascriptInterface
        public void openServerDialog() {
            mainHandler.post(MainActivity.this::showServerConfigDialog);
        }

        @JavascriptInterface
        public void checkAppUpdate() {
            mainHandler.post(MainActivity.this::checkForApkUpdate);
        }

        @JavascriptInterface
        public void minimizeApp() {
            mainHandler.post(() -> moveTaskToBack(true));
        }

        @JavascriptInterface
        public void exitApp() {
            mainHandler.post(MainActivity.this::closeAndExitApp);
        }

        @JavascriptInterface
        public void speakText(final String text) {
            mainHandler.post(() -> speakNativeTts(text, false));
        }

        @JavascriptInterface
        public void speakConfirm(final String text) {
            mainHandler.post(() -> speakNativeTts(text, true));
        }

        @JavascriptInterface
        public void stopSpeaking() {
            mainHandler.post(MainActivity.this::stopNativeTts);
        }

        @JavascriptInterface
        public boolean isTtsEnabled() {
            return prefs.getBoolean("tts_enabled", false);
        }

        @JavascriptInterface
        public void setTtsEnabled(final boolean enabled) {
            prefs.edit().putBoolean("tts_enabled", enabled).apply();
        }

        @JavascriptInterface
        public int getTtsVolumePct() {
            return Math.max(10, Math.min(100, prefs.getInt("tts_volume_pct", 55)));
        }

        @JavascriptInterface
        public void setTtsVolumePct(final int pct) {
            int clamped = Math.max(10, Math.min(100, pct));
            prefs.edit().putInt("tts_volume_pct", clamped).apply();
        }

        @JavascriptInterface
        public void setBackgroundAudioMode(final boolean enable) {
            mainHandler.post(() -> setBgServiceRunning(enable));
        }

        @JavascriptInterface
        public String getSavedSettingsJson() {
            return prefs.getString("saved_radar_cfg_json", "");
        }

        @JavascriptInterface
        public void saveSettingsJson(final String cfgJson) {
            if (cfgJson == null || cfgJson.trim().isEmpty()) return;
            SharedPreferences.Editor ed = prefs.edit().putString("saved_radar_cfg_json", cfgJson.trim());
            try {
                JSONObject jo = new JSONObject(cfgJson);
                if (jo.has("ttsOn")) ed.putBoolean("tts_enabled", jo.optBoolean("ttsOn", false));
                if (jo.has("ttsVolPct")) ed.putInt("tts_volume_pct", Math.max(10, Math.min(100, jo.optInt("ttsVolPct", 55))));
            } catch (Exception ignored) {}
            ed.apply();
        }

        @JavascriptInterface
        public void exportBackupJson(final String cfgJson) {
            mainHandler.post(() -> saveBackupJsonToDownloads(cfgJson, true));
        }

        @JavascriptInterface
        public void importBackupJson() {
            mainHandler.post(MainActivity.this::openBackupJsonPicker);
        }

        @JavascriptInterface
        public String getAppVersion() {
            return getInstalledVersionName();
        }

        @JavascriptInterface
        public String getConnectionMode() {
            return activeMode;
        }

        @JavascriptInterface
        public boolean isTvDevice() {
            return isTelevisionDevice();
        }

        @JavascriptInterface
        public boolean isTtsReady() {
            return ttsReady && tts != null;
        }

        @JavascriptInterface
        public boolean isVpnActive() {
            return MainActivity.this.isVpnActive();
        }

        @JavascriptInterface
        public void connectTailscale() {
            mainHandler.post(MainActivity.this::openTailscaleAppForConnect);
        }

        @JavascriptInterface
        public void showToast(final String msg) {
            if (msg == null || msg.trim().isEmpty()) return;
            mainHandler.post(() -> Toast.makeText(getApplicationContext(), msg.trim(), Toast.LENGTH_LONG).show());
        }
    }
}
