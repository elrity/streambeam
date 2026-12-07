package app.streambeam.caster;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * Keeps screen capture running (Android requires a foreground service with a visible notification)
 * and owns the encoder and the live stream for one mirroring session.
 */
public class MirrorService extends Service {
    /** What the bridge hears about the session. Called on the main thread. */
    interface Listener {
        void onLive(String localUrl);

        void onStopped(String error);
    }

    static final String EXTRA_CODE = "code", EXTRA_DATA = "data", EXTRA_SOUND = "sound", EXTRA_MUTE = "mute", ACTION_STOP = "app.streambeam.caster.STOP_MIRROR";
    private static final String CHANNEL = "mirror";

    static LocalServer server;
    static Listener listener;
    private static MirrorService running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private ScreenEncoder encoder;
    private AudioCapture audio;
    private Thread watchdog;
    private LiveStream stream;
    private String url;
    private volatile boolean stopping;
    private AudioManager sound;
    private volatile boolean muted;
    private long mutedAt;

    static boolean isRunning() {
        return running != null;
    }

    /** When the screen being mirrored to got its first picture (0 if not yet). */
    static long playingSince() {
        MirrorService m = running;
        return m != null && m.stream != null ? m.stream.playingSince() : 0;
    }

    static void stop(Context context) {
        if (running != null) running.finish(null);
    }

    /*
     * The phone's volume as it was before mirroring is also kept on disk, so it comes back even if Android
     * closed the app while mirroring (the service never got to finish). Called when the app starts.
     */
    private static final String SOUND_PREFS = "mirror_sound";

    static void restoreVolume(Context context) {
        if (running != null) return;
        android.content.SharedPreferences p = context.getSharedPreferences(SOUND_PREFS, MODE_PRIVATE);
        int step = p.getInt("step", 0);
        if (step == 0) return;
        try {
            AudioManager am = (AudioManager) context.getSystemService(AUDIO_SERVICE);
            int saved = p.getInt("saved", -1);
            if (step == 2 && saved >= 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0);
            else am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
        } catch (RuntimeException ignored) {
        }
        p.edit().clear().apply();
    }

