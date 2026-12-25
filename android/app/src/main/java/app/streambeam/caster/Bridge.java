package app.streambeam.caster;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.projection.MediaProjectionManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.View;
import android.view.Window;
import android.webkit.WebView;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The message channel between the web app and Android. The page sends {id, cmd, args};
 * replies are {id, ok, result|error}, and the app pushes {event: devices|status|session}.
 * Device ids are "cast:<route>" (Google Cast) or "dlna:<udn>" (UPnP/DLNA renderers).
 */
class Bridge implements WebViewCompat.WebMessageListener {
    private static final long SCAN_MS = 9000;
    static final int PICK_REQUEST = 43;
    static final int MIRROR_REQUEST = 44;

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CastHelper cast;
    private final Dlna dlna;
    private JavaScriptReplyProxy reply;
    private boolean scanning;
    private String active;
    private final Runnable endScan;
    private final LocalServer files = new LocalServer();
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private int pickId = -1;
    private int mirrorId = -1;
    private String mirrorDevice;
    private Media mirrorMedia;
    private int catchUpMinutes; // > 0 every so many minutes, -1 when the car falls behind, 0 off
    private int lagChecks;
    private long lastCatchUp, mirrorLiveAt;
    private boolean positionSeen, lagFallback;
    /** Optional automatic Catch up while mirroring (runs here, so it keeps going while another app is open). */
    private final Runnable autoCatchUp = new Runnable() {
        @Override
        public void run() {
            if (MirrorService.isRunning() && mirrorMedia != null && (catchUpMinutes > 0 || lagFallback)) {
                Bridge.this.dlna.play(mirrorDevice, mirrorMedia, quiet());
                Bridge.this.main.postDelayed(this, (catchUpMinutes > 0 ? catchUpMinutes : 10) * 60_000L);
            }
        }
    };
    private boolean mirrorStoppedByPage;
    private String relayUrl;
    private boolean mirrorSound, mirrorMute;
    private final java.util.concurrent.ExecutorService net = Executors.newCachedThreadPool();

    Bridge(Activity activity) {
        this.activity = activity;
        cast = CastHelper.create(activity, this);
        dlna = new Dlna(activity, this);
        // The "Playing on the TV" notification's Stop button stops the TV too, and tells the page.
        PlaybackService.onStop = () -> {
            String device = active;
            if (device == null) return;
            if (device.startsWith("cast:")) cast.command("stop", 0, quiet());
            else dlna.command("stop", 0, quiet());
            status(device, "idle", 0, 0);
        };
        dlna.listen();
        endScan = () -> {
            scanning = false;
            cast.stopActiveScan();
            devicesChanged();
        };
    }

    @Override
    public void onPostMessage(WebView view, WebMessageCompat message, Uri sourceOrigin, boolean isMainFrame, JavaScriptReplyProxy replyProxy) {
        if (!isMainFrame) return;
        reply = replyProxy;
        int id = 0;
        try {
            JSONObject m = new JSONObject(message.getData());
            id = m.optInt("id");
            JSONObject args = m.optJSONObject("args");
            handle(id, m.optString("cmd"), args != null ? args : new JSONObject());
        } catch (Exception e) {
            reply(id, false, e.getMessage());
        }
    }

