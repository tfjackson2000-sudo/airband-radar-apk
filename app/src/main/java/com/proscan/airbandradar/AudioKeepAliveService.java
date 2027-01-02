package com.proscan.airbandradar;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

public class AudioKeepAliveService extends Service {

    public static final String ACT_STOP_AUDIO = "com.proscan.airbandradar.ACT_STOP_AUDIO";
    public static final String EXTRA_TITLE = "notif_title";
    public static final String EXTRA_SUBTITLE = "notif_subtitle";
    private static final String CHANNEL_ID = "airband_radar_audio_channel";
    private static final int NOTIF_ID = 2001;

    private static volatile Runnable sStopAudioCallback = null;
    private static volatile Runnable sAutoStopCallback = null;
    private static volatile boolean sRunning = false;

    private PowerManager.WakeLock cpuWakeLock;
    private WifiManager.WifiLock wifiLock;
    private String currentTitle = "Airband Radar • Live Audio";
    private String currentSubtitle = "Live scanner audio & TTS active in background";

    public static void setStopAudioCallback(Runnable cb) {
        sStopAudioCallback = cb;
    }

    public static void setAutoStopCallback(Runnable cb) {
        sAutoStopCallback = cb;
    }

    public static void updateNotificationState(Context ctx, String title, String subtitle, boolean startIfNeeded) {
        if (ctx == null) return;
        if (!startIfNeeded && !sRunning) return;
        try {
            Intent svc = new Intent(ctx, AudioKeepAliveService.class);
            if (title != null && !title.trim().isEmpty()) svc.putExtra(EXTRA_TITLE, title.trim());
            if (subtitle != null && !subtitle.trim().isEmpty()) svc.putExtra(EXTRA_SUBTITLE, subtitle.trim());
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc);
            else ctx.startService(svc);
        } catch (Exception ignored) {}
    }

    public static void stopServiceSafely(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.stopService(new Intent(ctx, AudioKeepAliveService.class));
        } catch (Exception ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sRunning = true;
        acquireLocks();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        createChannelIfNeeded();
        if (intent != null && ACT_STOP_AUDIO.equals(intent.getAction())) {
            Runnable cb = sStopAudioCallback;
            if (cb != null) {
                try { cb.run(); } catch (Exception ignored) {}
            } else {
                try { MainActivity.stopPhoneAudioFromAuto(); } catch (Exception ignored) {}
            }
            Runnable acb = sAutoStopCallback;
            if (acb != null) {
                try { acb.run(); } catch (Exception ignored) {}
            } else {
                try { AirbandAutoMediaService.stopAllAudioFromExternal(); } catch (Exception ignored) {}
            }
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (intent != null) {
            String t = intent.getStringExtra(EXTRA_TITLE);
            String s = intent.getStringExtra(EXTRA_SUBTITLE);
            if (t != null && !t.trim().isEmpty()) currentTitle = t.trim();
            if (s != null && !s.trim().isEmpty()) currentSubtitle = s.trim();
        }

        Notification notif = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, notif);
        }
        acquireLocks();
        return START_STICKY;
    }

    private Notification buildNotification() {
        int piFlags = Build.VERSION.SDK_INT >= 23
                ? (PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                : PendingIntent.FLAG_UPDATE_CURRENT;

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        Intent stopIntent = new Intent(this, AudioKeepAliveService.class);
        stopIntent.setAction(ACT_STOP_AUDIO);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent, piFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        builder.setContentTitle(currentTitle)
                .setContentText(currentSubtitle)
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setContentIntent(openPi)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause, "Pause / Stop", stopPi);

        return builder.build();
    }

    private void acquireLocks() {
        try {
            if (cpuWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirbandRadar:CpuAudioLock");
                    cpuWakeLock.setReferenceCounted(false);
                }
            }
            if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
                cpuWakeLock.acquire();
            }

            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "AirbandRadar:WifiAudioLock");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Exception ignored) {}
    }

    private void createChannelIfNeeded() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Airband Radar Background Audio", NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Keeps live airband audio and TTS running when minimised, on Android Auto, or screen is off");
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        try { if (cpuWakeLock != null && cpuWakeLock.isHeld()) cpuWakeLock.release(); } catch (Exception ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
