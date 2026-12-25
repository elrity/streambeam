package app.streambeam.caster;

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

/**
 * Keeps the phone working while it plays to a TV with the screen locked. Without it Android puts the phone to
 * sleep: it stops serving what it relays to the TV (converted live channels, links sent through the phone, the
 * phone's own videos) and stops answering the TV, which then reads as disconnected. A media-playback foreground
 * service with a "Playing on the TV" notification (Stop button) holds the processor and Wi-Fi awake meanwhile.
 */
public class PlaybackService extends Service {
    static final String EXTRA_TITLE = "title", EXTRA_HEADING = "heading", ACTION_STOP = "app.streambeam.caster.STOP_CASTING";
    private static final String CHANNEL = "casting";
    static volatile boolean running;
    /** Set by the bridge: the notification's Stop button stops the TV too. */
    static volatile Runnable onStop;

    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifiLock;

    static void start(Context context, String title) {
        start(context, "Playing on the TV", title);
    }

    /** Also while connected to a TV with nothing playing ("Connected to the TV"), so the TV doesn't drop. */
    static void start(Context context, String heading, String title) {
        Intent i = new Intent(context, PlaybackService.class).putExtra(EXTRA_TITLE, title).putExtra(EXTRA_HEADING, heading);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i);
            else context.startService(i);
        } catch (RuntimeException notAllowedNow) {
            // Android doesn't allow starting it from the background (e.g. next episode while locked): the one
            // already running keeps going, so there is nothing to do.
        }
    }

    static void stop(Context context) {
        if (running) context.stopService(new Intent(context, PlaybackService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            Runnable r = onStop;
            if (r != null) r.run();
            stopSelf();
            return START_NOT_STICKY;
        }
        String title = intent != null ? intent.getStringExtra(EXTRA_TITLE) : null;
        String heading = intent != null ? intent.getStringExtra(EXTRA_HEADING) : null;
        notice(heading != null ? heading : "Playing on the TV", title != null && !title.isEmpty() ? title : "Video");
        running = true;
        if (wake == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StreamBeam:casting");
            wake.setReferenceCounted(false);
        }
        if (!wake.isHeld()) wake.acquire(6 * 60 * 60 * 1000L); // never longer than 6 hours
        if (wifiLock == null) {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null) {
                @SuppressWarnings("deprecation")
                WifiManager.WifiLock l = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "StreamBeam:casting");
                wifiLock = l;
                wifiLock.setReferenceCounted(false);
            }
        }
        if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        return START_NOT_STICKY;
    }

    private void notice(String heading, String title) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Playing on a TV", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent stop = PendingIntent.getService(this, 3, new Intent(this, PlaybackService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent open = PendingIntent.getActivity(this, 4, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = b.setSmallIcon(R.drawable.ic_stat_cast)
                .setContentTitle(heading)
                .setContentText(title)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(8, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(8, n);
    }

    @Override
    public void onDestroy() {
        running = false;
        if (wake != null && wake.isHeld()) wake.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