    private void handle(int id, String cmd, JSONObject a) throws JSONException {
        Done done = callback(id);
        switch (cmd) {
            case "scan":
                startScan();
                done.ok();
                break;
            case "stopScan":
                main.removeCallbacks(endScan);
                endScan.run();
                done.ok();
                break;
            case "connect": {
                String device = a.getString("deviceId");
                if (cast.has(device)) cast.connect(device, wrap(device, new Done() {
                    @Override
                    public void ok() {
                        stayConnected();
                        done.ok();
                    }

                    @Override
                    public void fail(String error) {
                        done.fail(error);
                    }
                }));
                else if (dlna.has(device)) {
                    active = device;
                    stayConnected();
                    done.ok();
                } else done.fail("That screen isn’t available. Search again.");
                break;
            }
            case "play": {
                String device = a.getString("deviceId");
                Media media = new Media(a.getString("url"), a.optString("title", "Video"), a.optString("mime", "video/mp4"), a.optDouble("start", 0), a.optBoolean("live"));
                if (!cast.has(device) && !dlna.has(device)) {
                    done.fail("That screen isn’t available. Search again.");
                } else if (dlna.has(device) && isHls(media)) {
                    // Many car units can't play HLS: relay the channel to them as one continuous MPEG-TS stream.
                    String host = dlna.hostOf(device);
                    work.execute(() -> {
                        try {
                            if (relayUrl != null) files.remove(relayUrl);
                            relayUrl = files.addLive(new HlsRelay(media.url), "channel.ts", "video/mp2t");
                            Media relayed = new Media(files.publicUrl(relayUrl, host), media.title, "video/mp2t", 0, true);
                            main.post(() -> startPlay(device, relayed, done));
                        } catch (IOException e) {
                            main.post(() -> done.fail("Couldn’t start the channel."));
                        }
                    });
                } else if (files.owns(media.url)) {
                    // A file from this phone: give the screen this phone's address on the network that reaches it.
                    String host = cast.has(device) ? cast.hostOf(device) : dlna.hostOf(device);
                    work.execute(() -> {
                        Media shared = media.withUrl(files.publicUrl(media.url, host));
                        main.post(() -> startPlay(device, shared, done));
                    });
                } else if (dlna.has(device) && media.url.matches("(?i)^https?://.+")) {
                    // TVs fetch the link themselves. If one refuses it (IPTV servers redirect, send no DLNA headers or a
                    // type the TV doesn't know), send it through this phone instead, which adds what DLNA TVs need.
                    String host = dlna.hostOf(device);
                    startPlay(device, media, new Done() {
                        @Override
                        public void ok() {
                            done.ok();
                        }

                        @Override
                        public void fail(String direct) {
                            work.execute(() -> {
                                try {
                                    Media relayed = media.withUrl(files.publicUrl(files.proxyUrl(media.url), host));
                                    main.post(() -> startPlay(device, relayed, new Done() {
                                        @Override
                                        public void ok() {
                                            done.ok();
                                        }

                                        @Override
                                        public void fail(String error) {
                                            done.fail(direct);
                                        }
                                    }));
                                } catch (IOException e) {
                                    main.post(() -> done.fail(direct));
                                }
                            });
                        }
                    });
                } else startPlay(device, media, done);
                break;
            }
            case "pickFiles":
                pickFiles(id);
                break;
            case "mirrorStart":
                mirrorMute = a.optBoolean("mute", true);
                catchUpMinutes = a.optInt("catchUp", 0);
                startMirror(id, a.getString("deviceId"), a.optBoolean("sound", true));
                break;
            case "mirrorResync":
                // The car's player only ever adds delay (it waits whenever it runs short and never skips ahead).
                // Reopening the live video makes it start again from the newest picture.
                if (!MirrorService.isRunning() || mirrorMedia == null) done.fail("Mirroring isn’t on.");
                else dlna.play(mirrorDevice, mirrorMedia, done);
                break;
            case "mirrorAuto":
                catchUpMinutes = a.optInt("minutes", 0);
                scheduleCatchUp();
                done.ok();
                break;
            case "mirrorStop":
                mirrorStoppedByPage = MirrorService.isRunning();
                stopMirror();
                done.ok();
                break;
            case "pause":
            case "resume":
            case "seek":
            case "volume":
            case "rate":
            case "stop": {
                if ("stop".equals(cmd)) endKeepAwake(true);
                double value = a.optDouble("value", 0);
                if (active == null) done.fail("Nothing is playing on a screen.");
                else if (active.startsWith("cast:")) cast.command(cmd, value, done);
                else dlna.command(cmd, value, done);
                break;
            }
            case "disconnect":
                endKeepAwake(true);
                // Disconnecting from the screen also ends mirroring to it, which gives the phone its volume back.
                if (MirrorService.isRunning()) {
                    mirrorStoppedByPage = true;
                    stopMirror();
                }
                cast.disconnect();
                dlna.disconnect();
                active = null;
                done.ok();
                break;
            case "http":
                fetch(id, a.getString("url"));
                break;
            case "proxy": {
                String target = a.getString("url");
                work.execute(() -> {
                    try {
                        String local = files.proxyUrl(target);
                        send(new JSONObject().put("id", id).put("ok", true).put("result", new JSONObject().put("url", local)));
                    } catch (Exception e) {
                        reply(id, false, "Couldn’t open the stream.");
                    }
                });
                break;
            }
            case "theme":
                applyTheme(a.optBoolean("dark"), a.optString("top", "#D9DADE"), a.optString("bottom", "#FCFCFD"));
                done.ok();
                break;
            case "screen": {
                // Idle: dim this window to the lowest brightness (brightness isn't part of a screen capture, so
                // the car's picture stays bright) and keep the phone awake while mirroring.
                boolean dim = a.optBoolean("dim"), awake = a.optBoolean("awake");
                main.post(() -> {
                    Window w = activity.getWindow();
                    android.view.WindowManager.LayoutParams lp = w.getAttributes();
                    lp.screenBrightness = dim ? 0.01f : android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
                    w.setAttributes(lp);
                    if (awake) w.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    else w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                });
                done.ok();
                break;
            }
            case "hotspot": {
                boolean on = hotspotOn(), opened = false;
                if (!on && a.optBoolean("openIfOff", false) || a.optBoolean("open", false)) opened = openHotspotSettings();
                send(new JSONObject().put("id", id).put("ok", true).put("result", new JSONObject().put("on", on).put("opened", opened)));
                break;
            }
            case "assistant":
                if (openAssistant()) done.ok();
                else done.fail("No assistant app was found on this phone.");
                break;
            case "openCastSettings":
                openCastSettings();
                done.ok();
                break;
            default:
                done.fail("Unknown command: " + cmd);
        }
    }

