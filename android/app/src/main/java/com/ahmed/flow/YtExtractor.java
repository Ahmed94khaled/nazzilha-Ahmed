package com.ahmed.flow;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native on-device YouTube extractor, SnapTube-style architecture:
 * a persistent visitor session (visitorData) + an InnerTube client ladder
 * + real byte probes before any format is offered.
 *
 * Root cause of the v1.3-v1.9 failures (verified 2026-12-25 on Ahmed's
 * video Y8O_y_bCZBQ): without visitorData the VISIONOS client answers
 * LOGIN_REQUIRED with no formats and no HLS manifest, so the app fell
 * back to IOS/ANDROID direct URLs, which are SABR/PO-token capped at
 * ~400KB (403 beyond, renewal does not move past the cap offset).
 * With visitorData, VISIONOS returns OK + hlsManifestUrl, its direct
 * URLs answer 206 at 1MB/5MB/20MB, and HLS segments download fully.
 */
public class YtExtractor {
    private static final String KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8";
    private final Context ctx;

    public YtExtractor(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    static class Client {
        String name, ver, ua; int id; JSONObject extra;
        Client(String n, String v, int i, String ua, String extraJson) {
            name = n; ver = v; id = i; this.ua = ua;
            try { extra = new JSONObject(extraJson); } catch (Exception e) { extra = new JSONObject(); }
        }
    }

    // Ladder mirrors current yt-dlp defaults (visionos first, no PO token
    // policy) with the clients SnapTube/NewPipe rotate through as fallback.
    private static final Client[] CLIENTS = {
        new Client("VISIONOS", "1.02", 101,
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            "{\"deviceMake\":\"Apple\",\"deviceModel\":\"RealityDevice17,1\",\"osName\":\"visionOS\",\"osVersion\":\"26.5.23O471\"}"),
        new Client("IOS", "20.03.02", 5,
            "com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)",
            "{\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone16,2\",\"osName\":\"iOS\",\"osVersion\":\"18.2.1.22C161\"}"),
        new Client("ANDROID_VR", "1.65.10", 28,
            "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            "{\"deviceMake\":\"Oculus\",\"deviceModel\":\"Quest 3\",\"osName\":\"Android\",\"osVersion\":\"12L\",\"androidSdkVersion\":32}"),
        new Client("WEB", "2.20260708.00.00", 1,
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)",
            "{}"),
        new Client("TVHTML5", "5.20260707", 7,
            "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebkit/538.1 (KHTML, like Gecko) SamsungBrowser/1.1 TV Safari/538.1",
            "{\"deviceMake\":\"Samsung\",\"deviceModel\":\"UKS9800\"}"),
        new Client("MWEB", "2.20260708.05.00", 2,
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36",
            "{}"),
        new Client("ANDROID", "20.03.38", 3,
            "com.google.android.youtube/20.03.38 (Linux; U; Android 14) gzip",
            "{\"osName\":\"Android\",\"osVersion\":\"14\",\"androidSdkVersion\":34}"),
    };

    private SharedPreferences prefs() { return ctx.getSharedPreferences("yt", Context.MODE_PRIVATE); }
    private String visitorData() { return prefs().getString("visitorData", ""); }
    private void saveVisitorData(String vd) {
        if (vd != null && !vd.isEmpty() && !vd.equals(visitorData()))
            prefs().edit().putString("visitorData", vd).apply();
    }

    private HttpURLConnection open(String url, String ua) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000); c.setReadTimeout(30000);
        if (ua != null) c.setRequestProperty("User-Agent", ua);
        return c;
    }
    private String readAll(HttpURLConnection c) throws Exception {
        int st = c.getResponseCode();
        InputStream in = st >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
            char[] buf = new char[16384]; int n, total = 0;
            while ((n = r.read(buf)) > 0 && total < 8000000) { sb.append(buf, 0, n); total += n; }
        }
        return sb.toString();
    }

    /** One InnerTube player call. Captures visitorData from every response. */
    private JSONObject player(Client c, String videoId) throws Exception {
        JSONObject client = new JSONObject();
        client.put("clientName", c.name); client.put("clientVersion", c.ver);
        client.put("hl", "ar"); client.put("gl", "IQ"); client.put("userAgent", c.ua);
        java.util.Iterator<String> it = c.extra.keys();
        while (it.hasNext()) { String k = it.next(); client.put(k, c.extra.opt(k)); }
        String vd = visitorData();
        if (!vd.isEmpty()) client.put("visitorData", vd);
        JSONObject body = new JSONObject();
        body.put("context", new JSONObject().put("client", client));
        body.put("videoId", videoId);
        body.put("playbackContext", new JSONObject().put("contentPlaybackContext",
            new JSONObject().put("html5Preference", "HTML5_PREF_WANTS")));
        body.put("contentCheckOk", true); body.put("racyCheckOk", true);

        HttpURLConnection conn = open(
            "https://www.youtube.com/youtubei/v1/player?key=" + KEY + "&prettyPrint=false", c.ua);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Origin", "https://www.youtube.com");
        conn.setRequestProperty("X-YouTube-Client-Name", String.valueOf(c.id));
        conn.setRequestProperty("X-YouTube-Client-Version", c.ver);
        conn.setDoOutput(true);
        try (OutputStream out = conn.getOutputStream()) { out.write(body.toString().getBytes("UTF-8")); }
        String text = readAll(conn);
        JSONObject d = new JSONObject(text);
        JSONObject rc = d.optJSONObject("responseContext");
        if (rc != null) saveVisitorData(rc.optString("visitorData", ""));
        return d;
    }

    private JSONObject parse(JSONObject d, String ua, String clientName) throws Exception {
        JSONObject ps = d.optJSONObject("playabilityStatus");
        JSONObject vd = d.optJSONObject("videoDetails");
        JSONObject sd = d.optJSONObject("streamingData");
        List<JSONObject> formats = new ArrayList<>();
        if (sd != null) {
            addFormats(formats, sd.optJSONArray("formats"), "muxed", ua, clientName);
            JSONArray ad = sd.optJSONArray("adaptiveFormats");
            if (ad != null) for (int i = 0; i < ad.length(); i++) {
                JSONObject f = ad.optJSONObject(i); if (f == null) continue;
                String mime = f.optString("mimeType", "");
                addOne(formats, f, mime.startsWith("audio") ? "audio" : "video", ua, clientName);
            }
        }
        attachAudio(formats);
        // Muxed (video+audio in one file) first at each height, then
        // video-only (merged with audio on download), audio-only last.
        formats.sort(Comparator.<JSONObject>comparingInt(
                f -> "audio".equals(f.optString("kind")) ? 1 : 0)
            .thenComparingInt(f -> -f.optInt("height"))
            .thenComparingInt(f -> "muxed".equals(f.optString("kind")) ? 0 : 1)
            .thenComparingInt(f -> -f.optInt("bitrate")));
        JSONArray arr = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (JSONObject f : formats) {
            String k = f.optString("quality") + "|" + f.optString("kind") + "|" + f.optString("ext");
            if (seen.add(k)) arr.put(f);
        }
        JSONObject out = new JSONObject();
        out.put("hls", sd == null ? "" : sd.optString("hlsManifestUrl", ""));
        out.put("hlsUa", ua);
        out.put("title", vd == null ? "YouTube video" : vd.optString("title", "YouTube video"));
        out.put("author", vd == null ? "" : vd.optString("author", ""));
        out.put("duration", vd == null ? 0 : parseLong(vd.optString("lengthSeconds", "0")));
        String thumb = "";
        if (vd != null) {
            JSONObject th = vd.optJSONObject("thumbnail");
            JSONArray ts = th == null ? null : th.optJSONArray("thumbnails");
            if (ts != null && ts.length() > 0) thumb = ts.optJSONObject(ts.length() - 1).optString("url", "");
        }
        out.put("thumb", thumb);
        out.put("formats", arr);
        out.put("reason", ps == null ? "" : ps.optString("reason", ps.optString("status", "")));
        out.put("status", ps == null ? "" : ps.optString("status", ""));
        out.put("client", clientName);
        return out;
    }
    private long parseLong(String s) { try { return Long.parseLong(s); } catch (Exception e) { return 0; } }
    private void addFormats(List<JSONObject> list, JSONArray a, String kind, String ua, String cn) throws Exception {
        if (a == null) return;
        for (int i = 0; i < a.length(); i++) {
            JSONObject f = a.optJSONObject(i); if (f != null) addOne(list, f, kind, ua, cn);
        }
    }
    private void addOne(List<JSONObject> list, JSONObject f, String kind, String ua, String cn) throws Exception {
        String url = f.optString("url", "");
        if (url.isEmpty()) return; // signatureCipher-only formats need deciphering; skip honestly
        String mime = f.optString("mimeType", "");
        String ext = mime.contains("mp4") ? ("audio".equals(kind) ? "m4a" : "mp4") : "webm";
        JSONObject o = new JSONObject();
        o.put("url", url); o.put("itag", f.optInt("itag", 0)); o.put("kind", kind); o.put("ext", ext);
        int br = f.optInt("bitrate", 0);
        o.put("quality", !f.optString("qualityLabel", "").isEmpty()
            ? f.optString("qualityLabel") : (br > 0 ? Math.round(br / 1000f) + " kbps" : ""));
        o.put("fps", f.optInt("fps", 0));
        o.put("size", parseLong(f.optString("contentLength", "0")));
        o.put("mime", mime.split(";")[0]);
        o.put("height", f.optInt("height", 0)); o.put("width", f.optInt("width", 0));
        o.put("bitrate", br);
        o.put("client", cn);
        o.put("headers", new JSONObject().put("User-Agent", ua));
        list.add(o);
    }

    /**
     * Adaptive video formats carry no sound. Attach the best matching
     * audio stream to each so the download merges video+audio instead of
     * saving a silent file (Ahmed, v1.11).
     */
    private void attachAudio(List<JSONObject> formats) throws Exception {
        JSONObject bestM4a = null, bestWebm = null;
        for (JSONObject f : formats) {
            if (!"audio".equals(f.optString("kind"))) continue;
            if ("m4a".equals(f.optString("ext"))
                    && (bestM4a == null || f.optInt("bitrate") > bestM4a.optInt("bitrate"))) bestM4a = f;
            if ("webm".equals(f.optString("ext"))
                    && (bestWebm == null || f.optInt("bitrate") > bestWebm.optInt("bitrate"))) bestWebm = f;
        }
        for (JSONObject f : formats) {
            if (!"video".equals(f.optString("kind"))) continue;
            JSONObject a = "webm".equals(f.optString("ext"))
                ? (bestWebm != null ? bestWebm : bestM4a)
                : (bestM4a != null ? bestM4a : bestWebm);
            if (a == null) continue;
            f.put("audioUrl", a.optString("url"));
            f.put("audioHeaders", a.optJSONObject("headers"));
            f.put("audioSize", a.optLong("size"));
            f.put("audioItag", a.optInt("itag"));
            f.put("audioExt", a.optString("ext"));
        }
    }

    /** Direct URL must answer well past the ~400KB SABR cap. */
    private boolean probeDirect(JSONArray formats, String ua) {
        JSONObject best = null;
        for (int i = 0; i < formats.length(); i++) {
            JSONObject f = formats.optJSONObject(i);
            if (f != null && f.optLong("size") > 2097152) { best = f; break; }
        }
        if (best == null && formats.length() > 0) best = formats.optJSONObject(0);
        if (best == null || best.optLong("size") <= 524288) return best != null;
        long off = Math.min(5242880L, best.optLong("size") - 1);
        try {
            HttpURLConnection c = open(best.optString("url"), ua);
            c.setRequestProperty("Range", "bytes=" + off + "-" + off);
            int st = c.getResponseCode();
            try { InputStream in = c.getInputStream(); if (in != null) in.close(); } catch (Exception ignored) {}
            return st == 206 || st == 200;
        } catch (Exception e) { return false; }
    }

    /**
     * HLS variants are VIDEO-ONLY: the manifest carries separate audio
     * renditions (EXT-X-MEDIA TYPE=AUDIO, groups 233=HE-AAC / 234=AAC-LC)
     * and each variant names its group via AUDIO="...". Labelling them
     * "muxed" produced silent downloads (Ahmed, v1.11). Each variant now
     * carries the best audio rendition URL so the download merges
     * video+audio into one MP4. AVC variants are preferred per height
     * (TS segments, muxable with AAC); VP9 fMP4 variants are dropped when
     * an AVC variant exists at the same height.
     */
    private JSONArray hlsFormats(String manifestUrl, String ua) throws Exception {
        HttpURLConnection c = open(manifestUrl, ua);
        if (c.getResponseCode() >= 400) return new JSONArray();
        String text = readAll(c);
        String[] lines = text.split("\\r?\\n");
        Pattern bwP = Pattern.compile("BANDWIDTH=(\\d+)");
        Pattern resP = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
        Pattern uriP = Pattern.compile("URI=\"([^\"]+)\"");
        Pattern codecsP = Pattern.compile("CODECS=\"([^\"]+)\"");
        Pattern audioGrpP = Pattern.compile("AUDIO=\"([^\"]+)\"");
        Pattern groupP = Pattern.compile("GROUP-ID=\"([^\"]+)\"");
        Pattern clenP = Pattern.compile("clen%3D(\\d+)");
        // audio renditions: group -> [url, isDefault]
        java.util.Map<String, String[]> audioGroups = new java.util.LinkedHashMap<>();
        for (String raw : lines) {
            String l = raw.trim();
            if (l.startsWith("#EXT-X-MEDIA") && l.contains("TYPE=AUDIO")) {
                Matcher uri = uriP.matcher(l), grp = groupP.matcher(l);
                if (!uri.find()) continue;
                String g = grp.find() ? grp.group(1) : "";
                audioGroups.put(g, new String[]{abs(uri.group(1), manifestUrl),
                    l.contains("DEFAULT=YES") ? "1" : "0"});
            }
        }
        // variant rows first (need CODECS to know each audio group's codec)
        List<JSONObject> variants = new ArrayList<>();
        java.util.Map<String, String> groupCodec = new java.util.HashMap<>();
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (!l.startsWith("#EXT-X-STREAM-INF")) continue;
            String u = i + 1 < lines.length ? lines[i + 1].trim() : "";
            if (u.isEmpty() || u.startsWith("#")) continue;
            Matcher bw = bwP.matcher(l), res = resP.matcher(l);
            Matcher cod = codecsP.matcher(l), agrp = audioGrpP.matcher(l);
            String codecs = cod.find() ? cod.group(1) : "";
            String vcodec = codecs.split(",")[0].trim();
            String acodec = codecs.contains(",") ? codecs.split(",")[1].trim() : "";
            String grp = agrp.find() ? agrp.group(1) : "";
            if (!grp.isEmpty() && !acodec.isEmpty()) groupCodec.put(grp, acodec);
            int w = 0, h = 0;
            if (res.find()) { w = Integer.parseInt(res.group(1)); h = Integer.parseInt(res.group(2)); }
            JSONObject o = new JSONObject();
            o.put("url", abs(u, manifestUrl));
            o.put("width", w); o.put("height", h);
            o.put("bitrate", bw.find() ? Long.parseLong(bw.group(1)) : 0);
            o.put("vcodec", vcodec);
            o.put("audioGroup", grp);
            Matcher cl = clenP.matcher(u);
            o.put("size", cl.find() ? Long.parseLong(cl.group(1)) : 0);
            variants.add(o);
        }
        // best audio group: AAC-LC (mp4a.40.2) over HE-AAC, then DEFAULT
        String bestGroup = null;
        for (java.util.Map.Entry<String, String[]> e : audioGroups.entrySet()) {
            String codec = groupCodec.getOrDefault(e.getKey(), "");
            if (bestGroup == null
                    || ("mp4a.40.2".equals(codec)
                        && !"mp4a.40.2".equals(groupCodec.getOrDefault(bestGroup, "")))
                    || ("1".equals(e.getValue()[1]) && !"1".equals(audioGroups.get(bestGroup)[1])
                        && !"mp4a.40.2".equals(groupCodec.getOrDefault(bestGroup, ""))))
                bestGroup = e.getKey();
        }
        String audioUrl = bestGroup == null ? "" : audioGroups.get(bestGroup)[0];
        long audioSize = 0;
        if (!audioUrl.isEmpty()) {
            Matcher cl = clenP.matcher(audioUrl);
            if (cl.find()) audioSize = Long.parseLong(cl.group(1));
        }
        // one variant per height: AVC > AV1 > VP9, then bandwidth
        java.util.Map<Integer, JSONObject> byHeight = new java.util.TreeMap<>();
        for (JSONObject v : variants) {
            int h = v.optInt("height");
            JSONObject cur = byHeight.get(h);
            if (cur == null || codecRank(v.optString("vcodec")) < codecRank(cur.optString("vcodec"))
                    || (codecRank(v.optString("vcodec")) == codecRank(cur.optString("vcodec"))
                        && v.optLong("bitrate") > cur.optLong("bitrate")))
                byHeight.put(h, v);
        }
        List<JSONObject> list = new ArrayList<>();
        for (JSONObject v : byHeight.values()) {
            int h = v.optInt("height");
            boolean merge = !audioUrl.isEmpty();
            v.put("kind", merge ? "video" : "muxed");
            v.put("ext", merge ? "mp4" : "ts");
            v.put("quality", (h > 0 ? h + "p" : "HLS") + " \u2022 HLS");
            v.put("fps", 0);
            v.put("mime", merge ? "video/mp4" : "video/mp2t");
            v.put("hls", true);
            v.put("headers", new JSONObject().put("User-Agent", ua).put("X-Flow-HLS", "1"));
            if (merge) {
                v.put("audioUrl", audioUrl);
                v.put("audioHeaders", new JSONObject().put("User-Agent", ua).put("X-Flow-HLS", "1"));
                v.put("audioSize", audioSize);
                v.put("audioExt", "aac");
                if (v.optLong("size") > 0 && audioSize > 0)
                    v.put("size", v.optLong("size") + audioSize);
            }
            v.remove("audioGroup");
            list.add(v);
        }
        list.sort(Comparator.<JSONObject>comparingInt(f -> -f.optInt("height"))
            .thenComparingLong(f -> -f.optLong("bitrate")));
        if (!audioUrl.isEmpty()) {
            JSONObject a = new JSONObject();
            a.put("url", audioUrl); a.put("kind", "audio"); a.put("ext", "aac");
            a.put("quality", "HLS \u2022 \u0635\u0648\u062a \u0641\u0642\u0637");
            a.put("fps", 0); a.put("size", audioSize);
            a.put("mime", "audio/aac"); a.put("height", 0); a.put("bitrate", 0);
            a.put("hls", true); a.put("hlsAudio", true);
            a.put("headers", new JSONObject().put("User-Agent", ua)
                .put("X-Flow-HLS", "1").put("X-Flow-HLS-AUDIO", "1"));
            list.add(a);
        }
        JSONArray arr = new JSONArray();
        for (JSONObject o : list) arr.put(o);
        return arr;
    }
    private int codecRank(String vcodec) {
        if (vcodec.startsWith("avc1")) return 0;
        if (vcodec.startsWith("av01")) return 1;
        if (vcodec.startsWith("vp09") || vcodec.startsWith("vp9")) return 2;
        return 3;
    }
    private String abs(String u, String base) throws Exception {
        return u.startsWith("http") ? u : new URL(new URL(base), u).toString();
    }

    /** HLS is verified only when a real segment byte-range answers. */
    private boolean probeHls(JSONArray hf, String ua) {
        try {
            JSONObject v = null;
            for (int i = 0; i < hf.length(); i++) {
                JSONObject f = hf.optJSONObject(i);
                if (f == null) continue;
                if (v == null || (!"audio".equals(f.optString("kind"))
                        && f.optInt("height") < v.optInt("height"))) v = f;
            }
            if (v == null) return false;
            HttpURLConnection pc = open(v.optString("url"), ua);
            if (pc.getResponseCode() >= 400) return false;
            String pl = readAll(pc);
            String seg = "";
            Pattern uriP = Pattern.compile("URI=\"([^\"]+)\"");
            for (String raw : pl.split("\\r?\\n")) {
                String l = raw.trim(); if (l.isEmpty()) continue;
                if (l.startsWith("#EXT-X-MAP")) {
                    Matcher m = uriP.matcher(l);
                    if (m.find()) { seg = abs(m.group(1), v.optString("url")); break; }
                    continue;
                }
                if (!l.startsWith("#")) { seg = abs(l, v.optString("url")); break; }
            }
            if (seg.isEmpty()) return false;
            HttpURLConnection c = open(seg, ua);
            c.setRequestProperty("Range", "bytes=0-1023");
            int st = c.getResponseCode();
            try { InputStream in = c.getInputStream(); if (in != null) in.close(); } catch (Exception ignored) {}
            return st == 206 || st == 200;
        } catch (Exception e) { return false; }
    }

    private JSONArray withHlsAudio(JSONArray hf) throws Exception {
        JSONObject lowest = null; boolean hasAudio = false;
        for (int i = 0; i < hf.length(); i++) {
            JSONObject f = hf.optJSONObject(i); if (f == null) continue;
            if ("audio".equals(f.optString("kind"))) hasAudio = true;
            else if (lowest == null || f.optInt("height") < lowest.optInt("height")) lowest = f;
        }
        if (hasAudio || lowest == null) return hf;
        JSONObject a = new JSONObject(lowest.toString());
        a.put("kind", "audio"); a.put("ext", "aac"); a.put("mime", "audio/aac");
        a.put("quality", "HLS • صوت فقط"); a.put("hlsAudio", true);
        a.optJSONObject("headers").put("X-Flow-HLS-AUDIO", "1");
        hf.put(a);
        return hf;
    }

    /**
     * Full extraction. Prefer verified HLS (segments are not SABR-capped),
     * then direct formats that pass the past-the-cap probe. A client that
     * answers LOGIN_REQUIRED is retried once after its responseContext
     * visitorData has been saved — that retry is the actual fix.
     */
    public JSONObject extract(String videoId) throws Exception {
        String lastErr = "";
        JSONObject fallback = null;
        for (Client c : CLIENTS) {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    JSONObject d = player(c, videoId);
                    JSONObject out = parse(d, c.ua, c.name);
                    String status = out.optString("status");
                    if ("LOGIN_REQUIRED".equals(status) && attempt == 0 && !visitorData().isEmpty()) {
                        continue; // retry same client now carrying visitorData
                    }
                    JSONArray hf = new JSONArray();
                    String hls = out.optString("hls", "");
                    if (!hls.isEmpty()) {
                        try { hf = hlsFormats(hls, c.ua); } catch (Exception ignored) {}
                    }
                    if (hf.length() > 0 && probeHls(hf, c.ua)) {
                        out.put("formats", withHlsAudio(hf));
                        out.put("hlsVerified", true);
                        out.put("extractor", "native");
                        return out;
                    }
                    JSONArray formats = out.optJSONArray("formats");
                    if (formats != null && formats.length() > 0) {
                        if (probeDirect(formats, c.ua)) {
                            out.put("extractor", "native");
                            return out;
                        }
                        if (fallback == null) fallback = out;
                        lastErr = "capped client " + c.name;
                        break;
                    }
                    if (hf.length() > 0) {
                        out.put("formats", withHlsAudio(hf));
                        out.put("extractor", "native");
                        return out;
                    }
                    lastErr = out.optString("reason", "no formats");
                    break;
                } catch (Exception e) {
                    lastErr = String.valueOf(e.getMessage());
                    break;
                }
            }
        }
        if (fallback != null) { fallback.put("extractor", "native"); return fallback; }
        throw new Exception(lastErr.isEmpty() ? "YouTube blocked extraction" : lastErr);
    }
}
