package com.ahmed.flow;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.Rational;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.ui.PlayerView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Native ExoPlayer screen. Ahmed v1.13: WebView could not play the
 * extracted YouTube HLS master on his phone (poster only, then error),
 * so playback moved out of the WebView entirely. Candidates arrive as a
 * JSON queue; on a player error the next candidate is tried, same
 * fallthrough contract as the old JS player. Each candidate carries the
 * User-Agent/headers of the client that extracted it, because
 * googlevideo URLs are bound to that identity.
 */
public class PlayerActivity extends Activity {
    private ExoPlayer player;
    private PlayerView view;
    private JSONArray queue;
    private int index = 0;
    private float speed = 1f;
    private boolean loop = false;
    private Button speedBtn, loopBtn;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String title = getIntent().getStringExtra("title");
        speed = getIntent().getFloatExtra("speed", 1f);
        try { queue = new JSONArray(getIntent().getStringExtra("queue")); }
        catch (Exception e) { queue = new JSONArray(); }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#071633"));

        TextView head = new TextView(this);
        head.setText(title == null || title.isEmpty() ? "نزّلها ▶️" : title);
        head.setTextColor(Color.parseColor("#f5d67b"));
        head.setTextSize(16);
        head.setGravity(Gravity.CENTER);
        head.setPadding(24, 36, 24, 12);
        head.setMaxLines(2);
        root.addView(head, new LinearLayout.LayoutParams(-1, -2));

        view = new PlayerView(this);
        view.setShowNextButton(false);
        view.setShowPreviousButton(false);
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(12, 12, 12, 28);
        speedBtn = barButton("السرعة ×" + trim(speed), v -> cycleSpeed());
        loopBtn = barButton("🔁 تكرار: لا", v -> {
            loop = !loop;
            if (player != null) player.setRepeatMode(loop ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
            loopBtn.setText(loop ? "🔁 تكرار: نعم" : "🔁 تكرار: لا");
        });
        bar.addView(speedBtn);
        bar.addView(barButton("⏪ 10", v -> { if (player != null) player.seekTo(Math.max(0, player.getCurrentPosition() - 10000)); }));
        bar.addView(barButton("10 ⏩", v -> { if (player != null) player.seekTo(player.getCurrentPosition() + 10000); }));
        bar.addView(loopBtn);
        if (Build.VERSION.SDK_INT >= 26)
            bar.addView(barButton("🖼 PiP", v -> {
                try {
                    enterPictureInPictureMode(new PictureInPictureParams.Builder()
                            .setAspectRatio(new Rational(16, 9)).build());
                } catch (Exception ignored) {}
            }));
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);

        player = new ExoPlayer.Builder(this).build();
        view.setPlayer(player);
        player.setPlaybackSpeed(speed);
        player.addListener(new Player.Listener() {
            @Override public void onPlayerError(PlaybackException error) {
                index++;
                if (index < queue.length()) playCurrent();
                else Toast.makeText(PlayerActivity.this,
                        "❌ ما اشتغل التشغيل من هذا الرابط — جرّب تنزيله من قسم التحميل",
                        Toast.LENGTH_LONG).show();
            }
        });
        if (queue.length() == 0) { finish(); return; }
        playCurrent();
    }

    private Button barButton(String text, android.view.View.OnClickListener click) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setTextColor(Color.parseColor("#f5d67b"));
        btn.setBackgroundColor(Color.parseColor("#12295e"));
        btn.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(6, 0, 6, 0);
        btn.setLayoutParams(lp);
        return btn;
    }

    private static String trim(float s) {
        return s == Math.floor(s) ? String.valueOf((int) s) : String.valueOf(s);
    }

    private void cycleSpeed() {
        float[] speeds = {0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f};
        int i = 0;
        for (int k = 0; k < speeds.length; k++) if (speeds[k] == speed) i = k;
        speed = speeds[(i + 1) % speeds.length];
        if (player != null) player.setPlaybackSpeed(speed);
        speedBtn.setText("السرعة ×" + trim(speed));
    }

    private void playCurrent() {
        try {
            JSONObject cand = queue.getJSONObject(index);
            String url = cand.getString("url");
            boolean hls = cand.optBoolean("hls", url.contains(".m3u8"));
            DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(20000)
                    .setReadTimeoutMs(30000);
            String ua = cand.optString("ua", "");
            if (!ua.isEmpty()) http.setUserAgent(ua);
            JSONObject headers = cand.optJSONObject("headers");
            if (headers != null) {
                Map<String, String> map = new HashMap<>();
                Iterator<String> keys = headers.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    if (k.equalsIgnoreCase("User-Agent")) http.setUserAgent(headers.optString(k));
                    else map.put(k, headers.optString(k));
                }
                if (!map.isEmpty()) http.setDefaultRequestProperties(map);
            }
            MediaItem item = new MediaItem.Builder()
                    .setUri(url)
                    .setMimeType(hls ? MimeTypes.APPLICATION_M3U8 : null)
                    .build();
            MediaSource source = hls
                    ? new HlsMediaSource.Factory(http).createMediaSource(item)
                    : new ProgressiveMediaSource.Factory(http).createMediaSource(item);
            player.setMediaSource(source);
            player.setRepeatMode(loop ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
            player.setPlaybackSpeed(speed);
            player.prepare();
            player.play();
        } catch (Exception e) {
            index++;
            if (index < queue.length()) playCurrent();
        }
    }

    @Override protected void onStop() {
        super.onStop();
        if (player != null && !isInPictureInPictureMode()) player.pause();
    }

    @Override protected void onDestroy() {
        if (player != null) { player.release(); player = null; }
        super.onDestroy();
    }
}