    private static boolean isHls(Media m) {
        String path = m.url.split("\\?")[0].toLowerCase(java.util.Locale.US);
        return m.mime.toLowerCase(java.util.Locale.US).contains("mpegurl") || path.endsWith(".m3u8");
    }

    private void startPlay(String device, Media media, Done done) {
        Done playing = new Done() {
            @Override
            public void ok() {
                // Keep the phone working while the TV plays, also with the phone locked.
                playingOnTv = true;
                main.removeCallbacks(stopKeepAwake);
                PlaybackService.start(activity, media.title);
                done.ok();
            }

            @Override
            public void fail(String error) {
                done.fail(error);
            }
        };
        if (cast.has(device)) cast.play(device, media, wrap(device, playing));
        else if (dlna.has(device)) dlna.play(device, media, wrap(device, playing));
        else done.fail("That screen isn’t available. Search again.");
    }

    /* The phone stays awake for the TV while it plays, and also while it's only connected: otherwise the phone
       sleeps after a few idle minutes, stops answering the TV and the TV reads as disconnected. It lets go when
       the TV is stopped or disconnected, or after 30 minutes connected with nothing playing. */
    private static final long IDLE_KEEP_MS = 30 * 60_000L;
    private final Runnable stopKeepAwake = () -> PlaybackService.stop(Bridge.this.activity);

    private volatile boolean playingOnTv;

    private void endKeepAwake(boolean now) {
        playingOnTv = false;
        main.removeCallbacks(stopKeepAwake);
        if (now) PlaybackService.stop(activity);
        else main.postDelayed(stopKeepAwake, IDLE_KEEP_MS);
    }

    /** Connected to a TV, nothing playing yet: keep the phone awake for it (released after 30 idle minutes). */
    private void stayConnected() {
        main.post(() -> {
            if (playingOnTv) return; // already kept awake for as long as it plays
            main.removeCallbacks(stopKeepAwake);
            if (!PlaybackService.running) PlaybackService.start(activity, "Connected to the TV", activity.getString(R.string.app_name));
            main.postDelayed(stopKeepAwake, IDLE_KEEP_MS);
        });
    }

    /* ---------- Mirror to a DLNA screen: the phone screen as a live MPEG-TS video ---------- */

