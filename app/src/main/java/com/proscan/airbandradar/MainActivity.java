package com.proscan.airbandradar;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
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
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final String DEFAULT_LOCAL_URL = "http://192.168.1.31:5080";
    private static final String DEFAULT_TAILSCALE_URL = "http://100.85.223.120:5080";
    private static final String GITHUB_RELEASES_API = "https://api.github.com/repos/tfjackson2000-sudo/airband-radar-apk/releases/latest";

    private WebView webView;
    private LinearLayout splashOverlay;
    private TextView splashStatus;
    private SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private volatile String activeUrl = "";
    private volatile String activeMode = "LOCAL";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        prefs = getSharedPreferences("airband_radar_prefs", MODE_PRIVATE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#050A12"));

        webView = new WebView(this);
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

        setContentView(root);
        applyImmersiveMode();
        connectSmart();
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

        Button retryBtn = new Button(this);
        retryBtn.setText("RETRY");
        retryBtn.setOnClickListener(v -> connectSmart());
        row.addView(retryBtn);

        Button cfgBtn = new Button(this);
        cfgBtn.setText("SERVER URLS");
        cfgBtn.setOnClickListener(v -> showServerConfigDialog());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = (int) (10 * d);
        row.addView(cfgBtn, clp);

        box.addView(row);
        return box;
    }

    private void hideSplash() {
        mainHandler.post(() -> {
            if (splashOverlay != null) splashOverlay.setVisibility(View.GONE);
        });
    }

    private void showOfflineRetry(String msg) {
        if (splashOverlay != null) splashOverlay.setVisibility(View.VISIBLE);
        if (splashStatus != null) splashStatus.setText(msg + "\nCheck PC radar (:5080) or Tailscale.");
    }

    private String cleanUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replaceAll("/+$", "");
        if (!s.isEmpty() && !s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://" + s;
        }
        return s;
    }

    private boolean probeRadarServer(String baseUrl, int timeoutMs) {
        if (baseUrl == null || baseUrl.isEmpty()) return false;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(baseUrl + "/api/state").openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("GET");
            return c.getResponseCode() == 200;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void connectSmart() {
        final String localUrl = cleanUrl(prefs.getString("local_url", DEFAULT_LOCAL_URL));
        final String tsUrl = cleanUrl(prefs.getString("tailscale_url", DEFAULT_TAILSCALE_URL));
        mainHandler.post(() -> {
            if (splashOverlay != null) splashOverlay.setVisibility(View.VISIBLE);
            if (splashStatus != null) splashStatus.setText("Connecting to Home Wi-Fi / Tailscale...");
        });

        executor.execute(() -> {
            String picked = "";
            String mode = "LOCAL";
            if (probeRadarServer(localUrl, 1300)) {
                picked = localUrl;
                mode = "LOCAL";
            } else if (probeRadarServer(tsUrl, 2600)) {
                picked = tsUrl;
                mode = "TAILSCALE";
            } else if (!localUrl.isEmpty()) {
                picked = localUrl;
                mode = "LOCAL";
            } else {
                picked = tsUrl;
                mode = "TAILSCALE";
            }
            activeUrl = picked;
            activeMode = mode;
            final String finalUrl = picked;
            final String finalMode = mode;
            mainHandler.post(() -> {
                if (splashStatus != null) splashStatus.setText("Loading (" + finalMode + "): " + finalUrl);
                webView.loadUrl(finalUrl);
            });
        });
    }

    private void injectAppControls(WebView wv) {
        String js = "(function(){"
                + "try{"
                + "var wb=document.getElementById('btn-wake');"
                + "if(wb){wb.textContent='AWAKE';wb.classList.add('on');}"
                + "var pills=document.querySelector('.pills');"
                + "if(pills&&!document.getElementById('btn-apk-net')){"
                + "  var nb=document.createElement('button');"
                + "  nb.id='btn-apk-net';nb.type='button';nb.className='pill btn';"
                + "  nb.textContent=" + JSONObject.quote(activeMode) + ";"
                + "  nb.onclick=function(){if(window.AirbandApp)window.AirbandApp.openServerDialog();};"
                + "  pills.appendChild(nb);"
                + "}"
                + "}catch(e){}"
                + "})();";
        wv.evaluateJavascript(js, null);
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
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(GITHUB_RELEASES_API).openConnection();
                c.setRequestProperty("User-Agent", "AirbandRadarAPK");
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                if (c.getResponseCode() == 200) {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line);
                    }
                    JSONObject jo = new JSONObject(sb.toString());
                    JSONArray assets = jo.optJSONArray("assets");
                    String dlUrl = jo.optString("html_url", "");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.optJSONObject(i);
                            if (a != null && a.optString("name", "").endsWith(".apk")) {
                                dlUrl = a.optString("browser_download_url", dlUrl);
                                break;
                            }
                        }
                    }
                    final String target = dlUrl;
                    final String relBody = jo.optString("body", "Latest Airband Radar release");
                    mainHandler.post(() -> new AlertDialog.Builder(MainActivity.this)
                            .setTitle("Airband Radar Release")
                            .setMessage(relBody)
                            .setPositiveButton("Download APK", (d, w) -> {
                                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(target))); } catch (Exception ignored) {}
                            })
                            .setNegativeButton("Close", null)
                            .show());
                    return;
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
            mainHandler.post(() -> Toast.makeText(MainActivity.this, "No release found yet", Toast.LENGTH_SHORT).show());
        });
    }

    private void applyImmersiveMode() {
        try {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            );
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
        applyImmersiveMode();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onDestroy() {
        try { executor.shutdownNow(); } catch (Exception ignored) {}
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
    }
}
