package com.ahmed.flow;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

// Background update check every ~6 hours, even with the app closed.
// Notifies once per new version.
public class UpdateReceiver extends BroadcastReceiver {
    static void schedule(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        Intent i = new Intent(c, UpdateReceiver.class);
        PendingIntent pi = PendingIntent.getBroadcast(c, 9001, i,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        long at = System.currentTimeMillis() + 6L * 3600 * 1000;
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            else am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } catch (Exception e) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi); }
    }
    @Override public void onReceive(Context c, Intent intent) {
        schedule(c);
        final Context ctx = c.getApplicationContext();
        new Thread(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(
                    "https://flow.sejilli.workers.dev/version.json").openConnection();
                conn.setConnectTimeout(15000); conn.setReadTimeout(15000);
                BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                StringBuilder sb = new StringBuilder(); String line;
                while ((line = r.readLine()) != null) sb.append(line);
                String version = new JSONObject(sb.toString()).optString("version", "");
                String current = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
                android.content.SharedPreferences prefs = ctx.getSharedPreferences("upd", Context.MODE_PRIVATE);
                if (!version.isEmpty() && cmp(version, current) > 0
                        && !version.equals(prefs.getString("notified", ""))) {
                    prefs.edit().putString("notified", version).apply();
                    MainActivity.showNotif(ctx, 9002, "⬆️ تحديث نزّلها v" + version,
                        "أكو إصدار جديد، افتح التطبيق وحدّث من داخله.");
                }
            } catch (Exception ignored) {}
        }).start();
    }
    private int cmp(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int xi = i < x.length ? Integer.parseInt(x[i]) : 0;
            int yi = i < y.length ? Integer.parseInt(y[i]) : 0;
            if (xi != yi) return xi - yi;
        }
        return 0;
    }
}
