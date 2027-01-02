package com.proscan.airbandradar;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.browse.MediaBrowser;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.media.MediaBrowserService;
import android.speech.tts.TextToSpeech;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Native Android Auto MediaBrowserService for Airband Flight Radar.
 * Zero external dependencies (pure Android SDK).
 *
 * Features:
 *   - Automatic Tailscale VPN connect broadcast & seamless Wi-Fi <-> 4G/5G failover
 *   - Direct native MediaPlayer live streaming (/api/live-audio, 16 kbps MP3) with AudioFocus,
 *     SatNav ducking, prepare/stall watchdog, and automatic reconnect
 *   - Live aircraft/callsign/route metadata + dynamic 512x512 radar card artwork
 *   - One-tap Bank 1 Only / Restore Banks, Car TTS toggle, Live Call replay, & Nearby Aircraft list
 */
public class AirbandAutoMediaService extends MediaBrowserService {

    private static final String DEFAULT_LOCAL_URL = "http://192.168.1.31:5080";
    private static final String DEFAULT_TAILSCALE_URL = "http://100.85.223.120:5080";
    private static final double HOME_LAT = 51.6214;
    private static final double HOME_LON = -3.9436;
    private static final double RADAR_RANGE_NM = 100.0;

    private static final String ROOT_ID = "__AIRBAND_AUTO_ROOT__";
    private static final String TAB_RADAR = "__TAB_RADAR__";
    private static final String TAB_CALLS = "__TAB_CALLS__";
    private static final String TAB_AIRCRAFT = "__TAB_AIRCRAFT__";

    private static final String CUSTOM_BANK1 = "com.proscan.airbandradar.auto.BANK1";
    private static final String CUSTOM_TTS = "com.proscan.airbandradar.auto.TTS";
    private static final String CUSTOM_RECONNECT = "com.proscan.airbandradar.auto.RECONNECT";

    private static final String CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED";
    private static final String CONTENT_STYLE_BROWSABLE_HINT = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT";
    private static final String CONTENT_STYLE_PLAYABLE_HINT = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT";
    private static final int CONTENT_STYLE_LIST = 1;
    private static final int CONTENT_STYLE_GRID = 2;

    private static volatile AirbandAutoMediaService sInstance = null;
    private static volatile boolean sAutoStreaming = false;

    private MediaSession session;
    private SharedPreferences prefs;
    private BroadcastReceiver noisyReceiver = null;
    private ConnectivityManager connectivityManager = null;
    private ConnectivityManager.NetworkCallback networkCallback = null;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService cmdExec = Executors.newSingleThreadExecutor();
    private final ExecutorService browseExec = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService pollExec = Executors.newSingleThreadScheduledExecutor();

    private volatile String cachedBaseUrl = "";
    private volatile String cachedMode = "LOCAL";
    private volatile long cachedUrlMs = 0L;
    private volatile long lastTailscaleTriggerMs = 0L;
    private volatile boolean usedTailscaleThisSession = false;

    private volatile boolean autoStreamWanted = false;
    private volatile boolean userInteractedInAutoSession = false;
    private volatile boolean autoStartedThisBrowseSession = false;
    private volatile long lastManualStopMs = 0L;
    private volatile int streamGeneration = 0;
    private volatile boolean playerPrepared = false;
    private MediaPlayer livePlayer = null;
    private MediaPlayer clipPlayer = null;
    private volatile boolean playingClip = false;
    private ScheduledFuture<?> statePollFuture = null;

    private TextToSpeech tts = null;
    private volatile boolean ttsReady = false;
    private volatile String lastSpokenCallId = "";

    private String lastTitle = "Airband Radar";
    private String lastSubtitle = "Swansea Bank 1 • Tap Play to stream";
    private String lastMode = "scan";
    private boolean lastPlaying = false;
    private String lastArtKey = "";
    private Bitmap cachedArt = null;

    private volatile boolean bank1OnlyActive = false;
    private volatile boolean autoActivatedBank1 = false;
    private volatile String bankStatusText = "Bank 1 Only";
    private volatile int trackedAircraftCount = 0;

    private static final class CallClip {
        final String id;
        final String title;
        final String subtitle;
        final String playUrl;
        CallClip(String id, String title, String subtitle, String playUrl) {
            this.id = id;
            this.title = title;
            this.subtitle = subtitle;
            this.playUrl = playUrl;
        }
    }

    private static final class RadarDot {
        final String hex;
        final String callsign;
        final double lat;
        final double lon;
        final int track;
        final int alt;
        final boolean matched;
        final boolean cand;
        RadarDot(String hex, String callsign, double lat, double lon, int track, int alt, boolean matched, boolean cand) {
            this.hex = hex;
            this.callsign = callsign;
            this.lat = lat;
            this.lon = lon;
            this.track = track;
            this.alt = alt;
            this.matched = matched;
            this.cand = cand;
        }
    }

    private final List<CallClip> cachedCalls = new ArrayList<>();
    private final Object radarSnapLock = new Object();
    private List<RadarDot> radarDots = new ArrayList<>();
    private double radarSectorLat = 0.0;
    private double radarSectorLon = 0.0;
    private double radarSectorRadNm = 0.0;
    private volatile String radarFrameSig = "0";

    public static boolean isAutoStreamingStatic() {
        return sAutoStreaming;
    }

    public static boolean isAnyAutoAudioActive() {
        final AirbandAutoMediaService inst = sInstance;
        return sAutoStreaming || (inst != null && (inst.autoStreamWanted || inst.playingClip));
    }

    public static void stopAutoStreamIfPhoneActive() {
        final AirbandAutoMediaService inst = sInstance;
        if (inst == null || !inst.autoStreamWanted) return;
        inst.mainHandler.post(() -> inst.stopLiveStream(false));
    }

    public static void stopAllAudioFromExternal() {
        final AirbandAutoMediaService inst = sInstance;
        if (inst == null) return;
        inst.mainHandler.post(() -> {
            inst.stopCarTts();
            inst.stopClipPlayback(false);
            inst.stopLiveStream(true);
            inst.revertToAwayScanAsync(false);
        });
    }