    private void rememberVolume() {
        getSharedPreferences(SOUND_PREFS, MODE_PRIVATE).edit().putInt("step", muted ? muteStep : 0).putInt("saved", savedVolume).apply();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            finish(null);
            return START_NOT_STICKY;
        }
        startForegroundNotice(intent.getBooleanExtra(EXTRA_SOUND, false));
        running = this;
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            @SuppressWarnings("deprecation")
            Intent data = intent.getParcelableExtra(EXTRA_DATA);
            projection = mpm.getMediaProjection(intent.getIntExtra(EXTRA_CODE, 0), data);
            if (projection == null) throw new IllegalStateException("Screen sharing wasn’t allowed.");
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    finish(null);
                }
            }, main);
            stream = new LiveStream(() -> {
                ScreenEncoder e = encoder;
                if (e != null) e.requestKeyFrame();
            });
            stream.padTo(5_000_000); // steady 5 Mbit/s: picture and sound, topped up with filler
            TsMuxer mux = new TsMuxer();
            if (intent.getBooleanExtra(EXTRA_SOUND, false) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                AudioCapture a = new AudioCapture(mux, stream);
                if (a.prepare(projection)) {
                    audio = a;
                    mux.enableAudio(AudioCapture.RATE, AudioCapture.CHANNELS);
                }
            }
            encoder = new ScreenEncoder(projection, getResources().getDisplayMetrics().densityDpi, stream, mux);
            encoder.start();
            if (audio != null) {
                audio.start();
                if (intent.getBooleanExtra(EXTRA_MUTE, true)) mutePhone();
            }
            startWatchdog();
            url = server.addLive(stream, "phone-screen.ts", "video/mp2t");
            if (listener != null) listener.onLive(url);
        } catch (Exception e) {
            finish(e.getMessage() != null ? e.getMessage() : "Couldn’t start screen sharing.");
        }
        return START_NOT_STICKY;
    }

    /**
     * Stops mirroring by itself when the screen goes away: no screen connected for 12 s after one was
     * (the car turned off, its receiver closed, or Wi-Fi dropped), or none connected within 45 s.
     */
    private void startWatchdog() {
        watchdog = new Thread(() -> {
            long started = System.currentTimeMillis(), emptySince = 0;
            boolean hadScreen = false;
            while (!stopping) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                long now = System.currentTimeMillis();
                checkMute(now);
                if (stream.clients() > 0) {
                    hadScreen = true;
                    emptySince = 0;
                } else if (hadScreen) {
                    if (emptySince == 0) emptySince = now;
                    else if (now - emptySince > 12_000) {
                        main.post(() -> finish("The car screen disconnected, so mirroring stopped."));
                        return;
                    }
                } else if (now - started > 45_000) {
                    main.post(() -> finish("The car screen didn’t start the video."));
                    return;
                }
            }
        }, "StreamBeam watchdog");
        watchdog.start();
    }

    /*
     * The captured sound goes to the car inside the video, and Android also keeps playing it on the phone
     * (speaker or Bluetooth), which would be heard twice and out of step. Muting the phone's media volume
     * silences only the phone on most phones: playback capture records at full volume. On some newer phones
     * a mute silences the capture too. That is checked once, at the start: if media plays for 4 s and only
     * silence is captured, the phone is turned down to its lowest step instead (the capture isn't affected by
     * the volume level); if even that leaves the car silent, the phone's volume goes back to how it was.
     * Once sound has reached the car, the check stops, so a quiet scene never turns the phone's sound back on.
     */
    private void mutePhone() {
        try {
            sound = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (sound.isStreamMute(AudioManager.STREAM_MUSIC)) return; // already muted by the user: leave it alone
            sound.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
            muteStep = 1;
            muted = true;
            mutedAt = System.currentTimeMillis();
            rememberVolume();
        } catch (RuntimeException ignored) {
        }
    }

    private int savedVolume = -1; // the phone's media volume before it was turned down (lowest-step mode)
    private int muteStep; // 1 muted, 2 turned down to the lowest step
    private volatile boolean muteChecked; // sound reached the car while the phone was quiet: nothing more to check
    private long silentSince;

    private void unmutePhone() {
        if (!muted) return;
        muted = false;
        try {
            if (muteStep == 2 && savedVolume >= 0) sound.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0);
            else sound.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
        } catch (RuntimeException ignored) {
        }
        savedVolume = -1;
        rememberVolume();
    }

    /** Muting silenced the capture too: unmute, then keep the phone at its lowest volume step instead. */
    private void lowestStepInstead() {
        if (!muted || muteStep != 1) return;
        try {
            sound.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            savedVolume = sound.getStreamVolume(AudioManager.STREAM_MUSIC);
            int low = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? Math.max(1, sound.getStreamMinVolume(AudioManager.STREAM_MUSIC)) : 1;
            sound.setStreamVolume(AudioManager.STREAM_MUSIC, Math.min(low, Math.max(1, savedVolume)), 0);
            muteStep = 2;
            mutedAt = System.currentTimeMillis();
            silentSince = 0;
            rememberVolume();
        } catch (RuntimeException e) {
            unmutePhone();
        }
    }

    private void checkMute(long now) {
        AudioCapture a = audio;
        if (!muted || muteChecked || a == null) return;
        if (a.lastSound() > mutedAt) { // the car gets sound while the phone is quiet: done
            muteChecked = true;
            return;
        }
        if (!sound.isMusicActive()) {
            silentSince = 0;
            return;
        }
        if (silentSince == 0) silentSince = now;
        else if (now - silentSince >= 4000) {
            silentSince = 0;
            main.post(muteStep == 1 ? this::lowestStepInstead : this::unmutePhone);
        }
    }

    private void startForegroundNotice(boolean sound) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Screen mirroring", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, MirrorService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent open = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = b.setSmallIcon(R.drawable.ic_stat_mirror)
                .setContentTitle("Mirroring your screen")
                .setContentText("StreamBeam is sending your screen to the car screen.")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && sound
                && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            // Without the microphone type, Android hands the sound capture only silence as soon as another app is
            // in front (Maps, YouTube…), so the car would get no sound while the phone is muted.
            try {
                startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                return;
            } catch (RuntimeException notAllowed) {
                // fall back to screen only
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(7, n);
    }

    private void finish(String error) {
        if (stopping) return;
        stopping = true;
        if (watchdog != null) watchdog.interrupt();
        if (stream != null) stream.close();
        if (audio != null) audio.stop();
        unmutePhone();
        if (encoder != null) encoder.stop();
        if (url != null && server != null) server.remove(url);
        if (projection != null) {
            try {
                projection.stop();
            } catch (Exception ignored) {
            }
        }
        running = null;
        if (listener != null) listener.onStopped(error);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        finish(null);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
