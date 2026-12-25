package app.streambeam.caster;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.webkit.WebResourceError;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.GeolocationPermissions;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.util.Collections;

/**
 * Hosts the StreamBeam web app full screen and gives it the native bridge (window.StreamBeamNative)
 * for finding and controlling screens on the local network. Only the app's own site gets the bridge.
 */
public class MainActivity extends Activity {
    private static final int FILE_REQUEST = 41;
    private static final int LOCATION_REQUEST = 42;

    private FrameLayout root;
    private WebView web;
    private Bridge bridge;
    private Uri start;
    private ValueCallback<Uri[]> fileCallback;
    private View customView;
    private WebChromeClient.CustomViewCallback customCallback;
    private GeolocationPermissions.Callback geoCallback;
    private String geoOrigin;
    private final Handler main = new Handler(Looper.getMainLooper());
    private View offline;
    private boolean shown;
    /** If the page has drawn nothing after 15 s (a Wi-Fi with no internet makes requests hang), say why. */
    private final Runnable slow = () -> { if (!shown) showOffline(); };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Activation.required() && !Activation.isActive(this)) {
            // Not activated on this phone yet: the activation screen takes over (and handles ?act= links).
            startActivity(new Intent(this, ActivationActivity.class).setData(getIntent().getData()));
            finish();
            return;
        }
        start = Uri.parse(getString(R.string.start_url));
        root = new FrameLayout(this);
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        // The web app shows the IPTV-only edition when it sees SBEdition/iptv.
        s.setUserAgentString(s.getUserAgentString() + " StreamBeamApp/" + BuildConfig.VERSION_NAME
                + ("iptv".equals(BuildConfig.EDITION) ? " SBEdition/iptv" : ""));
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());

        MirrorService.restoreVolume(this); // in case Android closed the app while it was mirroring
        bridge = new Bridge(this);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            String origin = start.getScheme() + "://" + start.getAuthority();
            WebViewCompat.addWebMessageListener(web, "StreamBeamNative", Collections.singleton(origin), bridge);
        }

        if (state != null && !IPTV) web.restoreState(state);
        else load(urlFor(getIntent()));
    }

    private static final boolean IPTV = "iptv".equals(BuildConfig.EDITION);

    private void load(String url) {
        shown = false;
        hideOffline();
        main.removeCallbacks(slow);
        main.postDelayed(slow, 15000);
        web.loadUrl(url);
    }

    /** Shown instead of a blank white screen when the app's page can't be reached. */
    private void showOffline() {
        if (offline != null) return;
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(Color.rgb(0xee, 0xef, 0xf1));
        box.setPadding((int) (32 * dp), 0, (int) (32 * dp), 0);
        TextView title = new TextView(this);
        title.setText("Can\u2019t reach " + getString(R.string.app_name));
        title.setTextColor(Color.rgb(0x1c, 0x1d, 0x21));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setGravity(Gravity.CENTER);
        TextView msg = new TextView(this);
        msg.setText("This Wi-Fi may have no internet (a TV or car access point, for example). "
                + "Turn on mobile data or choose another Wi-Fi, then tap Try again.");
        msg.setTextColor(Color.rgb(0x5a, 0x5c, 0x63));
        msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        msg.setGravity(Gravity.CENTER);
        msg.setPadding(0, (int) (12 * dp), 0, (int) (20 * dp));
        Button retry = new Button(this);
        retry.setText("Try again");
        retry.setOnClickListener(v -> load(urlFor(getIntent())));
        Button wifi = new Button(this);
        wifi.setText("Wi-Fi settings");
        wifi.setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)); } catch (ActivityNotFoundException ignored) { }
        });
        box.addView(title);
        box.addView(msg);
        box.addView(retry);
        box.addView(wifi);
        offline = box;
        root.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void hideOffline() {
        if (offline == null) return;
        root.removeView(offline);
        offline = null;
    }

    /** Shortcuts and links open their own address inside the app; anything else opens the start page. */
    private String urlFor(Intent intent) {
        Uri data = intent != null ? intent.getData() : null;
        if (data != null && "https".equals(data.getScheme()) && start.getHost() != null && start.getHost().equals(data.getHost())) return edition(data).toString();
        return edition(start).toString();
    }

    /** Rity IPTV always asks for the current page (never a copy saved on the phone) and names its edition in the
     *  address as well as in the user agent. The page removes both from the address bar. */
    private static Uri edition(Uri u) {
        if (!IPTV) return u;
        return u.buildUpon().appendQueryParameter("edition", "iptv").appendQueryParameter("fresh", Long.toString(System.currentTimeMillis())).build();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getData() != null) load(urlFor(intent));
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (web != null) web.saveState(out);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (customView != null) hideCustomView();
        else if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(slow);
        if (bridge != null) bridge.release();
        if (web != null) web.destroy();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == Bridge.MIRROR_REQUEST) {
            bridge.onMirrorPermission(result, data);
            return;
        }
        if (request == Bridge.PICK_REQUEST) {
            bridge.onFilesPicked(result, data);
            return;
        }
        if (request == FILE_REQUEST && fileCallback != null) {
            fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
            fileCallback = null;
        } else super.onActivityResult(request, result, data);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        if (request == Bridge.PERMISSION_REQUEST && bridge != null) {
            bridge.onMirrorPermissions();
            return;
        }
        if (request == LOCATION_REQUEST && geoCallback != null) {
            geoCallback.invoke(geoOrigin, results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED, false);
            geoCallback = null;
        }
    }

    private void openExternal(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void hideCustomView() {
        if (customView == null) return;
        root.removeView(customView);
        customView = null;
        web.setVisibility(View.VISIBLE);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        if (customCallback != null) customCallback.onCustomViewHidden();
        customCallback = null;
    }

    private class Client extends WebViewClient {
        @Override
        public void onPageCommitVisible(WebView view, String url) {
            // Something of the page is on screen: no white screen, so no message.
            shown = true;
            main.removeCallbacks(slow);
            hideOffline();
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame()) {
                main.removeCallbacks(slow);
                shown = false;
                showOffline();
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            String scheme = uri.getScheme();
            boolean isWeb = "https".equals(scheme) || "http".equals(scheme);
            if (isWeb && start.getHost() != null && start.getHost().equals(uri.getHost())) return false;
            if ("intent".equals(scheme)) {
                try {
                    Intent intent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME);
                    intent.addCategory(Intent.CATEGORY_BROWSABLE);
                    intent.setComponent(null);
                    intent.setSelector(null);
                    try {
                        startActivity(intent);
                    } catch (ActivityNotFoundException e) {
                        String fallback = intent.getStringExtra("browser_fallback_url");
                        if (fallback != null) openExternal(Uri.parse(fallback));
                        else if (intent.getPackage() != null) openExternal(Uri.parse("market://details?id=" + intent.getPackage()));
                    }
                } catch (Exception ignored) {
                }
                return true;
            }
            openExternal(uri);
            return true;
        }
    }

    private class Chrome extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            try {
                startActivityForResult(params.createIntent(), FILE_REQUEST);
            } catch (ActivityNotFoundException e) {
                fileCallback = null;
                return false;
            }
            return true;
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onShowCustomView(View view, CustomViewCallback callback) {
            if (customView != null) {
                callback.onCustomViewHidden();
                return;
            }
            customView = view;
            customCallback = callback;
            root.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            web.setVisibility(View.GONE);
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            // Watching full screen: landscape, either way round
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        }

        @Override
        public void onHideCustomView() {
            hideCustomView();
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
            if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                callback.invoke(origin, true, false);
                return;
            }
            geoCallback = callback;
            geoOrigin = origin;
            requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION}, LOCATION_REQUEST);
        }
    }
}