    public static void onSharedAppAudioFocusChange(final int change) {
        final AirbandAutoMediaService inst = sInstance;
        if (inst == null) return;
        inst.mainHandler.post(() -> {
            if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                inst.stopCarTts();
                inst.applyVolumeToPlayers();
            } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                inst.stopCarTts();
                inst.applyVolumeToPlayers();
            } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                inst.applyVolumeToPlayers();
                if (inst.autoStreamWanted && inst.livePlayer == null && !inst.playingClip) {
                    inst.startLiveStream(false);
                }
            } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
                inst.stopCarTts();
                inst.stopClipPlayback(false);
                inst.stopLiveStream(true);
                // Delay-check before reverting so switching to ProScan AA never collides with ProScan's bank profile!
                inst.revertToAwayScanAsync(true);
            }
        });
    }

    private final Runnable prepareWatchdogTask = () -> {
        if (autoStreamWanted && !playerPrepared && !playingClip) {
            scheduleStreamReconnect(streamGeneration, 1200L);
        }
    };

    private final Runnable networkChangeTask = () -> {
        cachedUrlMs = 0L;
        cmdExec.execute(() -> {
            String base = resolveRadarBaseUrl(true, true);
            if (autoStreamWanted && !playingClip) {
                if (!base.isEmpty()) {
                    mainHandler.post(() -> startLiveStream(false));
                } else {
                    mainHandler.post(() -> updateSessionDisplay(
                            isVpnActive() ? "Radar Server Offline" : "Connecting Tailscale...",
                            isVpnActive() ? "Check PC server (:5080)" : "Starting Tailscale VPN tunnel",
                            false,
                            "vpn"
                    ));
                }
            } else {
                mainHandler.post(() -> notifyChildrenChanged(TAB_RADAR));
            }
        });
    };

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        prefs = getSharedPreferences("airband_radar_prefs", MODE_PRIVATE);

        session = new MediaSession(this, "AirbandRadarAutoSession");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new AutoSessionCallback());
        session.setActive(true);
        setSessionToken(session.getSessionToken());

        AudioKeepAliveService.setAutoStopCallback(() -> mainHandler.post(() -> {
            stopCarTts();
            stopClipPlayback(false);
            stopLiveStream(true);
            revertToAwayScanAsync(false);
        }));

        initTts();
        registerNetworkCallback();
        registerNoisyAudioReceiver();
        updateSessionDisplay("Swansea Airband Radar", "Tap Play for Live Bank 1 Audio", false, "scan");

        // Proactively warm Local / Tailscale VPN connection as soon as Android Auto binds!
        cmdExec.execute(() -> {
            String base = resolveRadarBaseUrl(false, true);
            if (!base.isEmpty()) {
                pollStateOnce(base);
                mainHandler.post(() -> {
                    notifyChildrenChanged(TAB_RADAR);
                    notifyChildrenChanged(TAB_CALLS);
                    notifyChildrenChanged(TAB_AIRCRAFT);
                });
            }
        });
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        sAutoStreaming = false;
        AudioKeepAliveService.setAutoStopCallback(null);
        mainHandler.removeCallbacks(prepareWatchdogTask);
        mainHandler.removeCallbacks(networkChangeTask);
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
        final boolean needRevertAway = autoActivatedBank1 && !MainActivity.isPhoneLiveAudioActive();
        final String lastBaseForRevert = cachedBaseUrl;
        final boolean needDisconnectTs = (usedTailscaleThisSession || "TAILSCALE".equals(cachedMode))
                && isVpnActive()
                && !MainActivity.isActivityActiveStatic();
        autoActivatedBank1 = false;
        stopLiveStream(false);
        stopClipPlayback(false);
        if (needRevertAway && lastBaseForRevert != null && !lastBaseForRevert.isEmpty()) {
            final Context appCtx = getApplicationContext();
            Thread t = new Thread(() -> {
                try {
                    postAwayScanIfStillBank1(lastBaseForRevert);
                } finally {
                    if (needDisconnectTs) {
                        sendTailscaleDisconnectBroadcastWithCtx(appCtx);
                    }
                }
            }, "AirbandAutoRevertAway");
            t.setDaemon(true);
            t.start();
        } else if (needDisconnectTs) {
            sendTailscaleDisconnectBroadcast();
        }
        try {
            if (tts != null) {
                tts.stop();
                tts.shutdown();
                tts = null;
            }
        } catch (Exception ignored) {}
        try {
            if (session != null) {
                session.setActive(false);
                session.release();
                session = null;
            }
        } catch (Exception ignored) {}
        try { cmdExec.shutdownNow(); } catch (Exception ignored) {}
        try { browseExec.shutdownNow(); } catch (Exception ignored) {}
        try { pollExec.shutdownNow(); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private void registerNetworkCallback() {
        try {
            connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager != null && Build.VERSION.SDK_INT >= 24) {
                networkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        mainHandler.removeCallbacks(networkChangeTask);
                        mainHandler.postDelayed(networkChangeTask, 1200L);
                    }

                    @Override
                    public void onLost(Network network) {
                        mainHandler.removeCallbacks(networkChangeTask);
                        mainHandler.postDelayed(networkChangeTask, 1400L);
                    }
                };
                connectivityManager.registerDefaultNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) {}
    }

    private void initTts() {
        try {
            tts = new TextToSpeech(getApplicationContext(), status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    try { tts.setLanguage(Locale.UK); } catch (Exception ignored) {}
                    try { tts.setSpeechRate(1.05f); } catch (Exception ignored) {}
                    if (Build.VERSION.SDK_INT >= 21) {
                        try {
                            tts.setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build());
                        } catch (Exception ignored) {}
                    }
                    ttsReady = true;
                }
            });
        } catch (Exception ignored) {}
    }

    private void registerNoisyAudioReceiver() {
        try {
            noisyReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent != null && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                        stopCarTts();
                        stopClipPlayback(false);
                        stopLiveStream(true);
                        revertToAwayScanAsync(false);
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

    private void stopCarTts() {
        try {
            if (tts != null) tts.stop();
        } catch (Exception ignored) {}
    }

    private void speakCarTts(final String text) {
        if (!autoStreamWanted
                || !MainActivity.hasSharedAudioFocus()
                || MainActivity.isSharedFocusTransientLost()
                || MainActivity.isSharedFocusDucked()
                || playingClip) return;
        if (!prefs.getBoolean("tts_enabled", false)) return;
        if (tts == null || !ttsReady || text == null || text.trim().isEmpty()) return;
        try {
            int pct = Math.max(10, Math.min(100, prefs.getInt("tts_volume_pct", 55)));
            if (Build.VERSION.SDK_INT >= 21) {
                Bundle b = new Bundle();
                b.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, pct / 100.0f);
                tts.speak(text.trim(), TextToSpeech.QUEUE_FLUSH, b, "auto_tts_" + System.currentTimeMillis());
            } else {
                tts.speak(text.trim(), TextToSpeech.QUEUE_FLUSH, null);
            }
        } catch (Exception ignored) {}
    }

    // ==================== TAILSCALE AUTO-CONNECT & SERVER RESOLUTION ====================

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
            lastTailscaleTriggerMs = System.currentTimeMillis();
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
        return sendTailscaleDisconnectBroadcastWithCtx(this);
    }

    private static boolean sendTailscaleDisconnectBroadcastWithCtx(Context ctx) {
        if (ctx == null) return false;
        try {
            Intent i = new Intent("com.tailscale.ipn.DISCONNECT_VPN");
            i.setComponent(new ComponentName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"));
            i.setPackage("com.tailscale.ipn");
            ctx.sendBroadcast(i);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private String cleanUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replaceAll("/+$", "");
        if (!s.isEmpty() && !s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://" + s;
        }
        return s;
    }

    private boolean probeRadar(String base, int timeoutMs, Network boundNet) {
        if (base == null || base.isEmpty()) return false;
        HttpURLConnection c = null;
        try {
            URL u = new URL(base + "/api/state");
            c = (boundNet != null && Build.VERSION.SDK_INT >= 21)
                    ? (HttpURLConnection) boundNet.openConnection(u)
                    : (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setUseCaches(false);
            c.setRequestMethod("GET");
            return c.getResponseCode() == 200;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private String resolveRadarBaseUrl(boolean forceReprobe, boolean allowAutoTailscale) {
        long now = System.currentTimeMillis();
        if (!forceReprobe && !cachedBaseUrl.isEmpty() && (now - cachedUrlMs) < 90_000L) {
            return cachedBaseUrl;
        }

        String localUrl = cleanUrl(prefs.getString("local_url", DEFAULT_LOCAL_URL));
        String tsUrl = cleanUrl(prefs.getString("tailscale_url", DEFAULT_TAILSCALE_URL));
        Network wifiNet = findActiveWifiNetwork();

        // 1. Only probe Local LAN IP when on Wi-Fi (instant skip on 4G/5G in the car!)
        if (wifiNet != null && !localUrl.isEmpty() && probeRadar(localUrl, 1500, wifiNet)) {
            cachedBaseUrl = localUrl;
            cachedMode = "LOCAL";
            cachedUrlMs = System.currentTimeMillis();
            return localUrl;
        }

        // 2. If Tailscale VPN is already active, test Tailscale URL
        if (!tsUrl.isEmpty() && isVpnActive() && probeRadar(tsUrl, 2400, null)) {
            cachedBaseUrl = tsUrl;
            cachedMode = "TAILSCALE";
            usedTailscaleThisSession = true;
            cachedUrlMs = System.currentTimeMillis();
            return tsUrl;
        }

        // 3. Auto-trigger Tailscale VPN in background (essential for Android Auto!)
        if (allowAutoTailscale && !tsUrl.isEmpty()) {
            boolean vpnAlready = isVpnActive();
            if (!vpnAlready || (System.currentTimeMillis() - lastTailscaleTriggerMs) > 12_000L) {
                sendTailscaleConnectBroadcast();
                mainHandler.post(() -> updateSessionDisplay(
                        "Connecting Tailscale...",
                        "Starting VPN tunnel to Airband Radar",
                        lastPlaying,
                        "vpn"
                ));
                for (int i = 0; i < 12; i++) {
                    try { Thread.sleep(750L); } catch (InterruptedException ignored) { break; }
                    if (isVpnActive() && probeRadar(tsUrl, 2000, null)) {
                        cachedBaseUrl = tsUrl;
                        cachedMode = "TAILSCALE";
                        cachedUrlMs = System.currentTimeMillis();
                        mainHandler.post(() -> notifyChildrenChanged(TAB_RADAR));
                        return tsUrl;
                    }
                }
            }
        }

        // 4. Final fallback if local IP works without Wi-Fi transport flag (e.g. Ethernet/bridge)
        if (!localUrl.isEmpty() && probeRadar(localUrl, 1400, null)) {
            cachedBaseUrl = localUrl;
            cachedMode = "LOCAL";
            cachedUrlMs = System.currentTimeMillis();
            return localUrl;
        }

        return "";
    }

    // ==================== ANDROID AUTO BROWSE TREE ====================

    @Override
    public BrowserRoot onGetRoot(String clientPackageName, int clientUid, Bundle rootHints) {
        Bundle extras = new Bundle();
        extras.putBoolean(CONTENT_STYLE_SUPPORTED, true);
        extras.putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_LIST);
        extras.putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST);
        return new BrowserRoot(ROOT_ID, extras);
    }

    private Uri resIconUri(int resId) {
        return Uri.parse("android.resource://" + getPackageName() + "/" + resId);
    }

    private MediaBrowser.MediaItem makeBrowsable(String id, String title, String subtitle, int iconRes, int playableStyle) {
        Bundle extras = new Bundle();
        extras.putInt(CONTENT_STYLE_PLAYABLE_HINT, playableStyle);
        extras.putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_LIST);
        MediaDescription desc = new MediaDescription.Builder()
                .setMediaId(id)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setIconUri(resIconUri(iconRes))
                .setExtras(extras)
                .build();
        return new MediaBrowser.MediaItem(desc, MediaBrowser.MediaItem.FLAG_BROWSABLE);
    }

    private MediaBrowser.MediaItem makePlayable(String id, String title, String subtitle, int iconRes) {
        MediaDescription desc = new MediaDescription.Builder()
                .setMediaId(id)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setIconUri(resIconUri(iconRes))
                .build();
        return new MediaBrowser.MediaItem(desc, MediaBrowser.MediaItem.FLAG_PLAYABLE);
    }

    @Override
    public void onLoadChildren(final String parentId, final Result<List<MediaBrowser.MediaItem>> result) {
        if (ROOT_ID.equals(parentId)) {
            List<MediaBrowser.MediaItem> tabs = new ArrayList<>();
            tabs.add(makeBrowsable(TAB_RADAR, "Radar", "Live Stream & Bank 1", R.drawable.ic_auto_radar, CONTENT_STYLE_GRID));
            tabs.add(makeBrowsable(TAB_CALLS, "Live Calls", "Recent Bank 1 Transmissions", R.drawable.ic_auto_calls, CONTENT_STYLE_LIST));
            tabs.add(makeBrowsable(TAB_AIRCRAFT, "Aircraft", "Planes Tracked Nearby", R.drawable.ic_auto_plane, CONTENT_STYLE_LIST));
            result.sendResult(tabs);
            return;
        }

        if (TAB_RADAR.equals(parentId)) {
            // Auto-start Live Audio (+ Bank 1 Only) once when the user opens Airband Radar on Android Auto
            if (!autoStartedThisBrowseSession
                    && !autoStreamWanted
                    && !playingClip
                    && !MainActivity.isPhoneLiveAudioActive()
                    && (System.currentTimeMillis() - lastManualStopMs) > 8000L) {
                autoStartedThisBrowseSession = true;
                userInteractedInAutoSession = true;
                mainHandler.post(() -> {
                    if (!autoStreamWanted && !playingClip && !MainActivity.isPhoneLiveAudioActive()) {
                        startLiveStream(false);
                    }
                });
            }
            List<MediaBrowser.MediaItem> items = new ArrayList<>();
            boolean ttsOn = prefs.getBoolean("tts_enabled", false);
            boolean vpnOn = isVpnActive();

            items.add(makePlayable(
                    "act:toggle_audio",
                    autoStreamWanted ? "Audio: ON" : "Audio: OFF",
                    autoStreamWanted ? ("Live " + cachedMode + " • Tap to stop") : "Tap to stream Airband live",
                    R.drawable.ic_auto_audio
            ));
            items.add(makePlayable(
                    "act:toggle_bank1",
                    bank1OnlyActive ? "Restore Banks" : "Bank 1 Only",
                    bankStatusText,
                    R.drawable.ic_auto_bank1
            ));
            items.add(makePlayable(
                    "act:toggle_tts",
                    ttsOn ? "Voice TTS: ON" : "Voice TTS: OFF",
                    "Read out channel & flight",
                    R.drawable.ic_auto_tts
            ));
            items.add(makePlayable(
                    "act:connect_vpn",
                    vpnOn ? "VPN: ON" : "Connect VPN",
                    vpnOn ? "Tailscale active • Refresh" : "Start Tailscale VPN",
                    R.drawable.ic_auto_vpn
            ));
            items.add(makePlayable(
                    "act:reconnect",
                    "Reconnect",
                    "Restart stream & Tailscale",
                    R.drawable.ic_auto_reconnect
            ));
            result.sendResult(items);
            return;
        }

        if (TAB_CALLS.equals(parentId)) {
            result.detach();
            browseExec.execute(() -> {
                List<MediaBrowser.MediaItem> items = fetchRecentCallsItems();
                mainHandler.post(() -> {
                    try { result.sendResult(items); } catch (Exception ignored) {}
                });
            });
            return;
        }

        if (TAB_AIRCRAFT.equals(parentId)) {
            result.detach();
            browseExec.execute(() -> {
                List<MediaBrowser.MediaItem> items = fetchNearbyAircraftItems();
                mainHandler.post(() -> {
                    try { result.sendResult(items); } catch (Exception ignored) {}
                });
            });
            return;
        }

        result.sendResult(new ArrayList<>());
    }

    // ==================== LIVE STREAMING ENGINE (MEDIAPLAYER + SHARED AUDIO FOCUS) ====================

    private void setLiveVolume(float vol) {
        MediaPlayer mp = livePlayer;
        if (mp != null) {
            try { mp.setVolume(vol, vol); } catch (Exception ignored) {}
        }
    }

    private void applyVolumeToPlayers() {
        boolean muted = !MainActivity.hasSharedAudioFocus() || MainActivity.isSharedFocusTransientLost();
        boolean ducked = MainActivity.isSharedFocusDucked();
        float liveVol = (muted || playingClip) ? 0.0f : (ducked ? 0.18f : 1.0f);
        setLiveVolume(liveVol);
        MediaPlayer cp = clipPlayer;
        if (cp != null) {
            float clipVol = muted ? 0.0f : (ducked ? 0.18f : 1.0f);
            try { cp.setVolume(clipVol, clipVol); } catch (Exception ignored) {}
        }
    }

    private void startLiveStream(final boolean forceReprobe) {
        stopClipPlayback(false);
        autoStreamWanted = true;
        sAutoStreaming = true;
        playerPrepared = false;
        final int gen = ++streamGeneration;
        MainActivity.stopPhoneAudioFromAuto();
        int focusRes = MainActivity.requestSharedAppAudioFocus(getApplicationContext());
        if (focusRes == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
            autoStreamWanted = false;
            sAutoStreaming = false;
            updateSessionDisplay("Audio Busy", "Another audio source is active", false, "scan");
            notifyChildrenChanged(TAB_RADAR);
            return;
        }
        if (focusRes == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            updateSessionDisplay("Waiting for Audio...", "Will resume automatically", false, "scan");
            notifyChildrenChanged(TAB_RADAR);
            return;
        }
        updateSessionDisplay("Connecting Airband...", "Finding Local Wi-Fi / Tailscale...", true, "scan");
        AudioKeepAliveService.updateNotificationState(
                getApplicationContext(),
                "Airband Radar • Android Auto",
                "Connecting to live scanner audio...",
                true
        );
        notifyChildrenChanged(TAB_RADAR);

        cmdExec.execute(() -> {
            String base = resolveRadarBaseUrl(forceReprobe, true);
            if (base.isEmpty()) base = resolveRadarBaseUrl(true, true);
            if (!autoStreamWanted || gen != streamGeneration) return;
            if (base.isEmpty()) {
                mainHandler.post(() -> {
                    boolean vpn = isVpnActive();
                    updateSessionDisplay(
                            vpn ? "Radar Server Offline" : "Tailscale VPN Off",
                            vpn ? "Check PC Airband Radar (:5080)" : "Enable Tailscale Always-on VPN or tap Connect VPN",
                            false,
                            "vpn"
                    );
                    notifyChildrenChanged(TAB_RADAR);
                    // Auto-retry in 6s in case Tailscale finishes handshaking shortly after
                    scheduleStreamReconnect(gen, 6000L);
                });
                return;
            }

            final String activeBase = base;
            if (userInteractedInAutoSession && !autoActivatedBank1) {
                autoEnableBank1ForCarAsync(activeBase);
            }
            final String streamUrl = activeBase + "/api/live-audio?t=" + System.currentTimeMillis();
            mainHandler.post(() -> {
                if (!autoStreamWanted || gen != streamGeneration) return;
                releaseLivePlayerOnly();
                try {
                    MediaPlayer mp = new MediaPlayer();
                    if (Build.VERSION.SDK_INT >= 21) {
                        mp.setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build());
                    } else {
                        mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                    }
                    mp.setDataSource(streamUrl);
                    mp.setOnPreparedListener(p -> {
                        mainHandler.removeCallbacks(prepareWatchdogTask);
                        if (!autoStreamWanted || gen != streamGeneration) {
                            try { p.release(); } catch (Exception ignored) {}
                            return;
                        }
                        try {
                            playerPrepared = true;
                            applyVolumeToPlayers();
                            p.start();
                            startStatePoller(activeBase);
                            String sub = "Live via " + cachedMode + " • " + (bank1OnlyActive ? "Bank 1 Only" : "Scanning");
                            updateSessionDisplay("Airband Radar • Live", sub, true, "scan");
                            AudioKeepAliveService.updateNotificationState(
                                    getApplicationContext(),
                                    "Airband Radar • Live (" + cachedMode + ")",
                                    sub,
                                    true
                            );
                            notifyChildrenChanged(TAB_RADAR);
                        } catch (Exception e) {
                            scheduleStreamReconnect(gen, 2200L);
                        }
                    });
                    mp.setOnErrorListener((p, what, extra) -> {
                        mainHandler.removeCallbacks(prepareWatchdogTask);
                        if (autoStreamWanted && gen == streamGeneration) {
                            scheduleStreamReconnect(gen, 2200L);
                        }
                        return true;
                    });
                    mp.setOnCompletionListener(p -> {
                        mainHandler.removeCallbacks(prepareWatchdogTask);
                        if (autoStreamWanted && gen == streamGeneration) {
                            scheduleStreamReconnect(gen, 2000L);
                        }
                    });
                    livePlayer = mp;
                    mp.prepareAsync();
                    mainHandler.removeCallbacks(prepareWatchdogTask);
                    mainHandler.postDelayed(prepareWatchdogTask, 12_000L);
                } catch (Exception e) {
                    scheduleStreamReconnect(gen, 2500L);
                }
            });
        });
    }

    private void scheduleStreamReconnect(final int gen, final long delayMs) {
        releaseLivePlayerOnly();
        playerPrepared = false;
        mainHandler.postDelayed(() -> {
            if (autoStreamWanted && gen == streamGeneration && !MainActivity.isPhoneLiveAudioActive()) {
                startLiveStream(true);
            }
        }, delayMs);
    }

    private void releaseLivePlayerOnly() {
        mainHandler.removeCallbacks(prepareWatchdogTask);
        MediaPlayer mp = livePlayer;
        livePlayer = null;
        if (mp != null) {
            try { if (mp.isPlaying()) mp.stop(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
        }
    }

    private void stopLiveStream(boolean updateUi) {
        if (autoStreamWanted) {
            lastManualStopMs = System.currentTimeMillis();
        }
        autoStreamWanted = false;
        sAutoStreaming = false;
        playerPrepared = false;
        streamGeneration++;
        stopCarTts();
        stopStatePoller();
        releaseLivePlayerOnly();
        MainActivity.abandonSharedAppAudioFocusIfIdle();
        if (!MainActivity.isPhoneLiveAudioActive()) {
            AudioKeepAliveService.stopServiceSafely(getApplicationContext());
        }
        if (updateUi) {
            updateSessionDisplay("Airband Radar • Paused", "Tap Play to resume live audio", false, "scan");
            notifyChildrenChanged(TAB_RADAR);
        }
    }

    // ==================== LIVE RADAR STATE POLLER & BANK 1 CONTROL ====================

    private void startStatePoller(final String base) {
        stopStatePoller();
        statePollFuture = pollExec.scheduleWithFixedDelay(() -> {
            if (!autoStreamWanted || playingClip) return;
            pollStateOnce(base);
        }, 400L, 1400L, TimeUnit.MILLISECONDS);
    }

    private void stopStatePoller() {
        ScheduledFuture<?> f = statePollFuture;
        statePollFuture = null;
        if (f != null) {
            try { f.cancel(true); } catch (Exception ignored) {}
        }
    }

    private JSONObject httpGetJson(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int n;
                    while ((n = br.read(buf)) != -1) sb.append(buf, 0, n);
                }
                return new JSONObject(sb.toString());
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private void pollStateOnce(String base) {
        JSONObject st = httpGetJson(base + "/api/state", 2500);
        if (st == null) return;

        JSONArray acArr = st.optJSONArray("aircraft");
        trackedAircraftCount = (acArr != null) ? acArr.length() : 0;

        JSONObject sb = st.optJSONObject("scannerBanks");
        if (sb != null) {
            boolean wasB1 = bank1OnlyActive;
            bank1OnlyActive = sb.optBoolean("bank1Only", false);
            String stTxt = sb.optString("status", "").trim();
            bankStatusText = !stTxt.isEmpty() ? stTxt : (bank1OnlyActive ? "Bank 1 Only Active" : "Tap to lock Bank 1");
            if (wasB1 != bank1OnlyActive) {
                mainHandler.post(() -> notifyChildrenChanged(TAB_RADAR));
            }
        }

        JSONObject ac = st.optJSONObject("activeCall");
        double nowSec = st.optDouble("now", System.currentTimeMillis() / 1000.0);
        boolean isRecentCall = false;
        if (ac != null) {
            boolean isLive = ac.optBoolean("isLive", false);
            double callTs = ac.optDouble("callTs", 0.0);
            isRecentCall = isLive || (callTs > 0 && (nowSec - callTs) <= 10.0);
        }

        // Capture live mini-radar aircraft snapshot for the 512x512 Android Auto artwork
        String activeMatchedHex = "";
        Set<String> activeCandHexes = new HashSet<>();
        double secLat = 0.0, secLon = 0.0, secRad = 0.0;
        if (isRecentCall && ac != null) {
            JSONObject mObj = ac.optJSONObject("matched");
            if (mObj != null) activeMatchedHex = mObj.optString("hex", "").trim().toLowerCase(Locale.ROOT);
            JSONArray cArr = ac.optJSONArray("candidates");
            if (cArr != null) {
                for (int i = 0; i < cArr.length(); i++) {
                    JSONObject co = cArr.optJSONObject(i);
                    if (co != null) {
                        String chx = co.optString("hex", "").trim().toLowerCase(Locale.ROOT);
                        if (!chx.isEmpty()) activeCandHexes.add(chx);
                    }
                }
            }
            JSONObject secObj = ac.optJSONObject("sector");
            if (secObj != null) {
                secLat = secObj.optDouble("lat", 0.0);
                secLon = secObj.optDouble("lon", 0.0);
                secRad = secObj.optDouble("rad", 0.0);
            }
        }
        List<RadarDot> snapDots = new ArrayList<>();
        StringBuilder sigSb = new StringBuilder();
        sigSb.append(trackedAircraftCount).append('|').append(activeMatchedHex).append('|');
        if (acArr != null) {
            int maxDots = Math.min(120, acArr.length());
            for (int i = 0; i < maxDots; i++) {
                JSONObject a = acArr.optJSONObject(i);
                if (a == null || !a.has("lat") || !a.has("lon")) continue;
                double lat = a.optDouble("lat", 0.0);
                double lon = a.optDouble("lon", 0.0);
                String hx = a.optString("hex", "").trim().toLowerCase(Locale.ROOT);
                boolean isM = !activeMatchedHex.isEmpty() && activeMatchedHex.equals(hx);
                boolean isC = !isM && activeCandHexes.contains(hx);
                double distH = a.optDouble("distHome", 999.0);
                if (!isM && !isC && distH > RADAR_RANGE_NM * 1.15) continue;
                String cs = a.optString("callsign", "").trim();
                int trk = a.optInt("track", 0);
                int alt = a.optInt("alt", 0);
                snapDots.add(new RadarDot(hx, cs, lat, lon, trk, alt, isM, isC));
                if (isM) {
                    sigSb.append(Math.round(lat * 50)).append(',').append(Math.round(lon * 50));
                }
            }
        }
        // Throttle non-matched scope redraws to once every ~3s so Android Auto artwork stays smooth
        sigSb.append('|').append(System.currentTimeMillis() / 3000L);
        synchronized (radarSnapLock) {
            radarDots = snapDots;
            radarSectorLat = secLat;
            radarSectorLon = secLon;
            radarSectorRadNm = secRad;
            radarFrameSig = sigSb.toString();
        }

        if (isRecentCall && ac != null) {
            String chName = ac.optString("name", "").trim();
            String freq = ac.optString("freq", "").trim();
            JSONObject matched = ac.optJSONObject("matched");
            String title;
            StringBuilder sub = new StringBuilder();
            String ttsPhrase = chName;

            if (matched != null) {
                String cs = matched.optString("callsign", "").trim();
                String routeStr = formatShortRoute(matched.optJSONObject("route"));
                int altFt = matched.optInt("alt", 0);
                double distNm = matched.has("distHome") ? matched.optDouble("distHome", -1) : matched.optDouble("distNm", -1);
                int conf = matched.optInt("confidence", ac.optInt("confidence", 0));

                title = !cs.isEmpty() ? (routeStr.isEmpty() ? cs : (cs + " • " + routeStr)) : (!chName.isEmpty() ? chName : "Airband RX");
                if (!chName.isEmpty()) sub.append(chName);
                if (!freq.isEmpty()) {
                    if (sub.length() > 0) sub.append(" ");
                    sub.append("(").append(freq).append(")");
                }
                if (altFt > 0) sub.append(" • FL").append(Math.round(altFt / 100.0));
                if (distNm >= 0) sub.append(String.format(Locale.UK, " • %.0fnm", distNm));
                if (conf > 0) sub.append(" • ").append(conf).append("%");

                if (!cs.isEmpty()) {
                    ttsPhrase = (!chName.isEmpty() ? (chName + ", ") : "") + cs
                            + (!routeStr.isEmpty() ? (", " + routeStr.replace("→", " to ")) : "");
                }
            } else {
                title = !chName.isEmpty() ? chName : (!freq.isEmpty() ? freq + " MHz" : "Airband RX");
                if (!freq.isEmpty()) sub.append(freq).append(" MHz");
                sub.append(sub.length() > 0 ? " • Live RX" : "Live Bank 1 RX");
            }

            String callId = ac.optString("id", title + "_" + freq);
            boolean isLiveNow = ac.optBoolean("isLive", false);
            if (!isLiveNow && !callId.equals(lastSpokenCallId)) {
                lastSpokenCallId = callId;
                final String speakStr = ttsPhrase;
                mainHandler.post(() -> speakCarTts(speakStr));
            }

            final String fTitle = title;
            final String fSub = sub.toString();
            mainHandler.post(() -> {
                if (!autoStreamWanted || playingClip) return;
                updateSessionDisplay(fTitle, fSub, true, "rx");
                AudioKeepAliveService.updateNotificationState(
                        getApplicationContext(),
                        "RX: " + fTitle,
                        fSub,
                        false
                );
            });
        } else if (autoStreamWanted && !playingClip) {
            final String fTitle = "Airband Radar • Scanning";
            final String fSub = trackedAircraftCount + " aircraft • " + (bank1OnlyActive ? "Bank 1 Only" : bankStatusText) + " • " + cachedMode;
            mainHandler.post(() -> {
                if (!autoStreamWanted || playingClip) return;
                updateSessionDisplay(fTitle, fSub, true, "scan");
            });
        }
    }

    private String formatShortRoute(JSONObject rt) {
        if (rt == null) return "";
        String o = rt.optString("origCode", rt.optString("originCode", "")).trim();
        String d = rt.optString("destCode", "").trim();
        if (!o.isEmpty() && !d.isEmpty()) return o + "→" + d;
        return "";
    }

    private boolean postBanksPayload(String base, String jsonPayload) {
        if (base == null || base.isEmpty()) return false;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(base + "/api/banks").openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(4000);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            byte[] body = jsonPayload.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
                os.flush();
            }
            return conn.getResponseCode() == 200;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void autoEnableBank1ForCarAsync(final String base) {
        if (base == null || base.isEmpty()) return;
        autoActivatedBank1 = true;
        Thread t = new Thread(() -> {
            try {
                JSONObject st = httpGetJson(base + "/api/state", 2500);
                if (st != null) {
                    JSONObject sb = st.optJSONObject("scannerBanks");
                    if (sb != null) {
                        if (sb.optBoolean("bank1Only", false)) {
                            bank1OnlyActive = true;
                            return;
                        }
                        if (sb.optBoolean("busy", false)) {
                            return;
                        }
                    }
                }
                if (postBanksPayload(base, "{\"action\":\"bank1\"}")) {
                    bank1OnlyActive = true;
                    bankStatusText = "Auto Bank 1 (AA)";
                    mainHandler.post(() -> notifyChildrenChanged(TAB_RADAR));
                }
            } catch (Exception ignored) {}
        }, "AirbandAutoEnableB1");
        t.setDaemon(true);
        t.start();
    }

    private void postAwayScanIfStillBank1(String base) {
        if (base == null || base.isEmpty()) return;
        try {
            JSONObject st = httpGetJson(base + "/api/state", 2500);
            if (st != null) {
                JSONObject sb = st.optJSONObject("scannerBanks");
                if (sb != null) {
                    // If ProScan (or user) already switched banks away from Bank 1 Only, do NOT overwrite it!
                    if (sb.optBoolean("busy", false) || !sb.optBoolean("bank1Only", false)) {
                        return;
                    }
                }
            }
            // Revert to AWAY / REC profile (banks 6,7,8,9,0)
            if (postBanksPayload(base, "{\"action\":\"set\",\"banks\":[\"6\",\"7\",\"8\",\"9\",\"0\"]}")) {
                bank1OnlyActive = false;
                bankStatusText = "AWAY / REC (67890)";
            }
        } catch (Exception ignored) {}
    }

    private void revertToAwayScanAsync(final boolean delayForProScanCheck) {
        if (!autoActivatedBank1 || MainActivity.isPhoneLiveAudioActive()) return;
        final String base = cachedBaseUrl;
        if (base == null || base.isEmpty()) return;
        autoActivatedBank1 = false;
        Thread t = new Thread(() -> {
            try {
                if (delayForProScanCheck) {
                    Thread.sleep(4500L);
                    if (autoStreamWanted || MainActivity.isPhoneLiveAudioActive()) return;
                }
                postAwayScanIfStillBank1(base);
                mainHandler.post(() -> notifyChildrenChanged(TAB_RADAR));
            } catch (Exception ignored) {}
        }, "AirbandAutoRevertAway");
        t.setDaemon(true);
        t.start();
    }

    private void triggerBank1ToggleAsync() {
        final String action = bank1OnlyActive ? "restore" : "bank1";
        updateSessionDisplay(
                bank1OnlyActive ? "Restoring Banks..." : "Switching to Bank 1...",
                "Controlling UBCD260DN via PC Radar",
                lastPlaying,
                "bank"
        );
        cmdExec.execute(() -> {
            String base = resolveRadarBaseUrl(false, true);
            if (base.isEmpty()) base = resolveRadarBaseUrl(true, true);
            if (base.isEmpty()) {
                mainHandler.post(() -> updateSessionDisplay("Radar Offline", "Check Tailscale VPN", lastPlaying, "vpn"));
                return;
            }
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(base + "/api/banks").openConnection();
                conn.setConnectTimeout(3500);
                conn.setReadTimeout(4500);
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                byte[] body = ("{\"action\":\"" + action + "\"}").getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                    os.flush();
                }
                int code = conn.getResponseCode();
                if (code == 200) {
                    mainHandler.post(() -> {
                        bank1OnlyActive = "bank1".equals(action);
                        bankStatusText = bank1OnlyActive ? "Switching to Bank 1..." : "Restoring banks...";
                        updateSessionDisplay(
                                bank1OnlyActive ? "Bank 1 Only ✓" : "Restoring Banks ✓",
                                "Scanner updating via ProScan",
                                lastPlaying,
                                "bank"
                        );
                        notifyChildrenChanged(TAB_RADAR);
                    });
                } else {
                    mainHandler.post(() -> updateSessionDisplay("Bank Switch Failed", "Set ProScan password in App Settings", lastPlaying, "vpn"));
                }
            } catch (Exception e) {
                mainHandler.post(() -> updateSessionDisplay("Bank Switch Error", "Check server connection", lastPlaying, "vpn"));
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    // ==================== CALLS & AIRCRAFT BROWSE FETCHERS ====================

    private List<MediaBrowser.MediaItem> fetchRecentCallsItems() {
        List<MediaBrowser.MediaItem> items = new ArrayList<>();
        String base = resolveRadarBaseUrl(false, true);
        if (base.isEmpty()) {
            items.add(makePlayable("act:reconnect", "Airband Radar Offline",
                    isVpnActive() ? "Tap to reconnect to PC (:5080)" : "Tap to start Tailscale VPN",
                    R.drawable.ic_auto_vpn));
            return items;
        }
        JSONObject st = httpGetJson(base + "/api/state", 3500);
        if (st != null) {
            JSONArray calls = st.optJSONArray("calls");
            if (calls != null) {
                synchronized (cachedCalls) {
                    cachedCalls.clear();
                    int limit = Math.min(30, calls.length());
                    for (int i = 0; i < limit; i++) {
                        JSONObject c = calls.optJSONObject(i);
                        if (c == null) continue;
                        String ch = c.optString("name", "").trim();
                        String freq = c.optString("freq", "").trim();
                        String tStr = c.optString("timeStr", "").trim();
                        String fileId = c.optString("fileId", "").trim();
                        JSONObject m = c.optJSONObject("matched");
                        String cs = (m != null) ? m.optString("callsign", "").trim() : "";
                        String rt = (m != null) ? formatShortRoute(m.optJSONObject("route")) : "";
                        int conf = c.optInt("confidence", 0);

                        String title = !cs.isEmpty()
                                ? (cs + (!rt.isEmpty() ? (" • " + rt) : "") + (!ch.isEmpty() ? (" (" + ch + ")") : ""))
                                : (!ch.isEmpty() ? ch : (freq + " MHz"));
                        StringBuilder sub = new StringBuilder();
                        if (!tStr.isEmpty()) sub.append(tStr);
                        if (!freq.isEmpty()) {
                            if (sub.length() > 0) sub.append(" • ");
                            sub.append(freq);
                        }
                        if (conf > 0) sub.append(" • ").append(conf).append("%");
                        if (!fileId.isEmpty()) sub.append(" • Tap to replay");

                        String playUrl = "";
                        if (!fileId.isEmpty()) {
                            try {
                                playUrl = base + "/api/play?id=" + URLEncoder.encode(fileId, "UTF-8");
                            } catch (Exception ignored) {}
                        }
                        int idx = cachedCalls.size();
                        cachedCalls.add(new CallClip(fileId, title, sub.toString(), playUrl));
                        items.add(makePlayable("call_idx:" + idx, title, sub.toString(), R.drawable.ic_auto_calls));
                    }
                }
            }
        }
        if (items.isEmpty()) {
            items.add(makePlayable("act:toggle_audio", "No Recent Bank 1 Calls Yet",
                    "Tap to start Live Airband Audio", R.drawable.ic_auto_calls));
        }
        return items;
    }

    private List<MediaBrowser.MediaItem> fetchNearbyAircraftItems() {
        List<MediaBrowser.MediaItem> items = new ArrayList<>();
        String base = resolveRadarBaseUrl(false, true);
        if (base.isEmpty()) {
            items.add(makePlayable("act:reconnect", "Airband Radar Offline",
                    isVpnActive() ? "Tap to reconnect to PC (:5080)" : "Tap to start Tailscale VPN",
                    R.drawable.ic_auto_vpn));
            return items;
        }
        JSONObject st = httpGetJson(base + "/api/state", 3500);
        if (st != null) {
            JSONArray acs = st.optJSONArray("aircraft");
            if (acs != null) {
                int limit = Math.min(30, acs.length());
                for (int i = 0; i < limit; i++) {
                    JSONObject a = acs.optJSONObject(i);
                    if (a == null) continue;
                    String cs = a.optString("callsign", "").trim();
                    if (cs.isEmpty()) cs = a.optString("hex", "").toUpperCase(Locale.ROOT);
                    String type = a.optString("type", "").trim();
                    String rt = formatShortRoute(a.optJSONObject("route"));
                    int alt = a.optInt("alt", 0);
                    double dist = a.has("distHome") ? a.optDouble("distHome", -1) : a.optDouble("distNm", -1);
                    String title = cs + (!rt.isEmpty() ? (" • " + rt) : "") + (!type.isEmpty() ? (" (" + type + ")") : "");
                    StringBuilder sub = new StringBuilder();
                    if (alt > 0) sub.append("FL").append(Math.round(alt / 100.0));
                    if (dist >= 0) {
                        if (sub.length() > 0) sub.append(" • ");
                        sub.append(String.format(Locale.UK, "%.1f nm", dist));
                    }
                    items.add(makePlayable("plane:" + cs, title, sub.toString(), R.drawable.ic_auto_plane));
                }
            }
        }
        if (items.isEmpty()) {
            items.add(makePlayable("act:reconnect", "No Aircraft In Range",
                    "Tap to refresh radar feed", R.drawable.ic_auto_plane));
        }
        return items;
    }

    private void playCallClipAt(final int idx) {
        final CallClip clip;
        synchronized (cachedCalls) {
            if (idx < 0 || idx >= cachedCalls.size()) return;
            clip = cachedCalls.get(idx);
        }
        if (clip.playUrl == null || clip.playUrl.isEmpty()) {
            if (!autoStreamWanted) startLiveStream(false);
            return;
        }
        stopClipPlayback(false);
        playingClip = true;
        int focusRes = MainActivity.requestSharedAppAudioFocus(getApplicationContext());
        if (focusRes != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            playingClip = false;
            return;
        }
        stopCarTts();
        applyVolumeToPlayers();
        updateSessionDisplay(clip.title, "Replaying Call Clip...", true, "rx");

        browseExec.execute(() -> {
            try {
                MediaPlayer mp = new MediaPlayer();
                if (Build.VERSION.SDK_INT >= 21) {
                    mp.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build());
                } else {
                    mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                }
                mp.setDataSource(clip.playUrl);
                mp.setOnPreparedListener(p -> {
                    try {
                        applyVolumeToPlayers();
                        p.start();
                        mainHandler.post(() -> updateSessionDisplay(clip.title, clip.subtitle, true, "rx"));
                    } catch (Exception ignored) {}
                });
                mp.setOnCompletionListener(p -> mainHandler.post(() -> stopClipPlayback(true)));
                mp.setOnErrorListener((p, w, ex) -> {
                    mainHandler.post(() -> stopClipPlayback(true));
                    return true;
                });
                clipPlayer = mp;
                mp.prepareAsync();
            } catch (Exception e) {
                mainHandler.post(() -> stopClipPlayback(true));
            }
        });
    }

    private void stopClipPlayback(boolean restoreLive) {
        playingClip = false;
        MediaPlayer mp = clipPlayer;
        clipPlayer = null;
        if (mp != null) {
            try { if (mp.isPlaying()) mp.stop(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
        }
        if (restoreLive) {
            applyVolumeToPlayers();
            if (autoStreamWanted) {
                updateSessionDisplay("Airband Radar • Live", "Live via " + cachedMode, true, "scan");
            } else {
                MainActivity.abandonSharedAppAudioFocusIfIdle();
            }
        }
    }

    // ==================== DYNAMIC 512x512 LIVE CAR RADAR SCOPE ARTWORK ====================

    private float[] projectToScope(double lat, double lon, float cx, float cy, float scopeR) {
        double cosLat = Math.cos(Math.toRadians(HOME_LAT));
        double dxNm = (lon - HOME_LON) * 60.0 * cosLat;
        double dyNm = -(lat - HOME_LAT) * 60.0;
        double scale = scopeR / RADAR_RANGE_NM;
        return new float[]{(float) (cx + dxNm * scale), (float) (cy + dyNm * scale)};
    }

    private void drawPlaneMarker(Canvas c, Paint p, float x, float y, int trackDeg, float sz, int color) {
        c.save();
        c.translate(x, y);
        c.rotate(trackDeg);
        Path tri = new Path();
        tri.moveTo(0, -sz);
        tri.lineTo(sz * 0.72f, sz * 0.85f);
        tri.lineTo(0, sz * 0.42f);
        tri.lineTo(-sz * 0.72f, sz * 0.85f);
        tri.close();
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        c.drawPath(tri, p);
        c.restore();
    }

    private Bitmap getOrRenderRadarArt(String title, String subtitle, String mode) {
        boolean isScopeMode = "scan".equals(mode) || "rx".equals(mode);
        String key = mode + "|" + title + "|" + subtitle + "|" + bank1OnlyActive + "|" + cachedMode
                + (isScopeMode ? ("|" + radarFrameSig) : "");
        if (cachedArt != null && key.equals(lastArtKey)) return cachedArt;
        lastArtKey = key;

        int bgCol = Color.parseColor("#050D18");
        int borderCol = Color.parseColor("#38BDF8");
        int pillBg = Color.parseColor("#0C2A45");
        int accentCol = Color.parseColor("#38BDF8");
        String badgeText = "◉ RADAR";
        if ("rx".equals(mode)) {
            bgCol = Color.parseColor("#041610");
            borderCol = Color.parseColor("#10B981");
            pillBg = Color.parseColor("#064E3B");
            accentCol = Color.parseColor("#34D399");
            badgeText = "● LIVE RX";
        } else if ("bank".equals(mode)) {
            bgCol = Color.parseColor("#0E1128");
            borderCol = Color.parseColor("#818CF8");
            pillBg = Color.parseColor("#252360");
            accentCol = Color.parseColor("#A5B4FC");
            badgeText = "SCANNER BANKS";
        } else if ("vpn".equals(mode)) {
            bgCol = Color.parseColor("#1F1016");
            borderCol = Color.parseColor("#F59E0B");
            pillBg = Color.parseColor("#451A03");
            accentCol = Color.parseColor("#FBBF24");
            badgeText = "TAILSCALE VPN";
        }

        Bitmap bmp = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        c.drawColor(bgCol);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(8f);
        p.setColor(borderCol);
        c.drawRoundRect(new RectF(10, 10, 502, 502), 30, 30, p);

        if (isScopeMode) {
            // --- Top Compact Header Bar ---
            p.setStyle(Paint.Style.FILL);
            p.setColor(pillBg);
            c.drawRoundRect(new RectF(26, 24, 212, 68), 22, 22, p);
            p.setColor(accentCol);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            p.setTextSize(23f);
            c.drawText(badgeText, 119, 54, p);

            p.setColor(Color.parseColor("#94A3B8"));
            p.setTextAlign(Paint.Align.RIGHT);
            p.setTextSize(21f);
            String topRight = trackedAircraftCount + " AC • " + (bank1OnlyActive ? "B1" : cachedMode);
            c.drawText(topRight, 484, 54, p);

            // --- Live Mini Radar Scope (centered at 256, 244; R = 156px = 100 nm) ---
            final float cx = 256f, cy = 244f, scopeR = 156f;
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.parseColor("#071525"));
            c.drawCircle(cx, cy, scopeR, p);

            // Crosshairs (N/S & E/W)
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.8f);
            p.setColor(Color.argb(45, 56, 189, 248));
            c.drawLine(cx - scopeR, cy, cx + scopeR, cy, p);
            c.drawLine(cx, cy - scopeR, cx, cy + scopeR, p);

            // 50 nm & 100 nm range rings
            p.setStrokeWidth(2.2f);
            p.setColor(Color.argb(75, 56, 189, 248));
            c.drawCircle(cx, cy, scopeR * 0.5f, p);
            p.setStrokeWidth(3f);
            p.setColor(Color.argb(135, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)));
            c.drawCircle(cx, cy, scopeR, p);

            // Range ring & compass labels
            p.setStyle(Paint.Style.FILL);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            p.setTextSize(15f);
            p.setColor(Color.parseColor("#64748B"));
            c.drawText("N", cx, cy - scopeR + 18, p);
            c.drawText("50", cx + scopeR * 0.5f - 14, cy - 5, p);
            c.drawText("100", cx + scopeR - 18, cy - 5, p);

            // Clip aircraft & sector overlays cleanly to the radar scope circle
            c.save();
            Path scopeClip = new Path();
            scopeClip.addCircle(cx, cy, scopeR - 2f, Path.Direction.CW);
            c.clipPath(scopeClip);

            List<RadarDot> dotsCopy;
            double sLat, sLon, sRad;
            synchronized (radarSnapLock) {
                dotsCopy = new ArrayList<>(radarDots);
                sLat = radarSectorLat;
                sLon = radarSectorLon;
                sRad = radarSectorRadNm;
            }

            // Active ATC sector circle (if receiving)
            if (sRad > 0.0 && (sLat != 0.0 || sLon != 0.0)) {
                float[] sPt = projectToScope(sLat, sLon, cx, cy, scopeR);
                float sPx = (float) (sRad * (scopeR / RADAR_RANGE_NM));
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb(28, 16, 185, 129));
                c.drawCircle(sPt[0], sPt[1], sPx, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2.2f);
                p.setColor(Color.argb(120, 52, 211, 153));
                p.setPathEffect(new DashPathEffect(new float[]{8f, 6f}, 0f));
                c.drawCircle(sPt[0], sPt[1], sPx, p);
                p.setPathEffect(null);
            }

            // Nearby airport reference markers (CWL, BRS, EXT)
            double[][] refs = {
                    {51.3967, -3.3433}, // CWL
                    {51.3827, -2.7191}, // BRS
                    {50.7344, -3.4139}  // EXT
            };
            String[] refNames = {"CWL", "BRS", "EXT"};
            p.setTextSize(14f);
            p.setTextAlign(Paint.Align.LEFT);
            for (int i = 0; i < refs.length; i++) {
                float[] rp = projectToScope(refs[i][0], refs[i][1], cx, cy, scopeR);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.parseColor("#475569"));
                c.drawCircle(rp[0], rp[1], 3.5f, p);
                p.setColor(Color.parseColor("#64748B"));
                c.drawText(refNames[i], rp[0] + 6, rp[1] + 5, p);
            }

            // Draw normal aircraft first, then candidates, then matched plane on top
            RadarDot matchedDot = null;
            for (RadarDot d : dotsCopy) {
                if (d.matched) {
                    matchedDot = d;
                    continue;
                }
                if (d.cand) continue;
                float[] pt = projectToScope(d.lat, d.lon, cx, cy, scopeR);
                drawPlaneMarker(c, p, pt[0], pt[1], d.track, 7.5f, Color.parseColor("#38BDF8"));
            }
            for (RadarDot d : dotsCopy) {
                if (!d.cand) continue;
                float[] pt = projectToScope(d.lat, d.lon, cx, cy, scopeR);
                drawPlaneMarker(c, p, pt[0], pt[1], d.track, 10.5f, Color.parseColor("#F59E0B"));
            }

            // Swansea home dot at center
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.parseColor("#0EA5E9"));
            c.drawCircle(cx, cy, 6.5f, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2.2f);
            p.setColor(Color.WHITE);
            c.drawCircle(cx, cy, 6.5f, p);

            // Matched aircraft highlight + bearing line from Swansea
            float[] mPt = null;
            if (matchedDot != null) {
                mPt = projectToScope(matchedDot.lat, matchedDot.lon, cx, cy, scopeR);
                // Clamp edge marker onto outer ring if matched aircraft is >100nm away
                float vx = mPt[0] - cx, vy = mPt[1] - cy;
                float distPx = (float) Math.hypot(vx, vy);
                if (distPx > scopeR - 14f && distPx > 1f) {
                    float f = (scopeR - 14f) / distPx;
                    mPt[0] = cx + vx * f;
                    mPt[1] = cy + vy * f;
                }
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(3.2f);
                p.setColor(Color.parseColor("#10B981"));
                p.setPathEffect(new DashPathEffect(new float[]{10f, 6f}, 0f));
                c.drawLine(cx, cy, mPt[0], mPt[1], p);
                p.setPathEffect(null);

                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(3.5f);
                p.setColor(Color.parseColor("#34D399"));
                c.drawCircle(mPt[0], mPt[1], 19f, p);
                drawPlaneMarker(c, p, mPt[0], mPt[1], matchedDot.track, 14f, Color.parseColor("#34D399"));
            }
            c.restore();

            // Draw crisp floating callsign tag for matched plane (unclipped so it never cuts off)
            if (matchedDot != null && mPt != null && !matchedDot.callsign.isEmpty()) {
                String tag = matchedDot.callsign;
                p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
                p.setTextSize(20f);
                float tw = p.measureText(tag) + 18f;
                float tx = Math.max(24f, Math.min(488f - tw, mPt[0] - tw / 2f));
                float ty = (mPt[1] > 140f) ? (mPt[1] - 46f) : (mPt[1] + 24f);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.parseColor("#064E3B"));
                c.drawRoundRect(new RectF(tx, ty, tx + tw, ty + 28f), 8f, 8f, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2f);
                p.setColor(Color.parseColor("#34D399"));
                c.drawRoundRect(new RectF(tx, ty, tx + tw, ty + 28f), 8f, 8f, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.WHITE);
                p.setTextAlign(Paint.Align.CENTER);
                c.drawText(tag, tx + tw / 2f, ty + 21f, p);
            }

            // --- Bottom Readout Strip ---
            String big = title != null ? title.trim() : "AIRBAND RADAR";
            if (big.length() > 22) big = big.substring(0, 21) + "…";
            p.setStyle(Paint.Style.FILL);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            p.setColor(Color.WHITE);
            p.setTextSize(big.length() > 16 ? 28f : 33f);
            c.drawText(big, 256, 446, p);

            String subLine = subtitle != null ? subtitle.trim() : "";
            if (subLine.length() > 38) subLine = subLine.substring(0, 37) + "…";
            p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.NORMAL));
            p.setColor(Color.parseColor("#CBD5E1"));
            p.setTextSize(20f);
            c.drawText(subLine, 256, 480, p);

            cachedArt = bmp;
            return bmp;
        }

        // --- Bold Status Card for VPN / Bank Switching ---
        p.setStyle(Paint.Style.FILL);
        p.setColor(pillBg);
        c.drawRoundRect(new RectF(76, 56, 436, 118), 31, 31, p);
        p.setColor(accentCol);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextSize(28f);
        c.drawText(badgeText, 256, 97, p);

        String big = title != null ? title.trim() : "AIRBAND RADAR";
        if (big.length() > 18) big = big.substring(0, 17) + "…";
        p.setColor(Color.WHITE);
        p.setTextSize(42f);
        c.drawText(big, 256, 255, p);

        String subLine = subtitle != null ? subtitle.trim() : "";
        if (subLine.length() > 34) subLine = subLine.substring(0, 33) + "…";
        p.setColor(Color.parseColor("#CBD5E1"));
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.NORMAL));
        p.setTextSize(23f);
        c.drawText(subLine, 256, 322, p);

        cachedArt = bmp;
        return bmp;
    }

    private void updateSessionDisplay(String title, String subtitle, boolean playing, String mode) {
        if (session == null) return;
        if (title != null && !title.trim().isEmpty()) lastTitle = title.trim();
        if (subtitle != null && !subtitle.trim().isEmpty()) lastSubtitle = subtitle.trim();
        if (mode != null && !mode.isEmpty()) lastMode = mode;
        lastPlaying = playing;

        try {
            Bitmap art = getOrRenderRadarArt(lastTitle, lastSubtitle, lastMode);
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, lastTitle)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, lastSubtitle)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "Swansea Airband Radar")
                    .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                    .putBitmap(MediaMetadata.METADATA_KEY_ART, art)
                    .build());

            long actions = PlaybackState.ACTION_PLAY
                    | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_PLAY_PAUSE
                    | PlaybackState.ACTION_STOP
                    | PlaybackState.ACTION_PLAY_FROM_MEDIA_ID;

            boolean ttsOn = prefs.getBoolean("tts_enabled", false);
            PlaybackState.Builder psb = new PlaybackState.Builder()
                    .setActions(actions)
                    .setState(lastPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                            PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                            lastPlaying ? 1.0f : 0.0f)
                    .addCustomAction(new PlaybackState.CustomAction.Builder(
                            CUSTOM_BANK1,
                            bank1OnlyActive ? "Restore Banks" : "Bank 1 Only",
                            R.drawable.ic_auto_bank1).build())
                    .addCustomAction(new PlaybackState.CustomAction.Builder(
                            CUSTOM_TTS,
                            ttsOn ? "TTS: ON" : "TTS: OFF",
                            R.drawable.ic_auto_tts).build())
                    .addCustomAction(new PlaybackState.CustomAction.Builder(
                            CUSTOM_RECONNECT,
                            "Reconnect / VPN",
                            R.drawable.ic_auto_reconnect).build());

            session.setPlaybackState(psb.build());
        } catch (Exception ignored) {}
    }

    // ==================== MEDIA SESSION CALLBACK ====================

    private final class AutoSessionCallback extends MediaSession.Callback {
        @Override
        public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
            if (mediaButtonIntent != null) {
                KeyEvent ke = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN && ke.getRepeatCount() == 0) {
                    int code = ke.getKeyCode();
                    // Pause / Stop MUST immediately silence stream, clips, and TTS
                    if (code == KeyEvent.KEYCODE_MEDIA_PAUSE || code == KeyEvent.KEYCODE_MEDIA_STOP) {
                        stopCarTts();
                        stopClipPlayback(false);
                        stopLiveStream(true);
                        revertToAwayScanAsync(false);
                        return true;
                    }
                    // Ignore unsolicited KEYCODE_MEDIA_PLAY sent automatically by car Bluetooth / AA on connect
                    if (code == KeyEvent.KEYCODE_MEDIA_PLAY) {
                        if (!autoStreamWanted) {
                            return true;
                        }
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_HEADSETHOOK) {
                        if (autoStreamWanted || playingClip) {
                            stopCarTts();
                            stopClipPlayback(false);
                            stopLiveStream(true);
                            revertToAwayScanAsync(false);
                        }
                        return true;
                    }
                }
            }
            return super.onMediaButtonEvent(mediaButtonIntent);
        }

        @Override
        public void onPlay() {
            // Never auto-start live audio when car Bluetooth or Android Auto fires an unsolicited onPlay() on connect!
            if (!autoStreamWanted && !userInteractedInAutoSession) {
                updateSessionDisplay("Swansea Airband Radar", "Tap Radar → Audio ON to start", false, "scan");
                return;
            }
            startLiveStream(false);
        }

        @Override
        public void onPause() {
            stopCarTts();
            stopClipPlayback(false);
            stopLiveStream(true);
            revertToAwayScanAsync(false);
        }

        @Override
        public void onStop() {
            stopCarTts();
            stopClipPlayback(false);
            stopLiveStream(true);
            revertToAwayScanAsync(false);
        }

        @Override
        public void onCustomAction(String action, Bundle extras) {
            userInteractedInAutoSession = true;
            if (CUSTOM_BANK1.equals(action)) {
                triggerBank1ToggleAsync();
            } else if (CUSTOM_TTS.equals(action)) {
                boolean next = !prefs.getBoolean("tts_enabled", false);
                prefs.edit().putBoolean("tts_enabled", next).apply();
                updateSessionDisplay(lastTitle, next ? "Car Voice TTS: ON" : "Car Voice TTS: OFF", lastPlaying, lastMode);
                notifyChildrenChanged(TAB_RADAR);
                if (next) speakCarTts("Airband voice readout enabled");
            } else if (CUSTOM_RECONNECT.equals(action)) {
                sendTailscaleConnectBroadcast();
                startLiveStream(true);
            }
        }

        @Override
        public void onPlayFromMediaId(String mediaId, Bundle extras) {
            if (mediaId == null) return;
            userInteractedInAutoSession = true;
            if ("act:toggle_audio".equals(mediaId)) {
                if (autoStreamWanted) {
                    stopLiveStream(true);
                    revertToAwayScanAsync(false);
                } else {
                    startLiveStream(false);
                }
            } else if ("act:toggle_bank1".equals(mediaId)) {
                triggerBank1ToggleAsync();
            } else if ("act:toggle_tts".equals(mediaId)) {
                onCustomAction(CUSTOM_TTS, null);
            } else if ("act:connect_vpn".equals(mediaId)) {
                sendTailscaleConnectBroadcast();
                updateSessionDisplay("Starting Tailscale VPN...", "Connecting tunnel to Airband Radar", lastPlaying, "vpn");
                cmdExec.execute(() -> {
                    String base = resolveRadarBaseUrl(true, true);
                    mainHandler.post(() -> {
                        if (!base.isEmpty()) {
                            updateSessionDisplay("Connected (" + cachedMode + ")", "Airband Radar Ready", lastPlaying, "scan");
                            if (autoStreamWanted) startLiveStream(false);
                        } else {
                            updateSessionDisplay("Tailscale VPN Off", "Enable Always-on VPN in Tailscale app", lastPlaying, "vpn");
                        }
                        notifyChildrenChanged(TAB_RADAR);
                    });
                });
            } else if ("act:reconnect".equals(mediaId)) {
                sendTailscaleConnectBroadcast();
                startLiveStream(true);
            } else if (mediaId.startsWith("call_idx:")) {
                try {
                    int idx = Integer.parseInt(mediaId.substring("call_idx:".length()));
                    playCallClipAt(idx);
                } catch (Exception ignored) {}
            } else if (mediaId.startsWith("plane:")) {
                if (!autoStreamWanted) startLiveStream(false);
            }
        }
    }
}
