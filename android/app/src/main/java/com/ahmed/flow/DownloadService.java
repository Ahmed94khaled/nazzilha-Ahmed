package com.ahmed.flow;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

// Foreground download service (architecture lesson from SnapTube's
// DownloadService, reimplemented from scratch): keeps the process alive
// with a progress notification + partial wake lock while a download runs,
// so closing the app screen does not kill the transfer. The download
// engine itself stays in MainActivity.Bridge; this service only hosts
// the foreground state and forwards pause/cancel taps from the shade.
public class DownloadService extends Service {
    static final String ACTION_START = "com.ahmed.flow.DL_START";
    static final String ACTION_UPDATE = "com.ahmed.flow.DL_UPDATE";
    static final String ACTION_PAUSE = "com.ahmed.flow.DL_PAUSE";
    static final String ACTION_CANCEL = "com.ahmed.flow.DL_CANCEL";
    private static final int NOTIF_ID = 4242;
    private PowerManager.WakeLock wake;
    private String title = "نزّلها";
    private int pct = 0;
    private String msg = "جاي يتحمّل...";

    static void start(Context c, String name) {
        Intent i = new Intent(c, DownloadService.class).setAction(ACTION_START);
        i.putExtra("name", name == null ? "" : name);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception ignored) {}
    }

    static void update(Context c, int pct, String msg) {
        Intent i = new Intent(c, DownloadService.class).setAction(ACTION_UPDATE);
        i.putExtra("pct", pct);
        i.putExtra("msg", msg == null ? "" : msg);
        try { c.startService(i); } catch (Exception ignored) {}
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, DownloadService.class)); } catch (Exception ignored) {}
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_PAUSE.equals(a)) {
            if (MainActivity.activeBridge != null) MainActivity.activeBridge.pauseDownload();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_CANCEL.equals(a)) {
            if (MainActivity.activeBridge != null) MainActivity.activeBridge.cancelDownload();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null) {
            String n = intent.getStringExtra("name");
            if (n != null && !n.isEmpty()) title = n;
            if (intent.hasExtra("pct")) pct = Math.max(0, Math.min(100, intent.getIntExtra("pct", 0)));
            String m = intent.getStringExtra("msg");
            if (m != null && !m.isEmpty()) msg = m;
        }
        acquireWake();
        Notification notif = build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, notif);
        }
        return START_STICKY;
    }

    private Notification build() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(
                "downloads", "تحميلات نزّلها", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent open = PendingIntent.getActivity(this, 1,
            new Intent(this, MainActivity.class),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pause = PendingIntent.getService(this, 2,
            new Intent(this, DownloadService.class).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent cancel = PendingIntent.getService(this, 3,
            new Intent(this, DownloadService.class).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, "downloads")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("⬇️ " + title)
            .setContentText(pct + "% — " + msg)
            .setProgress(100, pct, pct <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_media_pause, "إيقاف مؤقت", pause)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إلغاء", cancel);
        return b.build();
    }

    private void acquireWake() {
        try {
            if (wake == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nazilha:download");
                wake.setReferenceCounted(false);
            }
            if (!wake.isHeld()) wake.acquire(6 * 60 * 60 * 1000L);
        } catch (Exception ignored) {}
    }

    @Override public void onDestroy() {
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
