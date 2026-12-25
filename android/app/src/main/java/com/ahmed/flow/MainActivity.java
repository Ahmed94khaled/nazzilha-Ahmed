package com.ahmed.flow;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Iterator;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity {
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private static final int FILE_REQ = 41;
    static volatile boolean dlPaused=false, dlCancelled=false, dlRunning=false;
    static volatile String dlState="idle";
    static volatile CountDownLatch refreshLatch=null;
    static volatile boolean refreshOk=false;
    static JSONObject dlJob=null;
    static volatile Bridge activeBridge=null;
    static volatile int lastNotifPct=-1;
    static volatile int lastUiPct=-999; static volatile String lastUiState=""; static volatile long lastUiAt=0;
    static final Set<HttpURLConnection> dlConns=Collections.synchronizedSet(new HashSet<>());
    static class DlPaused extends Exception {}
    static class DlCancelled extends Exception {}

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        createChannel(this);
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7);
        web = new WebView(this);
        web.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null);
        web.setLayoutParams(new ViewGroup.LayoutParams(-1, -1));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        activeBridge=new Bridge(); web.addJavascriptInterface(activeBridge, "FlowNative");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) {
                if (url.startsWith("tel:") || url.startsWith("mailto:")) {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); return true;
                }
                return false;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.setType("*/*"); i.addCategory(Intent.CATEGORY_OPENABLE); i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { startActivityForResult(Intent.createChooser(i, "اختر ملف"), FILE_REQ); }
                catch (Exception e) { fileCallback = null; return false; }
                return true;
            }
        });
        setContentView(web);
        UpdateReceiver.schedule(this);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        if (b == null) web.loadUrl("file:///android_asset/index.html");
        else web.restoreState(b);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req == FILE_REQ && fileCallback != null) {
            Uri[] out = null;
            if (res == RESULT_OK && data != null) {
                if (data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                    out = new Uri[data.getClipData().getItemCount()];
                    for (int k = 0; k < out.length; k++) out[k] = data.getClipData().getItemAt(k).getUri();
                } else if (data.getData() != null) out = new Uri[]{data.getData()};
            }
            fileCallback.onReceiveValue(out); fileCallback = null;
        }
    }
    @Override protected void onResume() {
        super.onResume();
        String pending = getSharedPreferences("upd", MODE_PRIVATE).getString("pendingUrl", null);
        if (pending != null && (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls())) {
            getSharedPreferences("upd", MODE_PRIVATE).edit().remove("pendingUrl").apply();
            new Bridge().downloadInstall(pending);
        }
    }
    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); web.saveState(b); }
    @Override public void onBackPressed() { handleBack(); }
    private void handleBack() {
        web.evaluateJavascript("window.__flowBack?window.__flowBack():false", value -> {
            if (!"true".equals(value)) {
                new AlertDialog.Builder(this)
                    .setTitle("الخروج من نزّلها؟")
                    .setMessage("بياناتك محفوظة. تريد تطلع هسه؟")
                    .setPositiveButton("نعم، خروج", (d, w) -> finish())
                    .setNegativeButton("لا، أبقى", null)
                    .show();
            }
        });
    }

    static void createChannel(Context c) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel("flow", "تنبيهات نزّلها", NotificationManager.IMPORTANCE_HIGH));
        }
    }
    static void showNotif(Context c, int id, String title, String body) {
        createChannel(c);
        Intent open = new Intent(c, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(c, id, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder b = new android.app.Notification.Builder(c, "flow")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title).setContentText(body)
            .setStyle(new android.app.Notification.BigTextStyle().bigText(body))
            .setContentIntent(pi).setAutoCancel(true);
        ((NotificationManager) c.getSystemService(NOTIFICATION_SERVICE)).notify(id, b.build());
    }
    private void js(String code) { runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); }); }
    private static String q(String s) { return JSONObject.quote(s == null ? "" : s); }

    public class Bridge {
        @JavascriptInterface public void exitApp() { runOnUiThread(() -> finish()); }
        @JavascriptInterface public void notify(String title, String body) {
            runOnUiThread(() -> showNotif(MainActivity.this, (int)(System.currentTimeMillis() % 100000), title, body));
        }
        @JavascriptInterface public void requestNotif() {
            runOnUiThread(() -> { if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7); });
        }
        @JavascriptInterface public String clipboard() {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(MainActivity.this);
                    return t == null ? "" : t.toString();
                }
            } catch (Exception ignored) {}
            return "";
        }

        // Generic HTTP from the device (residential IP) — this is what makes
        // YouTube/platform extraction work where a server would be blocked.
        @JavascriptInterface public void http(String id, String method, String url, String headersJson, String body) {
            new Thread(() -> {
                int status = 0; String text = "";
                try {
                    HttpURLConnection c = open(url, headersJson);
                    c.setRequestMethod(method);
                    c.setConnectTimeout(20000); c.setReadTimeout(30000);
                    if (body != null && !body.isEmpty() && !"GET".equals(method) && !"HEAD".equals(method)) {
                        c.setDoOutput(true);
                        try (OutputStream out = c.getOutputStream()) { out.write(body.getBytes("UTF-8")); }
                    }
                    status = c.getResponseCode();
                    if ("HEAD".equals(method)) {
                        long size = c.getContentLengthLong();
                        String cr = c.getHeaderField("Content-Range");
                        if (cr != null && cr.contains("/")) {
                            try { size = Long.parseLong(cr.split("/")[1]); } catch (Exception ignored) {}
                        }
                        JSONObject o = new JSONObject();
                        o.put("size", size); o.put("mime", String.valueOf(c.getContentType()).split(";")[0]);
                        text = o.toString();
                    } else {
                        InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                        if (in != null) {
                            BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                            StringBuilder sb = new StringBuilder(); String line; int total = 0;
                            while ((line = r.readLine()) != null && total < 4000000) { sb.append(line); total += line.length(); }
                            text = sb.toString();
                        }
                    }
                } catch (Exception e) { status = 0; text = String.valueOf(e.getMessage()); }
                final int st = status; final String tx = text;
                js("window.__flowHttp&&window.__flowHttp(" + q(id) + "," + st + "," + q(tx) + ")");
            }).start();
        }
        private HttpURLConnection open(String url, String headersJson) throws Exception {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(true);
            if (headersJson != null && !headersJson.isEmpty()) {
                JSONObject h = new JSONObject(headersJson);
                Iterator<String> keys = h.keys();
                while (keys.hasNext()) { String k = keys.next(); c.setRequestProperty(k, h.optString(k)); }
            }
            return c;
        }

        // Native SnapTube-style YouTube extractor (visitor session +
        // client ladder + byte probes). Result via window.__flowYt.
        @JavascriptInterface public void ytExtract(String reqId, String videoId) {
            new Thread(() -> {
                String json;
                try { json = new YtExtractor(MainActivity.this).extract(videoId).toString(); }
                catch (Exception e) {
                    try { json = new JSONObject().put("error", String.valueOf(e.getMessage())).toString(); }
                    catch (Exception e2) { json = "{\"error\":\"extract failed\"}"; }
                }
                js("window.__flowYt&&window.__flowYt(" + q(reqId) + "," + q(json) + ")");
            }).start();
        }

        // Native ExoPlayer screen (WebView HLS failed on Ahmed's phone,
        // v1.13). Queue JSON: [{url,hls,ua,headers}] tried in order.
        @JavascriptInterface public void playNative(String queueJson, String title, float speed) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(MainActivity.this, PlayerActivity.class);
                    i.putExtra("queue", queueJson);
                    i.putExtra("title", title == null ? "" : title);
                    i.putExtra("speed", speed > 0 ? speed : 1f);
                    startActivity(i);
                } catch (Exception ignored) {}
            });
        }

        // Ranged chunked download with pause/resume/cancel. Partial data
        // (.part + completed-chunk bitmap in download-job.json) persists on
        // device; network failures auto-retry (resume) when internet returns.
        private File dlDir(){File d=new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),"نزّلها");if(!d.exists())d.mkdirs();return d;}
        private File jobFile(){return new File(dlDir(),"download-job.json");}
        private synchronized void saveJob(){try{if(dlJob==null)return;dlJob.put("state",dlState);
            try(FileOutputStream o=new FileOutputStream(jobFile())){o.write(dlJob.toString().getBytes("UTF-8"));}}catch(Exception ignored){}}
        private JSONObject loadJob(){try{File f=jobFile();if(!f.exists())return null;
            byte[] b=new byte[(int)f.length()];try(FileInputStream in=new FileInputStream(f)){int n=0,r;while((r=in.read(b,n,b.length-n))>0)n+=r;}
            return new JSONObject(new String(b,"UTF-8"));}catch(Exception e){return null;}}
        private void checkDl() throws Exception {if(dlCancelled)throw new DlCancelled();if(dlPaused)throw new DlPaused();}
        private void disconnectDl(){synchronized(dlConns){for(HttpURLConnection c:new java.util.ArrayList<>(dlConns))try{c.disconnect();}catch(Exception ignored){}}}
        private int jobPct(JSONObject j){try{
            String stage=j.optString("stage","video");
            if(stage.equals("mux"))return 98;
            int base=stage.equals("audio")?85:0;
            int span=!j.optString("audioUrl","").isEmpty()?(stage.equals("audio")?12:85):100;
            long size=j.optLong("size",0);String comp=j.optString("completed","");
            if(size>0&&!comp.isEmpty()){long done=0;long CH=j.optLong("chunkSize",1024*1024);for(int i=0;i<comp.length();i++)if(comp.charAt(i)=='1')done+=Math.min(CH,size-i*CH);return base+(int)(done*span/size);}
            int seg=j.optInt("segIndex",0),segs=j.optInt("segTotal",0);if(segs>0)return base+seg*span/segs;
            return base;}catch(Exception ignored){}return 0;}
        @JavascriptInterface public String downloadState(){
            if(dlJob==null)dlJob=loadJob(); if(dlJob==null)return "{\"state\":\"idle\"}";
            String st=dlRunning?dlState:dlJob.optString("state","paused");
            if(!dlRunning&&(st.equals("running")||st.equals("waiting")))st="paused";
            try{JSONObject o=new JSONObject();o.put("state",st);o.put("name",dlJob.optString("name",""));
                o.put("pct",jobPct(dlJob));return o.toString();}catch(Exception e){return "{\"state\":\"idle\"}";}}
        @JavascriptInterface public void pauseDownload(){if(dlJob==null)dlJob=loadJob();if(dlJob==null)return;
            dlPaused=true;dlState="paused";saveJob();disconnectDl();dlStatus(jobPct(dlJob),"⏸️ موقوف مؤقتاً — التقدم محفوظ");}
        @JavascriptInterface public void resumeDownload(){if(dlJob==null)dlJob=loadJob();if(dlJob==null)return;
            dlPaused=false;dlCancelled=false;
            if(dlRunning){dlState="running";saveJob();return;}
            dlState="running";saveJob();new Thread(this::runJobLoop).start();}
        @JavascriptInterface public void cancelDownload(){dlCancelled=true;dlPaused=false;disconnectDl();
            if(!dlRunning){cleanupJob();dlState="idle";dlStatus(-3,"✖ انلغى التحميل وانحذف الجزء المحفوظ");}}
        private void cleanupJob(){try{JSONObject j=dlJob!=null?dlJob:loadJob();
            if(j!=null){String n=safeName(j.optString("name","file"));
                new File(dlDir(),n+".part").delete();
                new File(dlDir(),n+".audio.part").delete();
                new File(dlDir(),n+".mux.part").delete();}
            jobFile().delete();}catch(Exception ignored){}dlJob=null;}
        @JavascriptInterface public void download(String url,String name,int conns,String headersJson,long expectedSize){
            download2(url,name,conns,headersJson,expectedSize,"");}
        @JavascriptInterface public void download2(String url,String name,int conns,String headersJson,long expectedSize,String srcJson){
            download3(url,name,conns,headersJson,expectedSize,srcJson,"","{}",0,0,0);}
        // Video+audio merge job: HLS/adaptive video formats are silent on
        // their own, so the audio stream downloads too and both mux into
        // one MP4 (Mp4Muxer for TS+ADTS, MediaMuxer for direct MP4/M4A).
        @JavascriptInterface public void download3(String url,String name,int conns,String headersJson,long expectedSize,String srcJson,
                String audioUrl,String audioHeadersJson,long audioSize,int width,int height){
            if(dlRunning)return;
            try{JSONObject old=loadJob();String safe=safeName(name);
                boolean sameSrc=old!=null&&srcJson!=null&&!srcJson.isEmpty()
                    &&old.optString("src","").equals(srcJson);
                boolean same=old!=null&&old.optString("name","").equals(safe)
                    &&(old.optString("url","").equals(url)||sameSrc)
                    &&old.optString("audioUrl","").equals(audioUrl==null?"":audioUrl);
                dlJob=same?old:new JSONObject();
                dlJob.put("url",url);dlJob.put("name",safe);dlJob.put("conns",conns);
                dlJob.put("headers",headersJson==null?"{}":headersJson);
                if(srcJson!=null&&!srcJson.isEmpty())dlJob.put("src",srcJson);
                if(expectedSize>0)dlJob.put("size",expectedSize);
                dlJob.put("audioUrl",audioUrl==null?"":audioUrl);
                dlJob.put("audioHeaders",audioHeadersJson==null?"{}":audioHeadersJson);
                if(audioSize>0)dlJob.put("audioSize",audioSize);
                if(width>0)dlJob.put("width",width);
                if(height>0)dlJob.put("height",height);
                if(!same){dlJob.remove("completed");dlJob.remove("chunkSize");dlJob.remove("segIndex");dlJob.remove("segTotal");dlJob.remove("doneBytes");dlJob.remove("refreshes");dlJob.remove("stage");
                    new File(dlDir(),safe+".part").delete();
                    new File(dlDir(),safe+".audio.part").delete();
                    new File(dlDir(),safe+".mux.part").delete();}
            }catch(Exception e){return;}
            dlPaused=false;dlCancelled=false;dlState="running";saveJob();
            new Thread(this::runJobLoop).start();}
        // JS answers a refresh request with a fresh signed URL for the same
        // quality; the job keeps its saved chunks and resumes from them.
        @JavascriptInterface public void dlRefreshed(String url,String headersJson){
            try{if(dlJob!=null){dlJob.put("url",url);
                if(headersJson!=null&&!headersJson.isEmpty())dlJob.put("headers",headersJson);
                dlJob.put("refreshes",dlJob.optInt("refreshes",0)+1);saveJob();}}catch(Exception ignored){}
            refreshOk=true;CountDownLatch l=refreshLatch;if(l!=null)l.countDown();}
        @JavascriptInterface public void dlRefreshFailed(){
            refreshOk=false;CountDownLatch l=refreshLatch;if(l!=null)l.countDown();}
        // JS found verified HLS: abandon the capped direct URL, restart the
        // job as an HLS segment download (audio extraction if requested).
        @JavascriptInterface public void dlSwitchHls(String url,String name,String headersJson){
            try{if(dlJob!=null){String old=dlJob.optString("name","");
                new File(dlDir(),safeName(old)+".part").delete();
                dlJob.put("url",url);dlJob.put("name",safeName(name));
                dlJob.put("headers",headersJson==null?"{}":headersJson);
                dlJob.remove("completed");dlJob.remove("chunkSize");dlJob.remove("size");
                dlJob.remove("segIndex");dlJob.remove("segTotal");dlJob.remove("doneBytes");
                dlJob.put("refreshes",dlJob.optInt("refreshes",0)+1);saveJob();}}catch(Exception ignored){}
            refreshOk=true;CountDownLatch l=refreshLatch;if(l!=null)l.countDown();}
        @JavascriptInterface public void dlSwitchHls2(String url,String name,String headersJson,
                String audioUrl,String audioHeadersJson,int width,int height){
            try{if(dlJob!=null){dlJob.put("audioUrl",audioUrl==null?"":audioUrl);
                dlJob.put("audioHeaders",audioHeadersJson==null?"{}":audioHeadersJson);
                if(width>0)dlJob.put("width",width);
                if(height>0)dlJob.put("height",height);}}catch(Exception ignored){}
            dlSwitchHls(url,name,headersJson);}
        private boolean requestRefresh() throws Exception {
            String src=dlJob==null?"":dlJob.optString("src","");
            if(dlJob==null||dlJob.optInt("refreshes",0)>=3)return false; // renewals do not pass the cap offset; JS switches to HLS
            if(src.isEmpty()){ // legacy job (pre-v1.7): JS recovers page from history
                String name=dlJob.optString("name","file");
                String ext=name.contains(".")?name.substring(name.lastIndexOf('.')+1).toLowerCase():"";
                boolean audio=ext.equals("m4a")||ext.equals("mp3")||ext.equals("ogg")||ext.equals("opus");
                try{JSONObject o=new JSONObject();o.put("page","");o.put("itag",0);
                    o.put("kind",audio?"audio":"muxed");o.put("ext",ext);o.put("quality","");
                    o.put("size",dlJob.optLong("size",0));o.put("client","");
                    src=o.toString();dlJob.put("src",src);saveJob();}
                catch(Exception e){return false;}}
            refreshOk=false;refreshLatch=new CountDownLatch(1);
            dlState="waiting";saveJob();
            dlStatus(jobPct(dlJob),"🔄 يوتيوب حجب الرابط — جاي أجدّده وأكمل من وين وصلت...");
            js("window.__flowRefreshDl&&window.__flowRefreshDl("+q(src)+")");
            long end=System.currentTimeMillis()+90000;
            while(System.currentTimeMillis()<end){
                checkDl();
                if(refreshLatch.await(500,TimeUnit.MILLISECONDS))return refreshOk;}
            return false;}
        private void runJobLoop(){
            if(dlRunning)return;dlRunning=true;int waits=0;
            DownloadService.start(MainActivity.this,dlJob==null?"":dlJob.optString("name",""));
            try{for(;;){try{checkDl();attemptJob();break;}
                catch(DlPaused e){dlState="paused";saveJob();dlStatus(jobPct(dlJob),"⏸️ موقوف مؤقتاً — التقدم محفوظ، اضغط استئناف");break;}
                catch(DlCancelled e){cleanupJob();dlState="idle";dlStatus(-3,"✖ انلغى التحميل وانحذف الجزء المحفوظ");break;}
                catch(Exception e){if(dlCancelled)continue;if(dlPaused)continue;
                    String em=String.valueOf(e.getMessage());
                    if(em.contains("HTTP 403")||em.contains("HTTP 404")||em.contains("HTTP 410")){
                        // SABR cap: renew the signed URL and resume from saved chunks.
                        try{if(requestRefresh()){waits=0;continue;}}catch(Exception re){checkDl();}
                        dlState="paused";saveJob();
                        dlStatus(jobPct(dlJob),"❌ يوتيوب حجب هالرابط (403) وما كدرت أجدّده — اضغط استئناف أو جلب الجودات من جديد");break;}
                    if(++waits>360){dlState="paused";saveJob();dlStatus(jobPct(dlJob),"⏸️ تعذر التحميل: "+e.getMessage()+" — التقدم محفوظ، اضغط استئناف");break;}
                    dlState="waiting";saveJob();
                    dlStatus(jobPct(dlJob),"📶 انقطع النت أو صار خطأ — يستأنف تلقائياً من وين وصل...");
                    for(int i=0;i<20;i++){Thread.sleep(500);checkDl();}}}}
            catch(Exception ignored){}finally{dlRunning=false;}}
        private void attemptJob() throws Exception {
            String stage=dlJob.optString("stage","video");
            if(stage.equals("mux")){muxStage();return;}
            if(stage.equals("audio")){downloadAudioStage();muxStage();return;}
            String url=dlJob.getString("url"),safe=dlJob.getString("name"),headersJson=dlJob.optString("headers","{}");
            int conns=dlJob.optInt("conns",4);File dir=dlDir();File tmp=new File(dir,safe+".part");
            dlState="running";saveJob();
            if(headersJson.contains("X-Flow-HLS")){downloadHls(url,safe,dir,headersJson);return;}
            long size=dlJob.optLong("size",0);boolean ranges=false;
            HttpURLConnection p=open(url,headersJson);dlConns.add(p);
            try{p.setRequestProperty("Range","bytes=0-0");p.setConnectTimeout(20000);p.setReadTimeout(30000);
                int code=p.getResponseCode();checkDl();
                if(code==206){ranges=true;String cr=p.getHeaderField("Content-Range");
                    if(cr!=null&&cr.contains("/"))try{size=Long.parseLong(cr.split("/")[1].trim());}catch(Exception ignored){}}
                else if(code==200){if(size<=0)size=p.getContentLengthLong();dlJob.put("size",size);saveJob();
                    streamTo(p,tmp,size,safe,false,0);afterMainDownload(tmp,dir,safe);return;}
                else throw new Exception("HTTP "+code);
            }finally{dlConns.remove(p);try{p.disconnect();}catch(Exception ignored){}}
            if(ranges&&size>0){
                dlJob.put("size",size);
                boolean gv=url.contains("googlevideo");
                // googlevideo: 256KB chunks, one connection. Parallel 1MB
                // ranges trip the SABR cap and die mid-file at ~35%.
                final long totalSize=size,CHUNK=gv?262144:1024*1024;
                int n=(int)Math.ceil((double)size/CHUNK);
                String comp=dlJob.optString("completed","");final boolean[] doneChunks=new boolean[n];
                long oldChunk=dlJob.optLong("chunkSize",1024*1024);
                if(comp.length()==n&&oldChunk==CHUNK){for(int i=0;i<n;i++)doneChunks[i]=comp.charAt(i)=='1';}
                else if(!comp.isEmpty()&&oldChunk>CHUNK&&oldChunk%CHUNK==0){
                    int ratio=(int)(oldChunk/CHUNK);
                    for(int i=0;i<comp.length()&&i*ratio<n;i++)if(comp.charAt(i)=='1')
                        for(int k=0;k<ratio&&i*ratio+k<n;k++)doneChunks[i*ratio+k]=true;}
                dlJob.put("chunkSize",CHUNK);
                try(RandomAccessFile raf=new RandomAccessFile(tmp,"rw")){if(raf.length()!=size)raf.setLength(size);}
                AtomicLong done=new AtomicLong(0);
                for(int i=0;i<n;i++)if(doneChunks[i])done.addAndGet(Math.min(CHUNK,size-(long)i*CHUNK));
                saveJob();dlStatus(jobPct(dlJob),safe);
                AtomicLong next=new AtomicLong(0);int workers=gv?1:Math.max(1,Math.min(conns,8));
                Thread[] ts=new Thread[workers];final Exception[] err=new Exception[1];
                for(int i=0;i<workers;i++){ts[i]=new Thread(()->{try{for(;;){checkDl();long idx=next.getAndIncrement();
                    if(idx>=n)return;if(doneChunks[(int)idx])continue;
                    long a=idx*CHUNK,b=Math.min(totalSize-1,a+CHUNK-1);
                    fetchRange(url,headersJson,tmp,a,b,done,totalSize,safe);
                    synchronized(doneChunks){doneChunks[(int)idx]=true;done.addAndGet(b-a+1);
                        StringBuilder sb=new StringBuilder();for(boolean d:doneChunks)sb.append(d?'1':'0');
                        try{dlJob.put("completed",sb.toString());}catch(Exception ignored){}saveJob();}
                    dlStatus((int)(done.get()*100/totalSize),safe);}}
                    catch(Exception e){synchronized(err){if(err[0]==null)err[0]=e;}}});ts[i].start();}
                for(Thread t:ts)t.join();checkDl();if(err[0]!=null)throw err[0];
                if(done.get()!=size)throw new Exception("incomplete "+done.get()+"/"+size);
            }else throw new Exception("ranges unavailable");
            afterMainDownload(tmp,dir,safe);}
        private void downloadHls(String playlistUrl,String safe,File dir,String headersJson) throws Exception {
            JSONObject h=new JSONObject(headersJson);h.remove("X-Flow-HLS");
            boolean wantAudio=h.has("X-Flow-HLS-AUDIO");h.remove("X-Flow-HLS-AUDIO");
            String hj=h.toString();
            String text=httpText(playlistUrl,hj);java.util.List<String> segs=new java.util.ArrayList<>();
            for(String line:text.split("\\r?\\n")){line=line.trim();
                if(line.startsWith("#EXT-X-MAP")){ // fMP4 init segment comes first
                    java.util.regex.Matcher m=java.util.regex.Pattern.compile("URI=\"([^\"]+)\"").matcher(line);
                    if(m.find())segs.add(0,new URL(new URL(playlistUrl),m.group(1)).toString());}
                else if(!line.isEmpty()&&!line.startsWith("#"))segs.add(new URL(new URL(playlistUrl),line).toString());}
            if(segs.isEmpty())throw new Exception("HLS playlist empty");
            File tmp=new File(dir,safe+".part");
            int start=dlJob.optInt("segIndex",0);long doneBytes=dlJob.optLong("doneBytes",0);
            if(start>segs.size()||!tmp.exists()){start=0;doneBytes=0;}
            dlJob.put("segTotal",segs.size());saveJob();
            try(RandomAccessFile raf=new RandomAccessFile(tmp,"rw")){raf.setLength(doneBytes);}
            try(FileOutputStream out=new FileOutputStream(tmp,true)){
                for(int i=start;i<segs.size();i++){checkDl();
                    HttpURLConnection c=open(segs.get(i),hj);dlConns.add(c);
                    try{c.setConnectTimeout(20000);c.setReadTimeout(60000);
                        if(c.getResponseCode()>=400)throw new Exception("HTTP "+c.getResponseCode()+" segment "+(i+1));
                        try(InputStream in=c.getInputStream()){byte[] buf=new byte[65536];int nn;
                            while((nn=in.read(buf))>0){checkDl();out.write(buf,0,nn);doneBytes+=nn;}}
                    }finally{dlConns.remove(c);try{c.disconnect();}catch(Exception ignored){}}
                    dlJob.put("segIndex",i+1);dlJob.put("doneBytes",doneBytes);saveJob();
                    dlStatus((i+1)*100/segs.size(),safe+" • "+(doneBytes/1048576)+" MB");}}
            if(wantAudio){ // extract AAC ADTS (raw ID3+ADTS or TS-wrapped)
                dlStatus(99,safe+" • استخراج الصوت...");
                byte[] aac=Mp4Muxer.extractAdts(tmp);
                if(aac==null)aac=tsToAac(tmp);
                if(aac!=null&&aac.length>0){
                    File atmp=new File(dir,safe+".aac.part");
                    try(FileOutputStream o=new FileOutputStream(atmp)){o.write(aac);}
                    tmp.delete();finishDownload(atmp,dir,safe);return;}
                // not TS/AAC (e.g. fMP4): keep the full file, rename honestly
                String tsName=safe.replaceAll("(?i)\\.aac$",".ts");
                finishDownload(tmp,dir,tsName);return;}
            afterMainDownload(tmp,dir,safe);}
        // MPEG-TS -> AAC ADTS frames (audio PID from PAT/PMT, PES payloads).
        private byte[] tsToAac(File ts) throws Exception {
            byte[] buf=new byte[(int)Math.min(ts.length(),512L*1024*1024)];
            try(FileInputStream in=new FileInputStream(ts)){int n=0,r;
                while(n<buf.length&&(r=in.read(buf,n,buf.length-n))>0)n+=r;}
            if(buf.length<188||buf[0]!=0x47)return null;
            int pmtPid=-1,audioPid=-1;
            java.io.ByteArrayOutputStream pes=new java.io.ByteArrayOutputStream();
            for(int i=0;i+188<=buf.length;i+=188){
                if(buf[i]!=0x47)continue;
                int pid=((buf[i+1]&0x1f)<<8)|(buf[i+2]&0xff);
                boolean pusi=(buf[i+1]&0x40)!=0;int afc=(buf[i+3]>>4)&3;
                int off=i+4;if(afc==2)continue;if(afc==3)off+=1+(buf[off]&0xff);
                if(off>=i+188)continue;
                if(pid==0&&pusi){int q=off+1+(buf[off]&0xff)+8;
                    for(;q+4<=i+188;q+=4){int prog=((buf[q]&0xff)<<8)|(buf[q+1]&0xff);
                        if(prog!=0){pmtPid=((buf[q+2]&0x1f)<<8)|(buf[q+3]&0xff);break;}}}
                else if(pid==pmtPid&&pusi&&audioPid<0){int q=off+1+(buf[off]&0xff);
                    int secLen=((buf[q+1]&0x0f)<<8)|(buf[q+2]&0xff);
                    int end=Math.min(i+188,q+3+secLen-4);q+=12;
                    int progInfo=((buf[q-2]&0x0f)<<8)|(buf[q-1]&0xff);q+=progInfo;
                    for(;q+5<=end;){int type=buf[q]&0xff;
                        int epid=((buf[q+1]&0x1f)<<8)|(buf[q+2]&0xff);
                        int esInfo=((buf[q+3]&0x0f)<<8)|(buf[q+4]&0xff);
                        if(type==0x0f||type==0x11){audioPid=epid;break;}q+=5+esInfo;}}
                else if(pid==audioPid){
                    if(pusi){if(buf[off]==0&&buf[off+1]==0&&buf[off+2]==1){
                        int start=off+9+(buf[off+8]&0xff);
                        if(start<i+188)pes.write(buf,start,i+188-start);}}
                    else pes.write(buf,off,i+188-off);}}
            if(audioPid<0||pes.size()==0)return null;
            byte[] joined=pes.toByteArray();
            java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();
            int i=0;while(i+7<=joined.length){
                if((joined[i]&0xff)==0xff&&(joined[i+1]&0xf6)==0xf0){
                    int fl=((joined[i+3]&3)<<11)|((joined[i+4]&0xff)<<3)|((joined[i+5]>>5)&7);
                    if(fl>=7&&i+fl<=joined.length){out.write(joined,i,fl);i+=fl;continue;}}
                i++;}
            return out.size()>0?out.toByteArray():null;}
        private String httpText(String url,String headersJson) throws Exception {
            HttpURLConnection c=open(url,headersJson);dlConns.add(c);
            try{c.setConnectTimeout(20000);c.setReadTimeout(30000);
                if(c.getResponseCode()>=400)throw new Exception("HTTP "+c.getResponseCode());
                StringBuilder sb=new StringBuilder();
                try(BufferedReader r=new BufferedReader(new InputStreamReader(c.getInputStream(),"UTF-8"))){
                    String line;while((line=r.readLine())!=null)sb.append(line).append("\n");}
                return sb.toString();
            }finally{dlConns.remove(c);try{c.disconnect();}catch(Exception ignored){}}}
        private void fetchRange(String url,String headersJson,File tmp,long a,long b,
                                AtomicLong done,long totalSize,String safe) throws Exception {
            checkDl();HttpURLConnection c=open(url,headersJson);dlConns.add(c);
            try{c.setRequestProperty("Range","bytes="+a+"-"+b);
                c.setConnectTimeout(20000);c.setReadTimeout(60000);int code=c.getResponseCode();checkDl();
                if(code==403&&b-a+1>65536){long m=a+(b-a+1)/2-1;
                    fetchRange(url,headersJson,tmp,a,m,done,totalSize,safe);
                    fetchRange(url,headersJson,tmp,m+1,b,done,totalSize,safe);return;}
                if(code!=206&&code!=200)throw new Exception("HTTP "+code);
                try(InputStream in=c.getInputStream();RandomAccessFile raf=new RandomAccessFile(tmp,"rw")){
                    raf.seek(a);byte[] buf=new byte[65536];int nn;long got=0;int lastPct=-1;
                    while((nn=in.read(buf))>0){checkDl();
                        if(got+nn>b-a+1)nn=(int)(b-a+1-got);if(nn<=0)break;
                        raf.write(buf,0,nn);got+=nn;
                        int pct=(int)((done.get()+got)*100/totalSize);
                        if(pct!=lastPct){lastPct=pct;dlStatus(pct,safe);}
                        if(got>=b-a+1)break;}
                    if(got!=b-a+1)throw new Exception("short chunk "+got+"/"+(b-a+1));}
            }catch(Exception e){checkDl();throw e;}
            finally{dlConns.remove(c);try{c.disconnect();}catch(Exception ignored){}}}
        private void streamTo(HttpURLConnection c,File tmp,long size,String safe,boolean append,long base) throws Exception {
            long done=base;dlConns.add(c);
            try(InputStream in=c.getInputStream();FileOutputStream out=new FileOutputStream(tmp,append)){
                byte[] buf=new byte[65536];int nn,last=-1;
                while((nn=in.read(buf))>0){checkDl();out.write(buf,0,nn);done+=nn;
                    if(size>0){int pct=(int)(done*100/size);if(pct!=last){last=pct;dlStatus(pct,safe);}}
                    else dlStatus(-1,safe+" • "+(done/1024)+" KB");}}
            finally{dlConns.remove(c);}}

        // ---- video+audio merge pipeline ----
        private void afterMainDownload(File tmp,File dir,String safe) throws Exception {
            if(dlJob==null||dlJob.optString("audioUrl","").isEmpty()){
                finishDownload(tmp,dir,safe);return;}
            dlJob.put("stage","audio");
            dlJob.remove("segIndex");dlJob.remove("segTotal");dlJob.remove("doneBytes");
            dlJob.remove("completed");dlJob.remove("chunkSize");dlJob.remove("size");
            saveJob();
            downloadAudioStage();
            muxStage();
        }
        private void downloadAudioStage() throws Exception {
            String safe=dlJob.getString("name");
            String audioUrl=dlJob.optString("audioUrl","");
            String audioHeaders=dlJob.optString("audioHeaders","{}");
            File dir=dlDir();File tmp=new File(dir,safe+".audio.part");
            dlStatus(0,"🎵 تحميل الصوت...");
            if(audioHeaders.contains("X-Flow-HLS")){
                // HLS audio rendition: raw segments (ID3+ADTS), resumable.
                JSONObject h=new JSONObject(audioHeaders);h.remove("X-Flow-HLS");h.remove("X-Flow-HLS-AUDIO");
                String hj=h.toString();
                String text=httpText(audioUrl,hj);
                java.util.List<String> segs=new java.util.ArrayList<>();
                for(String line:text.split("\\r?\\n")){line=line.trim();
                    if(!line.isEmpty()&&!line.startsWith("#"))
                        segs.add(new URL(new URL(audioUrl),line).toString());}
                if(segs.isEmpty())throw new Exception("audio playlist empty");
                int start=dlJob.optInt("segIndex",0);long doneBytes=dlJob.optLong("doneBytes",0);
                if(start>segs.size()||!tmp.exists()){start=0;doneBytes=0;}
                dlJob.put("segTotal",segs.size());saveJob();
                try(RandomAccessFile raf=new RandomAccessFile(tmp,"rw")){raf.setLength(doneBytes);}
                try(FileOutputStream out=new FileOutputStream(tmp,true)){
                    for(int i=start;i<segs.size();i++){checkDl();
                        HttpURLConnection c=open(segs.get(i),hj);dlConns.add(c);
                        try{c.setConnectTimeout(20000);c.setReadTimeout(60000);
                            if(c.getResponseCode()>=400)throw new Exception("HTTP "+c.getResponseCode()+" audio segment "+(i+1));
                            try(InputStream in=c.getInputStream()){byte[] buf=new byte[65536];int nn;
                                while((nn=in.read(buf))>0){checkDl();out.write(buf,0,nn);doneBytes+=nn;}}
                        }finally{dlConns.remove(c);try{c.disconnect();}catch(Exception ignored){}}
                        dlJob.put("segIndex",i+1);dlJob.put("doneBytes",doneBytes);saveJob();
                        dlStatus((i+1)*100/segs.size(),"🎵 تحميل الصوت • "+(doneBytes/1048576)+" MB");}}
                return;
            }
            // Direct audio file (adaptive m4a/opus): sequential Range chunks,
            // resume from the partial file length.
            long size=dlJob.optLong("audioSize",0);
            long done=tmp.exists()?tmp.length():0;
            if(size>0&&done>=size)return;
            while(size<=0||done<size){checkDl();
                long a=done,b=size>0?Math.min(size-1,a+262143):a+262143;
                HttpURLConnection c=open(audioUrl,audioHeaders);dlConns.add(c);
                try{c.setRequestProperty("Range","bytes="+a+"-"+b);
                    c.setConnectTimeout(20000);c.setReadTimeout(60000);
                    int code=c.getResponseCode();checkDl();
                    if(code==200){done=0;try(RandomAccessFile raf=new RandomAccessFile(tmp,"rw")){raf.setLength(0);}}
                    else if(code!=206)throw new Exception("HTTP "+code+" audio");
                    String cr=c.getHeaderField("Content-Range");
                    if(cr!=null&&cr.contains("/"))try{size=Long.parseLong(cr.split("/")[1].trim());
                        dlJob.put("audioSize",size);saveJob();}catch(Exception ignored){}
                    try(InputStream in=c.getInputStream();
                        FileOutputStream out=new FileOutputStream(tmp,true)){
                        byte[] buf=new byte[65536];int nn;
                        while((nn=in.read(buf))>0){checkDl();out.write(buf,0,nn);done+=nn;}}
                }finally{dlConns.remove(c);try{c.disconnect();}catch(Exception ignored){}}
                if(size>0)dlStatus((int)(done*100/size),"🎵 تحميل الصوت");
                else break;
            }
        }
        private void muxStage() throws Exception {
            String safe=dlJob.getString("name");File dir=dlDir();
            dlJob.put("stage","mux");saveJob();
            dlStatus(98,"🔀 دمج الفيديو والصوت...");
            File v=new File(dir,safe+".part"),a=new File(dir,safe+".audio.part");
            File outTmp=new File(dir,safe+".mux.part");
            if(outTmp.exists())outTmp.delete();
            boolean ok=false;
            try{Mp4Muxer.mux(v,a,outTmp,dlJob.optInt("width",0),dlJob.optInt("height",0));
                ok=outTmp.exists()&&outTmp.length()>0;}
            catch(Exception ignored){}
            if(!ok){ // direct MP4/M4A or WebM inputs: Android MediaMuxer
                if(outTmp.exists())outTmp.delete();
                ok=mediaMux(v,a,outTmp);
            }
            if(!ok){
                // Honest fallback: keep both files, never a silent video alone.
                String audioName=safe.replaceAll("(?i)\\.(mp4|webm|ts)$","")+".aac";
                File audioDest=new File(dir,audioName);
                if(audioDest.exists())audioDest.delete();
                if(a.exists()&&a.renameTo(audioDest))publishToDownloads(audioDest,audioName);
                finishDownload(v,dir,safe);
                dlStatus(100,"⚠️ تعذر الدمج — انحفظ الفيديو والصوت منفصلين بـ Downloads/نزّلها");
                return;
            }
            v.delete();a.delete();
            finishDownload(outTmp,dir,safe);
        }
        private boolean mediaMux(File video,File audio,File out){
            android.media.MediaExtractor ve=null,ae=null;
            android.media.MediaMuxer mux=null;
            try{
                ve=new android.media.MediaExtractor();ve.setDataSource(video.getAbsolutePath());
                ae=new android.media.MediaExtractor();ae.setDataSource(audio.getAbsolutePath());
                int vt=-1,at=-1;
                for(int i=0;i<ve.getTrackCount();i++){
                    String m=ve.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME);
                    if(m!=null&&m.startsWith("video/")){vt=i;break;}}
                for(int i=0;i<ae.getTrackCount();i++){
                    String m=ae.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME);
                    if(m!=null&&m.startsWith("audio/")){at=i;break;}}
                if(vt<0||at<0)return false;
                ve.selectTrack(vt);ae.selectTrack(at);
                String vm=ve.getTrackFormat(vt).getString(android.media.MediaFormat.KEY_MIME);
                int fmt=vm!=null&&vm.contains("vp9")
                    ?android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                    :android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
                mux=new android.media.MediaMuxer(out.getAbsolutePath(),fmt);
                int ov=mux.addTrack(ve.getTrackFormat(vt));
                int oa=mux.addTrack(ae.getTrackFormat(at));
                mux.start();
                copySamples(ve,mux,ov);copySamples(ae,mux,oa);
                mux.stop();
                return out.exists()&&out.length()>0;
            }catch(Exception e){return false;}
            finally{
                if(mux!=null)try{mux.release();}catch(Exception ignored){}
                if(ve!=null)ve.release();
                if(ae!=null)ae.release();
            }
        }
        private void copySamples(android.media.MediaExtractor ex,android.media.MediaMuxer mux,int track) throws Exception {
            java.nio.ByteBuffer buf=java.nio.ByteBuffer.allocate(2*1024*1024);
            android.media.MediaCodec.BufferInfo info=new android.media.MediaCodec.BufferInfo();
            long first=-1;
            for(;;){checkDl();
                int n=ex.readSampleData(buf,0);
                if(n<0)break;
                long t=ex.getSampleTime();
                if(first<0)first=t;
                info.offset=0;info.size=n;info.presentationTimeUs=Math.max(0,t-first);
                info.flags=(ex.getSampleFlags()&android.media.MediaExtractor.SAMPLE_FLAG_SYNC)!=0
                    ?android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME:0;
                mux.writeSampleData(track,buf,info);
                ex.advance();}
        }
        private void finishDownload(File tmp, File dir, String safe) throws Exception {
            File dest = new File(dir, safe);
            if (dest.exists()) dest.delete();
            if (!tmp.renameTo(dest)) throw new Exception("save failed");
            publishToDownloads(dest, safe);jobFile().delete();dlJob=null;dlState="done";
            dlStatus(100, safe + " — Downloads/نزّلها");
            showNotif(MainActivity.this,4243,"✅ كمل التحميل",safe+" — Downloads/نزّلها");
            runOnUiThread(() -> Toast.makeText(MainActivity.this, "✅ كمل التحميل: " + safe, Toast.LENGTH_LONG).show());
        }
        private void dlStatus(int pct, String msg) {
            // Merge jobs: video 0-85%, audio 85-97%, mux 98%, done 100%.
            try{if(pct>=0&&pct<100&&dlJob!=null&&!dlJob.optString("audioUrl","").isEmpty()){
                String stage=dlJob.optString("stage","video");
                if(stage.equals("audio"))pct=85+pct*12/100;
                else if(stage.equals("mux"))pct=98;
                else pct=pct*85/100;}}catch(Exception ignored){}
            long now=System.currentTimeMillis();
            boolean uiDue = pct!=lastUiPct || !dlState.equals(lastUiState) || now-lastUiAt>=300 || pct>=100;
            if(!uiDue) return;
            lastUiPct=pct; lastUiState=dlState; lastUiAt=now;
            if(dlState.equals("running")||dlState.equals("waiting")){if(pct!=lastNotifPct){lastNotifPct=pct;DownloadService.update(MainActivity.this,Math.max(0,pct),msg);}}
            else DownloadService.stop(MainActivity.this);
            js("window.__flowDl&&window.__flowDl(" + pct + "," + q(msg) + ");window.__flowDlState&&window.__flowDlState(" + q(dlState) + "," + pct + "," + q(msg) + ")");
        }
        private String safeName(String name) {
            String s = (name == null || name.isEmpty() ? "flow-file" : name).replaceAll("[\\\\/:*?\"<>|]", "_");
            return s.length() > 120 ? s.substring(0, 120) : s;
        }
        private void publishToDownloads(File f, String name) {
            if (Build.VERSION.SDK_INT < 29) return; // app folder is already visible via Files
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/نزّلها");
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) return;
                try (InputStream in = new FileInputStream(f);
                     OutputStream out = getContentResolver().openOutputStream(uri)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface public void saveBase64(String name, String mime, String base64) {
            new Thread(() -> {
                try {
                    String safe = safeName(name);
                    File dir = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "نزّلها");
                    if (!dir.exists()) dir.mkdirs();
                    File f = new File(dir, safe);
                    try (FileOutputStream out = new FileOutputStream(f)) {
                        out.write(Base64.decode(base64 == null ? "" : base64, Base64.DEFAULT));
                    }
                    publishToDownloads(f, safe);
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "✅ انحفظ: " + safe, Toast.LENGTH_LONG).show());
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "تعذر الحفظ", Toast.LENGTH_LONG).show());
                }
            }).start();
        }

        @JavascriptInterface public void setRingtone(String name, String base64) {
            new Thread(() -> {
                try {
                    String safe = safeName(name);
                    byte[] data = Base64.decode(base64 == null ? "" : base64, Base64.DEFAULT);
                    Uri uri = null;
                    if (Build.VERSION.SDK_INT >= 29) {
                        ContentValues v = new ContentValues();
                        v.put(MediaStore.Audio.Media.DISPLAY_NAME, safe);
                        v.put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav");
                        v.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_RINGTONES);
                        v.put(MediaStore.Audio.Media.IS_RINGTONE, 1);
                        v.put(MediaStore.Audio.Media.IS_NOTIFICATION, 1);
                        uri = getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
                        if (uri != null) {
                            try (OutputStream out = getContentResolver().openOutputStream(uri)) { out.write(data); }
                        }
                    }
                    if (uri == null) { // fallback: save file only
                        File dir = new File(getExternalFilesDir(Environment.DIRECTORY_RINGTONES), "");
                        if (!dir.exists()) dir.mkdirs();
                        File f = new File(dir, safe);
                        try (FileOutputStream out = new FileOutputStream(f)) { out.write(data); }
                        publishToDownloads(f, safe);
                        runOnUiThread(() -> Toast.makeText(MainActivity.this,
                            "انحفظت النغمة — عيّنها من إعدادات الصوت", Toast.LENGTH_LONG).show());
                        return;
                    }
                    if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(MainActivity.this)) {
                        final Uri ringUri = uri;
                        runOnUiThread(() -> {
                            Toast.makeText(MainActivity.this,
                                "انحفظت النغمة. اسمح بتعديل إعدادات النظام حتى تنضبط رنيناً", Toast.LENGTH_LONG).show();
                            try {
                                startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                    Uri.parse("package:" + getPackageName())));
                            } catch (Exception ignored) {}
                        });
                        return;
                    }
                    RingtoneManager.setActualDefaultRingtoneUri(MainActivity.this, RingtoneManager.TYPE_RINGTONE, uri);
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "🔔 انضبطت النغمة رنيناً", Toast.LENGTH_LONG).show());
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "تعذر ضبط النغمة: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            }).start();
        }

        @JavascriptInterface public void biometric() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT < 28) { bioResult(false); return; }
                try {
                    BiometricManager bm = (BiometricManager) getSystemService(BIOMETRIC_SERVICE);
                    int can = bm.canAuthenticate();
                    if (can != BiometricManager.BIOMETRIC_SUCCESS) { bioResult(false); return; }
                    Executor exec = Executors.newSingleThreadExecutor();
                    BiometricPrompt prompt = new BiometricPrompt.Builder(MainActivity.this)
                        .setTitle("فتح نزّلها")
                        .setSubtitle("استخدم بصمتك")
                        .setNegativeButton("الرقم السري", exec, (d, w) -> bioResult(false))
                        .build();
                    prompt.authenticate(new CancellationSignal(), exec, new BiometricPrompt.AuthenticationCallback() {
                        @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) { bioResult(true); }
                        @Override public void onAuthenticationError(int code, CharSequence msg) { bioResult(false); }
                    });
                } catch (Exception e) { bioResult(false); }
            });
        }
        private void bioResult(boolean ok) { js("window.__flowBio&&window.__flowBio(" + ok + ")"); }

        @JavascriptInterface public void shareText(String title, String text) {
            runOnUiThread(() -> { Intent i = new Intent(Intent.ACTION_SEND); i.setType("text/plain");
                i.putExtra(Intent.EXTRA_SUBJECT, title); i.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(i, "مشاركة")); });
        }

        @JavascriptInterface public void downloadInstall(final String url) {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                    getSharedPreferences("upd", MODE_PRIVATE).edit().putString("pendingUrl", url).apply();
                    updStatus("اسمح بتثبيت التطبيقات من «نزّلها» بالشاشة الجاية، وبعدها ارجع — التحديث يكمل وحده", -1);
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + getPackageName())));
                    } catch (Exception e) {
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES));
                    }
                    return;
                }
                String rawName = url.substring(url.lastIndexOf('/') + 1);
                final String name = rawName.endsWith(".apk") ? rawName : "flow-update.apk";
                final File apk = new File(new File(getFilesDir(), "updates"), name);
                apk.getParentFile().mkdirs();
                if (validApk(apk)) { updStatus("التحديث منزّل، جاي يفتح التثبيت...", 100); installApk(apk, url); return; }
                updStatus("جاي ينزل التحديث... 0%", 0);
                new Thread(() -> {
                    try {
                        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                        c.setConnectTimeout(20000); c.setReadTimeout(60000);
                        c.setRequestProperty("Cache-Control", "no-cache");
                        if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
                        long total = c.getContentLengthLong();
                        File tmp = new File(apk.getParentFile(), name + ".part");
                        long done = 0; int lastPct = -1;
                        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                            byte[] buf = new byte[65536]; int n;
                            while ((n = in.read(buf)) > 0) {
                                out.write(buf, 0, n); done += n;
                                if (total > 0) {
                                    int pct = (int) (done * 100 / total);
                                    if (pct != lastPct) { lastPct = pct; updStatus("جاي ينزل التحديث... " + pct + "%", pct); }
                                }
                            }
                        }
                        if (total > 0 && done != total) throw new Exception("incomplete download");
                        if (apk.exists()) apk.delete();
                        if (!tmp.renameTo(apk)) throw new Exception("save failed");
                        if (!validApk(apk)) { apk.delete(); throw new Exception("bad apk"); }
                        runOnUiThread(() -> { updStatus("كمل التنزيل ✅ جاي يفتح التثبيت...", 100); installApk(apk, url); });
                    } catch (Exception e) {
                        runOnUiThread(() -> updStatus("تعذر تنزيل التحديث — تأكد من النت واضغط «حدّث الآن» مرة ثانية", -2));
                    }
                }).start();
            });
        }
        private boolean validApk(File apk) {
            try {
                if (!apk.exists() || apk.length() < 100000) return false;
                PackageInfo pi = getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
                if (pi == null || !getPackageName().equals(pi.packageName)) return false;
                long cur = Build.VERSION.SDK_INT >= 28
                    ? getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode()
                    : getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
                long next = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
                return next > cur;
            } catch (Exception e) { return false; }
        }
        private void updStatus(String text, int pct) {
            js("window.__updStatus&&window.__updStatus(" + q(text) + "," + pct + ")");
        }
        private void installApk(File apk, String url) {
            try {
                Uri uri = Uri.parse("content://com.ahmed.flow.files/apk/" + Uri.encode(apk.getName()));
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(uri, "application/vnd.android.package-archive");
                i.setClipData(ClipData.newRawUri("update", uri));
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception e) {
                updStatus("تعذر فتح التثبيت من داخل التطبيق — جاي يفتح رابط التنزيل بالمتصفح", -2);
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) {}
            }
        }
    }
}