    private void startMirror(int id, String device, boolean sound) {
        if (!dlna.has(device)) {
            reply(id, false, cast.has(device) ? "For Chromecast and Google TV, use Android’s Cast option." : "That screen isn’t available. Search again.");
            return;
        }
        if (MirrorService.isRunning()) MirrorService.stop(activity);
        mirrorId = id;
        mirrorDevice = device;
        mirrorSound = sound && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        List<String> ask = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ask.add(Manifest.permission.POST_NOTIFICATIONS); // for the Stop notification
        }
        if (mirrorSound && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ask.add(Manifest.permission.RECORD_AUDIO); // to send the phone's sound with the picture
        }
        // Ask first and open Android's screen-sharing question only after the answer: shown together, the sound
        // permission was often left unanswered and mirroring started without sound.
        if (!ask.isEmpty()) activity.requestPermissions(ask.toArray(new String[0]), PERMISSION_REQUEST);
        else askScreenCapture();
    }

    static final int PERMISSION_REQUEST = 45;

    /** Called by the activity once the person answered the permission questions for mirroring. */
    void onMirrorPermissions() {
        if (mirrorId >= 0) askScreenCapture();
    }

    private void askScreenCapture() {
        MediaProjectionManager mpm = (MediaProjectionManager) activity.getSystemService(Activity.MEDIA_PROJECTION_SERVICE);
        activity.startActivityForResult(mpm.createScreenCaptureIntent(), MIRROR_REQUEST);
    }

    /** Called by the activity with Android's screen-sharing consent. */
    void onMirrorPermission(int resultCode, Intent data) {
        int id = mirrorId;
        mirrorId = -1;
        String device = mirrorDevice;
        if (id < 0) return;
        if (resultCode != Activity.RESULT_OK || data == null) {
            reply(id, false, "Screen sharing wasn’t allowed.");
            return;
        }
        final boolean[] answered = {false};
        MirrorService.server = files;
        MirrorService.listener = new MirrorService.Listener() {
            @Override
            public void onLive(String localUrl) {
                String host = dlna.hostOf(device);
                work.execute(() -> {
                    Media screen = new Media(files.publicUrl(localUrl, host), "Phone screen", "video/mp2t", 0, true);
                    mirrorMedia = screen;
                    main.post(() -> dlna.play(device, screen, new Done() {
                        @Override
                        public void ok() {
                            active = device;
                            answered[0] = true;
                            reply(id, true, null);
                            mirrorEvent("live", null);
                            scheduleCatchUp();
                        }

                        @Override
                        public void fail(String error) {
                            answered[0] = true;
                            reply(id, false, error);
                            main.post(() -> MirrorService.stop(activity));
                        }
                    }));
                });
            }

            @Override
            public void onStopped(String error) {
                if (!answered[0]) {
                    answered[0] = true;
                    reply(id, false, error != null ? error : "Screen sharing stopped.");
                }
                // Stopped from the notification or by Android: stop the screen too. When the page stopped it,
                // the page decides (it may be about to play a video there).
                if (!mirrorStoppedByPage && device != null && device.equals(active)) dlna.command("stop", 0, quiet());
                mirrorStoppedByPage = false;
                mirrorEvent("stopped", error);
            }
        };
        Intent service = new Intent(activity, MirrorService.class)
                .putExtra(MirrorService.EXTRA_CODE, resultCode)
                .putExtra(MirrorService.EXTRA_DATA, data)
                .putExtra(MirrorService.EXTRA_SOUND, mirrorSound)
                .putExtra(MirrorService.EXTRA_MUTE, mirrorMute);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) activity.startForegroundService(service);
        else activity.startService(service);
    }

    /*
     * Automatic catch up when the car actually lags: the car says how far it has played since it got its first
     * picture, and the phone knows how long ago that was; the difference is the delay sitting in the car's buffer.
     * Over 2.5 s three checks in a row (about 3 s) restarts the car's player at the newest picture, at most every
     * 45 s. A car that never reports its position gets a catch up every 10 minutes instead.
     */
    private void checkLag(double position) {
        long now = System.currentTimeMillis(), since = MirrorService.playingSince();
        if (mirrorLiveAt == 0) mirrorLiveAt = now;
        if (position > 0.5) positionSeen = true;
        if (!positionSeen) {
            if (!lagFallback && now - mirrorLiveAt > 30_000) { // this car doesn't say how far it has played
                lagFallback = true;
                main.removeCallbacks(autoCatchUp);
                main.postDelayed(autoCatchUp, 10 * 60_000L);
            }
            return;
        }
        if (since == 0 || now - lastCatchUp < 45_000) return;
        double delay = (now - since) / 1000.0 - position;
        lagChecks = delay > 2.5 ? lagChecks + 1 : 0;
        if (lagChecks >= 3 && mirrorMedia != null) {
            lagChecks = 0;
            lastCatchUp = now;
            positionSeen = false; // the restarted player counts from zero again
            mirrorLiveAt = now;
            dlna.play(mirrorDevice, mirrorMedia, quiet());
            mirrorEvent("caughtup", null);
        }
    }

    private void scheduleCatchUp() {
        main.removeCallbacks(autoCatchUp);
        lagChecks = 0;
        lastCatchUp = System.currentTimeMillis();
        mirrorLiveAt = 0;
        positionSeen = false;
        lagFallback = false;
        if (catchUpMinutes > 0 && MirrorService.isRunning()) main.postDelayed(autoCatchUp, catchUpMinutes * 60_000L);
    }

    private void stopMirror() {
        if (MirrorService.isRunning()) MirrorService.stop(activity);
    }

    private void mirrorEvent(String state, String error) {
        try {
            JSONObject o = new JSONObject().put("event", "mirror").put("state", state).put("deviceId", mirrorDevice);
            if (error != null) o.put("error", error);
            send(o);
        } catch (JSONException ignored) {
        }
    }

    private static Done quiet() {
        return new Done() {
            @Override
            public void ok() {
            }

            @Override
            public void fail(String error) {
            }
        };
    }

    /* ---------- Files from this phone ---------- */

    private void pickFiles(int id) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "audio/*"});
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        pickId = id;
        try {
            activity.startActivityForResult(intent, PICK_REQUEST);
        } catch (ActivityNotFoundException e) {
            pickId = -1;
            reply(id, false, "No file picker on this phone.");
        }
    }

    /** Called by the activity with the picker's result. */
    void onFilesPicked(int resultCode, Intent data) {
        int id = pickId;
        pickId = -1;
        if (id < 0) return;
        List<Uri> uris = new ArrayList<>();
        if (resultCode == Activity.RESULT_OK && data != null) {
            ClipData clip = data.getClipData();
            if (clip != null) for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
            else if (data.getData() != null) uris.add(data.getData());
        }
        work.execute(() -> {
            JSONArray list = new JSONArray();
            for (Uri uri : uris) {
                try {
                    list.put(register(uri));
                } catch (Exception ignored) {
                }
            }
            try {
                send(new JSONObject().put("id", id).put("ok", true).put("result", new JSONObject().put("files", list)));
            } catch (JSONException ignored) {
            }
        });
    }

    private JSONObject register(Uri uri) throws IOException, JSONException {
        ContentResolver resolver = activity.getContentResolver();
        String name = "Video";
        long size = -1;
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                if (!c.isNull(0)) name = c.getString(0);
                if (!c.isNull(1)) size = c.getLong(1);
            }
        }
        String mime = resolver.getType(uri);
        if (mime == null) mime = "video/mp4";
        final long length = size;
        LocalServer.Source source = new LocalServer.Source() {
            @Override
            public long size() {
                return length;
            }

            @Override
            public InputStream open(long offset) throws IOException {
                ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "r");
                if (pfd == null) throw new IOException("Can’t open the file.");
                FileInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
                try {
                    in.getChannel().position(offset);
                } catch (IOException e) {
                    long skipped = 0;
                    while (skipped < offset) {
                        long n = in.skip(offset - skipped);
                        if (n <= 0) break;
                        skipped += n;
                    }
                }
                return in;
            }
        };
        String url = files.add(source, name, mime);
        return new JSONObject().put("url", url).put("name", name).put("size", size).put("mime", mime);
    }

    /** Remembers which screen is in use once a command to it succeeds. */
    private Done wrap(String device, Done done) {
        return new Done() {
            @Override
            public void ok() {
                active = device;
                done.ok();
            }

            @Override
            public void fail(String error) {
                done.fail(error);
            }
        };
    }

    private Done callback(int id) {
        return new Done() {
            @Override
            public void ok() {
                reply(id, true, null);
            }

            @Override
            public void fail(String error) {
                reply(id, false, error);
            }
        };
    }

    private void startScan() {
        scanning = true;
        cast.startActiveScan();
        dlna.discover();
        main.removeCallbacks(endScan);
        main.postDelayed(endScan, SCAN_MS);
        devicesChanged();
    }

    /** Status and navigation bars take the colours at the top and bottom of the page, with matching icons. */
    @SuppressWarnings("deprecation")
    private void applyTheme(boolean dark, String top, String bottom) {
        Window w = activity.getWindow();
        try {
            w.setStatusBarColor(Color.parseColor(top));
            w.setNavigationBarColor(Color.parseColor(bottom));
        } catch (IllegalArgumentException ignored) {
        }
        View decor = w.getDecorView();
        int flags = decor.getSystemUiVisibility();
        flags = dark ? flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR : flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags = dark ? flags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : flags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        decor.setSystemUiVisibility(flags);
    }

    /**
     * Opens the phone's default assistant (Gemini, Google Assistant, Bixby…): first the app chosen in
     * Settings → Default apps → Digital assistant, then whatever answers the standard assist or voice actions.
     */
    private boolean openAssistant() {
        String pkg = null;
        try {
            String chosen = Settings.Secure.getString(activity.getContentResolver(), "assistant");
            if (chosen == null || chosen.isEmpty()) chosen = Settings.Secure.getString(activity.getContentResolver(), "voice_interaction_service");
            if (chosen != null && chosen.contains("/")) pkg = chosen.substring(0, chosen.indexOf('/'));
        } catch (RuntimeException ignored) {
        }
        List<Intent> tries = new ArrayList<>();
        if (pkg != null) {
            tries.add(new Intent(Intent.ACTION_ASSIST).setPackage(pkg));
            tries.add(new Intent(Intent.ACTION_VOICE_COMMAND).setPackage(pkg));
            Intent launch = activity.getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch != null) tries.add(launch);
        }
        tries.add(new Intent(Intent.ACTION_ASSIST));
        tries.add(new Intent(Intent.ACTION_VOICE_COMMAND));
        tries.add(new Intent(Intent.ACTION_MAIN).setPackage("com.google.android.apps.bard"));
        for (Intent i : tries) {
            try {
                activity.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return true;
            } catch (ActivityNotFoundException | SecurityException ignored) {
            }
        }
        return false;
    }

    /** Whether the phone's hotspot is on (Android has no public check, so: the hidden call, then the interfaces). */
    private boolean hotspotOn() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) activity.getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
            Object r = wm.getClass().getMethod("isWifiApEnabled").invoke(wm);
            if (r instanceof Boolean) return (Boolean) r;
        } catch (Exception ignored) {
        }
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                String n = ni.getName();
                if (!ni.isUp() || !(n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") || n.equals("wlan1"))) continue;
                for (java.net.InetAddress addr : java.util.Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof java.net.Inet4Address) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** Opens the hotspot page of Settings (its address differs between phone makers), else the network page. */
    private boolean openHotspotSettings() {
        Intent[] tries = {
                new Intent("android.settings.TETHER_SETTINGS"),
                new Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
                new Intent().setClassName("com.android.settings", "com.android.settings.Settings$TetherSettingsActivity"),
                new Intent().setClassName("com.android.settings", "com.android.settings.Settings$WifiTetherSettingsActivity"),
                new Intent(Settings.ACTION_WIRELESS_SETTINGS),
        };
        for (Intent i : tries) {
            try {
                activity.startActivity(i);
                return true;
            } catch (ActivityNotFoundException | SecurityException ignored) {
            }
        }
        return false;
    }

    private void openCastSettings() {
        try {
            activity.startActivity(new Intent(Settings.ACTION_CAST_SETTINGS));
        } catch (ActivityNotFoundException e) {
            activity.startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
        }
    }

    /** Sends the full list of screens found so far. Safe to call from any thread. */
    void devicesChanged() {
        main.post(() -> {
            try {
                JSONArray list = new JSONArray();
                for (JSONObject d : cast.devices()) list.put(d);
                for (JSONObject d : dlna.devices()) list.put(d);
                send(new JSONObject().put("event", "devices").put("scanning", scanning).put("devices", list));
            } catch (JSONException ignored) {
            }
        });
    }

    void status(String device, String state, double position, double duration) {
        if ("ended".equals(state) && device != null && device.equals(active)) main.post(() -> endKeepAwake(false));
        // The car stopped playing the mirror (its receiver closed or was switched away): stop capturing too.
        if ("ended".equals(state) && MirrorService.isRunning() && device != null && device.equals(mirrorDevice)) {
            main.post(() -> MirrorService.stop(activity));
        }
        if (catchUpMinutes == -1 && "playing".equals(state) && MirrorService.isRunning() && device != null && device.equals(mirrorDevice)) {
            main.post(() -> checkLag(position));
        }
        try {
            send(new JSONObject().put("event", "status").put("deviceId", device).put("state", state)
                    .put("position", position).put("duration", duration));
        } catch (JSONException ignored) {
        }
    }

    void session(String device, String state, String error) {
        if ("ended".equals(state) && device != null && device.equals(active)) {
            active = null;
            main.post(() -> endKeepAwake(true));
        }
        if ("ended".equals(state) && MirrorService.isRunning() && device != null && device.equals(mirrorDevice)) {
            main.post(() -> MirrorService.stop(activity));
        }
        try {
            JSONObject o = new JSONObject().put("event", "session").put("deviceId", device).put("state", state);
            if (error != null) o.put("error", error);
            send(o);
        } catch (JSONException ignored) {
        }
    }

    /**
     * GET for the page (IPTV provider APIs and playlists, which don't allow cross-site requests from a web page).
     * Text only, at most 40 MB; redirects between http and https are followed.
     */
    private void fetch(int id, String url) {
        if (!url.matches("(?i)^https?://.+")) {
            reply(id, false, "Only web addresses can be opened.");
            return;
        }
        net.execute(() -> {
            try {
                String target = url;
                for (int hop = 0; hop < 6; hop++) {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(target).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(30000);
                    c.setInstanceFollowRedirects(false);
                    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) StreamBeam");
                    int code = c.getResponseCode();
                    String loc = c.getHeaderField("Location");
                    if (code >= 300 && code < 400 && loc != null) {
                        target = new java.net.URL(new java.net.URL(target), loc).toString();
                        c.disconnect();
                        continue;
                    }
                    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
                    if (in != null) {
                        try (InputStream s = in) {
                            byte[] b = new byte[64 * 1024];
                            int n;
                            while ((n = s.read(b)) > 0) {
                                body.write(b, 0, n);
                                if (body.size() > 40 << 20) throw new IOException("The list is too large.");
                            }
                        }
                    }
                    c.disconnect();
                    send(new JSONObject().put("id", id).put("ok", true).put("result",
                            new JSONObject().put("status", code).put("text", new String(body.toByteArray(), java.nio.charset.StandardCharsets.UTF_8))));
                    return;
                }
                reply(id, false, "Too many redirects.");
            } catch (Exception e) {
                reply(id, false, "Couldn’t reach the server. Check the address and your connection.");
            }
        });
    }

    private void reply(int id, boolean ok, String error) {
        try {
            JSONObject o = new JSONObject().put("id", id).put("ok", ok);
            if (!ok) o.put("error", error != null ? error : "Something went wrong.");
            send(o);
        } catch (JSONException ignored) {
        }
    }

    /** Posts a message to the page. The reply proxy must be used on the main thread. */
    private void send(JSONObject message) {
        String text = message.toString();
        main.post(() -> {
            if (reply != null) reply.postMessage(text);
        });
    }

    void release() {
        PlaybackService.onStop = null;
        PlaybackService.stop(activity);
        stopMirror();
        main.removeCallbacksAndMessages(null);
        files.release();
        work.shutdownNow();
        net.shutdownNow();
        cast.release();
        dlna.release();
    }

    /** A video to play on a screen. */
    static final class Media {
        final String url, title, mime;
        final double start;
        final boolean live;

        Media(String url, String title, String mime, double start, boolean live) {
            this.url = url;
            this.title = title;
            this.mime = mime;
            this.start = start;
            this.live = live;
        }

        Media withUrl(String newUrl) {
            return new Media(newUrl, title, mime, start, live);
        }
    }
}
