// Flow server: static PWA + APK + version manifest + extraction helpers.
// Extraction runs on-device first (Android bridge, residential IP); this
// worker is the fallback for iPhone/browser. YouTube may bot-block
// datacenter IPs — errors are returned honestly, never faked.
const CORS = {'Access-Control-Allow-Origin':'*','Access-Control-Allow-Methods':'GET,POST,OPTIONS','Access-Control-Allow-Headers':'*','Access-Control-Expose-Headers':'Content-Length,Content-Range,Accept-Ranges,Content-Type'};
const UA_MOBILE = 'Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36';
function json(obj,status=200){return new Response(JSON.stringify(obj),{status,headers:{'Content-Type':'application/json; charset=utf-8','Cache-Control':'no-store',...CORS}})}
function safeUrl(raw){
  let u; try{u=new URL(raw)}catch(e){return null}
  if(!/^https?:$/.test(u.protocol))return null;
  const h=u.hostname.toLowerCase();
  if(h==='localhost'||h.endsWith('.local')||h.endsWith('.internal'))return null;
  if(/^(127\.|10\.|192\.168\.|169\.254\.|0\.)/.test(h))return null;
  if(/^172\.(1[6-9]|2\d|3[01])\./.test(h))return null;
  if(h==='::1'||h.startsWith('['))return null;
  return u;
}
const YT_CLIENTS=[
 {name:'VISIONOS',ver:'1.02',id:101,ua:'Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.16',extra:{deviceMake:'Apple',deviceModel:'RealityDevice17,1',osName:'visionOS',osVersion:'26.5.23O471'}},
 {name:'ANDROID_VR',ver:'1.71.26',id:28,ua:'com.google.android.apps.youtube.vr.oculus/1.71.26 (Linux; U; Android 12L) gzip',extra:{deviceMake:'Oculus',deviceModel:'Quest 3',osName:'Android',osVersion:'12L',androidSdkVersion:32}},
 {name:'IOS',ver:'20.03.02',id:5,ua:'com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)',extra:{deviceMake:'Apple',deviceModel:'iPhone16,2',osName:'iOS',osVersion:'18.2.1.22C161'}},
 {name:'TVHTML5',ver:'7.20250209.19.00',id:7,ua:'Mozilla/5.0 (SMART-TV; Linux; Tizen 6.5) AppleWebkit/538.1 (KHTML, like Gecko) SamsungBrowser/4.0 TV Safari/538.1',extra:{}},
 {name:'MWEB',ver:'2.20250209.01.00',id:2,ua:'Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36',extra:{}},
 {name:'ANDROID',ver:'20.03.38',id:3,ua:'com.google.android.youtube/20.03.38 (Linux; U; Android 14) gzip',extra:{osName:'Android',osVersion:'14',androidSdkVersion:34}},
 {name:'WEB',ver:'2.20260805.01.00',id:1,ua:'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.16',extra:{}}];
function parseYt(d,ua){
  const ps=d.playabilityStatus||{}, vd=d.videoDetails||{}, sd=d.streamingData||{};
  const formats=[];
  const push=(f,kind)=>{if(!f.url)return;const mime=f.mimeType||'';
    const ext=mime.includes('mp4')?(kind==='audio'?'m4a':'mp4'):'webm';
    formats.push({url:f.url,itag:f.itag||0,kind,ext,quality:f.qualityLabel||(f.bitrate?Math.round(f.bitrate/1000)+' kbps':''),
      fps:f.fps||'',size:parseInt(f.contentLength||'0',10)||0,mime:mime.split(';')[0],
      width:f.width||0,height:f.height||0,bitrate:f.bitrate||0,headers:{'User-Agent':ua||'Mozilla/5.0'}})};
  (sd.formats||[]).forEach(f=>push(f,'muxed'));
  (sd.adaptiveFormats||[]).forEach(f=>push(f,(f.mimeType||'').startsWith('audio')?'audio':'video'));
  // Adaptive video is silent alone: attach best matching audio for merging.
  const bestAudio=ext=>formats.filter(f=>f.kind==='audio'&&f.ext===ext)
    .sort((a,b)=>b.bitrate-a.bitrate)[0];
  const bm=bestAudio('m4a'),bw2=bestAudio('webm');
  formats.forEach(f=>{if(f.kind!=='video')return;
    const a=f.ext==='webm'?(bw2||bm):(bm||bw2);if(!a)return;
    f.audioUrl=a.url;f.audioHeaders=a.headers;f.audioSize=a.size;
    f.audioItag=a.itag;f.audioExt=a.ext});
  // Muxed first at each height, then mergeable video-only, audio last.
  formats.sort((a,b)=>((a.kind==='audio')-(b.kind==='audio'))||(b.height-a.height)
    ||((a.kind==='muxed'?0:1)-(b.kind==='muxed'?0:1))||(b.bitrate-a.bitrate));
 const seenQ=new Set();const dedup=formats.filter(f=>{const k=f.quality+'|'+f.kind+'|'+f.ext;if(seenQ.has(k))return false;seenQ.add(k);return true});formats.length=0;formats.push(...dedup);
  const thumbs=(vd.thumbnail&&vd.thumbnail.thumbnails)||[];
  return {hls:sd.hlsManifestUrl||'',title:vd.title||'YouTube video',author:vd.author||'',duration:parseInt(vd.lengthSeconds||'0',10),
    thumb:thumbs.length?thumbs[thumbs.length-1].url:'',formats,reason:ps.reason||ps.status||''};
}
async function ytProbe(out,ua){
  const f=out.formats.find(x=>x.size>2097152)||out.formats[0];
  if(!f||f.size<=1048576)return true;
  try{const r=await fetch(f.url,{headers:{'User-Agent':ua,'Range':'bytes=1048576-1048576'}});
    try{await r.body.cancel()}catch(e){}
    return r.status===206||r.status===200}catch(e){return false}
}
function withHlsAudio(hf){
  if(hf.some(f=>f.kind==='audio'))return hf;
  const v=hf.filter(f=>f.kind!=='audio').sort((a,b)=>(a.height||0)-(b.height||0)||a.bitrate-b.bitrate)[0];
  if(!v)return hf;
  return hf.concat([{...v,kind:'audio',ext:'aac',mime:'audio/aac',quality:'HLS • صوت فقط',hlsAudio:true,
    headers:{...v.headers,'X-Flow-HLS-AUDIO':'1'}}]);
}
async function hlsProbe(hf,ua){
  try{const v=hf.filter(f=>f.kind!=='audio').sort((a,b)=>(a.height||0)-(b.height||0))[0]||hf[0];
    const pr=await fetch(v.url,{headers:{'User-Agent':ua}});if(!pr.ok)return false;
    const lines=(await pr.text()).split(/\r?\n/);let seg='';
    for(const raw of lines){const l=raw.trim();
      if(l.startsWith('#EXT-X-MAP')){const uri=(l.match(/URI="([^"]+)"/)||[])[1];
        if(uri){seg=uri.startsWith('http')?uri:new URL(uri,v.url).href;break}continue}
      if(l&&!l.startsWith('#')){seg=l.startsWith('http')?l:new URL(l,v.url).href;break}}
    if(!seg)return false;
    const r=await fetch(seg,{headers:{'User-Agent':ua,'Range':'bytes=0-1023'}});
    try{await r.body.cancel()}catch(e){}
    return r.status===206||r.status===200;
  }catch(e){return false}
}

// HLS variants are VIDEO-ONLY; audio is a separate rendition
// (EXT-X-MEDIA TYPE=AUDIO). Each variant carries the best audio URL so
// the download merges video+audio into one MP4 instead of a silent file.
function hlsFormats(text,manifestUrl,ua){
  const lines=text.split(/\r?\n/);
  const abs=u=>u.startsWith('http')?u:new URL(u,manifestUrl).href;
  const clen=u=>{const m=String(u).match(/clen%3D(\d+)/);return m?+m[1]:0};
  const audioGroups={};
  for(const l of lines){
    if(l.startsWith('#EXT-X-MEDIA')&&/TYPE=AUDIO/.test(l)){
      const uri=(l.match(/URI="([^"]+)"/)||[])[1];if(!uri)continue;
      const g=(l.match(/GROUP-ID="([^"]+)"/)||[])[1]||'';
      audioGroups[g]={url:abs(uri),def:/DEFAULT=YES/.test(l)}}}
  const variants=[],groupCodec={};
  for(let i=0;i<lines.length;i++){const l=lines[i];
    if(l.startsWith('#EXT-X-STREAM-INF')){
      const bw=+(l.match(/BANDWIDTH=(\d+)/)||[])[1]||0;
      const res=(l.match(/RESOLUTION=(\d+)x(\d+)/)||[]);
      const codecs=((l.match(/CODECS="([^"]+)"/)||[])[1]||'').split(',').map(x=>x.trim());
      const grp=(l.match(/AUDIO="([^"]+)"/)||[])[1]||'';
      if(grp&&codecs[1])groupCodec[grp]=codecs[1];
      const url=(lines[i+1]||'').trim();if(!url||url.startsWith('#'))continue;
      variants.push({url:abs(url),width:+res[1]||0,height:+res[2]||0,bitrate:bw,
        vcodec:codecs[0]||'',size:clen(url)})}}
  let bestGroup=null;
  for(const g of Object.keys(audioGroups)){
    if(bestGroup===null
     ||(groupCodec[g]==='mp4a.40.2'&&groupCodec[bestGroup]!=='mp4a.40.2')
     ||(audioGroups[g].def&&!audioGroups[bestGroup].def&&groupCodec[bestGroup]!=='mp4a.40.2'))
     bestGroup=g}
  const audioUrl=bestGroup!==null?audioGroups[bestGroup].url:'';
  const audioSize=audioUrl?clen(audioUrl):0;
  const rank=v=>v.startsWith('avc1')?0:v.startsWith('av01')?1:(v.startsWith('vp09')||v.startsWith('vp9'))?2:3;
  const byHeight={};
  for(const v of variants){const cur=byHeight[v.height];
    if(!cur||rank(v.vcodec)<rank(cur.vcodec)
     ||(rank(v.vcodec)===rank(cur.vcodec)&&v.bitrate>cur.bitrate))byHeight[v.height]=v}
  const out=Object.values(byHeight).map(v=>{
    const merge=!!audioUrl;
    const f={url:v.url,kind:merge?'video':'muxed',ext:merge?'mp4':'ts',
     quality:(v.height?v.height+'p':'HLS')+' \u2022 HLS',fps:'',mime:merge?'video/mp4':'video/mp2t',
     width:v.width,height:v.height,bitrate:v.bitrate,hls:true,vcodec:v.vcodec,
     size:v.size+(merge&&v.size?audioSize:0),
     headers:{'User-Agent':ua,'X-Flow-HLS':'1'}};
    if(merge){f.audioUrl=audioUrl;f.audioSize=audioSize;f.audioExt='aac';
     f.audioHeaders={'User-Agent':ua,'X-Flow-HLS':'1'}}
    return f});
  out.sort((a,b)=>b.height-a.height||b.bitrate-a.bitrate);
  if(audioUrl)out.push({url:audioUrl,kind:'audio',ext:'aac',quality:'HLS \u2022 \u0635\u0648\u062a \u0641\u0642\u0637',fps:'',
    size:audioSize,mime:'audio/aac',height:0,bitrate:0,hls:true,hlsAudio:true,
    headers:{'User-Agent':ua,'X-Flow-HLS':'1','X-Flow-HLS-AUDIO':'1'}});
  return out;
}
let ytVd='';
async function ytExtract(id){
  let last='',fallback=null;
  for(const c of YT_CLIENTS){
    try{
      const r=await fetch('https://www.youtube.com/youtubei/v1/player?key=AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8&prettyPrint=false',{
        method:'POST',headers:{'Content-Type':'application/json','User-Agent':c.ua,'Origin':'https://www.youtube.com',
          'X-YouTube-Client-Name':String(c.id),'X-YouTube-Client-Version':c.ver},
        body:JSON.stringify({context:{client:{clientName:c.name,clientVersion:c.ver,hl:'ar',gl:'IQ',userAgent:c.ua,...c.extra,...(ytVd?{visitorData:ytVd}:{})}},
          videoId:id,playbackContext:{contentPlaybackContext:{html5Preference:'HTML5_PREF_WANTS'}},
          contentCheckOk:true,racyCheckOk:true})});
      if(!r.ok){last='HTTP '+r.status;continue}
      const d=await r.json();
      // Without visitorData VISIONOS answers LOGIN_REQUIRED (no HLS);
      // save it and retry the same client once carrying it.
      const newVd=d.responseContext&&d.responseContext.visitorData;
      if(newVd&&newVd!==ytVd){ytVd=newVd;
        if(d.playabilityStatus&&d.playabilityStatus.status==='LOGIN_REQUIRED'&&!c._vdRetry){
          c._vdRetry=true;
          try{return await ytExtract(id)}finally{c._vdRetry=false}}}
      const out=parseYt(d,c.ua);
      let hf=[];
      if(out.hls){try{
        const mr=await fetch(out.hls,{headers:{'User-Agent':c.ua}});
        if(mr.ok){hf=hlsFormats(await mr.text(),out.hls,c.ua);}}catch(e){}}
      if(hf.length&&await hlsProbe(hf,c.ua)){
        // HLS only, segment-probe verified: direct URLs are SABR-capped.
        out.formats=withHlsAudio(hf);out.hlsVerified=true;return out}
      if(out.formats.length){
        if(await ytProbe(out,c.ua))return out;
        if(!fallback)fallback=out;
        last='capped client '+c.name;continue;
      }
      if(hf.length){out.formats=withHlsAudio(hf);return out}
      last=out.reason||'no formats';
    }catch(e){last=e.message}
  }
  if(fallback)return fallback;
  throw new Error('YouTube blocked server extraction ('+last+'). جرّب من تطبيق الأندرويد — الاستخراج يصير من جهازك.');
}
function unesc(s){return String(s||'').replace(/\\u0026/g,'&').replace(/\\\//g,'/').replace(/&amp;/g,'&').replace(/\\"/g,'"')}
function parsePage(html,url){
  const out={title:'',thumb:'',formats:[],author:''};const seen=new Set();
  const meta=(p)=>{const m=html.match(new RegExp('<meta[^>]+(?:property|name)=["\']'+p+'["\'][^>]+content=["\']([^"\']+)','i'))||
    html.match(new RegExp('<meta[^>]+content=["\']([^"\']+)["\'][^>]+(?:property|name)=["\']'+p+'["\']','i'));return m?unesc(m[1]):''};
  out.title=meta('og:title')||meta('twitter:title')||((html.match(/<title>([^<]+)/i)||[])[1]||'').trim();
  out.thumb=meta('og:image')||meta('twitter:image');
  const add=(u,quality)=>{u=unesc(u);if(!u||seen.has(u)||!/^https?:/.test(u))return;seen.add(u);
    const ext=(u.split('?')[0].match(/\.(mp4|webm|mov|m4a|mp3|ogg)$/i)||[])[1]||'mp4';
    out.formats.push({url:u,kind:'muxed',ext:ext.toLowerCase(),quality:quality||'MP4',size:0,
      mime:'video/'+ext,headers:{'User-Agent':'Mozilla/5.0','Referer':url}})};
  add(meta('og:video:secure_url')||meta('og:video:url')||meta('og:video'),'HD');
  add(meta('twitter:player:stream'),'MP4');
  const pats=[[/"(?:browser_native_hd_url|playable_url_quality_hd|hd_url)"\s*:\s*"([^"]+)"/g,'HD'],
    [/"(?:browser_native_sd_url|playable_url|sd_url)"\s*:\s*"([^"]+)"/g,'SD'],
    [/"(?:video_url|videoUrl|playAddr|downloadAddr|play_addr)"\s*:\s*(?:\{[^}]*"url_list"\s*:\s*\[\s*")?"([^"]+)"/g,'MP4'],
    [/"contentUrl"\s*:\s*"([^"]+)"/g,'MP4'],
    [/(https?:\\?\/\\?\/[^"'\s<>]+\.mp4(?:\?[^"'\s<>]*)?)/g,'MP4']];
  for(const [re,q] of pats){let m;while((m=re.exec(html))&&out.formats.length<14)add(m[1],q)}
  const vre=/"bitrate"\s*:\s*(\d+)[^}]*?"url"\s*:\s*"([^"]+\.mp4[^"]*)"/g;let vm;
  while((vm=vre.exec(html)))add(vm[2],Math.round(vm[1]/1000)+' kbps');
  return out;
}

/* ---------- private admin counter (deduped downloads / users) ----------
   Downloads: one count per hashed (IP+UA+day+file), bots excluded, raw IPs
   never stored. Users: anonymous random uid from the app, no personal data.
   Numbers are ONLY returned to /api/admin/stats with the admin key. */
let statsReady=null;
function statsInit(env){
  if(!env.DB) return Promise.resolve(false);
  if(!statsReady) statsReady=(async()=>{
    await env.DB.batch([
      env.DB.prepare("CREATE TABLE IF NOT EXISTS dl_events(k TEXT PRIMARY KEY,day TEXT,file TEXT,ts INTEGER)"),
      env.DB.prepare("CREATE TABLE IF NOT EXISTS dl_raw(day TEXT PRIMARY KEY,n INTEGER)"),
      env.DB.prepare("CREATE TABLE IF NOT EXISTS users(uid TEXT PRIMARY KEY,first_day TEXT,last_day TEXT,version TEXT,platform TEXT)"),
      env.DB.prepare("CREATE TABLE IF NOT EXISTS user_days(uid TEXT,day TEXT,PRIMARY KEY(uid,day))"),
    ]); return true;
  })().catch(()=>false);
  return statsReady;
}
function baghdadDay(){return new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Baghdad',year:'numeric',month:'2-digit',day:'2-digit'}).format(new Date())}
async function sha256hex(x){const b=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(x));
  return [...new Uint8Array(b)].map(v=>v.toString(16).padStart(2,'0')).join('')}
async function countDownload(req,env,file){
  try{
    if(!(await statsInit(env))) return;
    const ua=req.headers.get('user-agent')||'';
    if(/bot|crawler|spider|headless|curl|wget|python-requests/i.test(ua)) return;
    const range=req.headers.get('range')||'';
    if(range && !/^bytes=0-/.test(range)) return; // resume chunks are not new downloads
    const day=baghdadDay();
    const ip=req.headers.get('cf-connecting-ip')||'';
    const k=await sha256hex(ip+'|'+ua+'|'+day+'|'+file);
    await env.DB.batch([
      env.DB.prepare("INSERT OR IGNORE INTO dl_events(k,day,file,ts) VALUES(?,?,?,?)").bind(k,day,file,Date.now()),
      env.DB.prepare("INSERT INTO dl_raw(day,n) VALUES(?,1) ON CONFLICT(day) DO UPDATE SET n=n+1").bind(day),
    ]);
  }catch(e){}
}
const ADMIN_HTML=`<!DOCTYPE html><html lang="ar" dir="rtl"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><meta name="robots" content="noindex,nofollow">
<title>نزّلها | عدّاد الإدارة</title><style>
body{margin:0;font-family:system-ui,sans-serif;background:radial-gradient(700px 400px at 85% -10%,rgba(255,65,108,.25),transparent),radial-gradient(700px 420px at 5% 5%,rgba(41,121,255,.25),transparent),#090D1E;color:#F5F7FF;min-height:100vh;padding:22px 15px}
h1{font-size:24px;margin:0 0 4px}.sub{color:#9AA6C7;font-size:13px;margin-bottom:18px}
.card{background:rgba(255,255,255,.05);border:1px solid rgba(140,160,255,.2);border-radius:22px;padding:18px;margin:0 auto 14px;max-width:640px;backdrop-filter:blur(14px)}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:12px}.num{font-size:34px;font-weight:900;background:linear-gradient(120deg,#FF9100,#FF416C 55%,#2979FF);-webkit-background-clip:text;background-clip:text;color:transparent}
.lab{color:#9AA6C7;font-size:13px;margin-top:2px}input{width:100%;box-sizing:border-box;padding:14px;border-radius:15px;border:1px solid rgba(140,160,255,.25);background:rgba(6,9,24,.6);color:#fff;font-size:15px}
button{width:100%;padding:15px;border:none;border-radius:16px;background:linear-gradient(120deg,#FF9100,#FF416C 55%,#2979FF);color:#fff;font-size:16px;font-weight:800;cursor:pointer;margin-top:11px}
table{width:100%;border-collapse:collapse;font-size:13.5px}td,th{padding:8px 4px;border-bottom:1px solid rgba(140,160,255,.15);text-align:right}
.err{color:#FF5C7A;font-size:13.5px;min-height:20px}</style></head><body>
<div class="card"><h1>⬇️ نزّلها — عدّاد الإدارة 🔒</h1><div class="sub">خاص بيك بس Ahmed. التنزيلات والمستخدمون بدون تكرار، وبدون أي بيانات شخصية.</div>
<div id="login"><input type="password" id="key" placeholder="مفتاح الإدارة" autocomplete="current-password">
<button id="go">عرض الأرقام</button><p class="err" id="err"></p></div>
<div id="out" style="display:none">
<div class="grid">
<div><div class="num" id="dlTotal">—</div><div class="lab">تنزيلات التطبيق (بدون تكرار)</div></div>
<div><div class="num" id="dlToday">—</div><div class="lab">تنزيلات اليوم (بدون تكرار)</div></div>
<div><div class="num" id="uTotal">—</div><div class="lab">مستخدمون (بدون تكرار)</div></div>
<div><div class="num" id="uToday">—</div><div class="lab">نشطون اليوم</div></div>
<div><div class="num" id="u7">—</div><div class="lab">نشطون آخر ٧ أيام</div></div>
<div><div class="num" id="dlRaw">—</div><div class="lab">طلبات تنزيل خام (للمقارنة)</div></div>
</div>
<h3>المستخدمون حسب الإصدار</h3><table id="byVer"></table>
<h3>آخر ١٤ يوم</h3><table id="daily"></table>
<button id="refresh">🔄 تحديث الأرقام</button></div></div>
<script>
const $=id=>document.getElementById(id);
async function load(){
  const key=sessionStorage.getItem('nazAdminKey')||$('key').value.trim();
  if(!key)return;
  const r=await fetch('/api/admin/stats',{headers:{'x-admin-key':key}});
  if(!r.ok){$('err').textContent='المفتاح غلط، جرّب من جديد.';sessionStorage.removeItem('nazAdminKey');return}
  sessionStorage.setItem('nazAdminKey',key);
  const d=await r.json();
  $('login').style.display='none';$('out').style.display='block';
  $('dlTotal').textContent=d.downloads.dedupedTotal;$('dlToday').textContent=d.downloads.dedupedToday;
  $('dlRaw').textContent=d.downloads.rawTotal;$('uTotal').textContent=d.users.total;
  $('uToday').textContent=d.users.today;$('u7').textContent=d.users.last7;
  $('byVer').innerHTML='<tr><th>الإصدار</th><th>المنصة</th><th>مستخدمون</th></tr>'+
    d.users.byVersion.map(v=>'<tr><td>'+v.version+'</td><td>'+v.platform+'</td><td>'+v.n+'</td></tr>').join('');
  $('daily').innerHTML='<tr><th>اليوم</th><th>تنزيلات</th><th>نشطون</th></tr>'+
    d.daily.map(v=>'<tr><td>'+v.day+'</td><td>'+v.downloads+'</td><td>'+v.users+'</td></tr>').join('');
}
$('go').onclick=load;$('refresh').onclick=load;
if(sessionStorage.getItem('nazAdminKey'))load();
</script></body></html>`;

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (req.method === 'OPTIONS') return new Response(null,{status:204,headers:CORS});

    if (url.pathname === '/admin') {
      return new Response(ADMIN_HTML,{headers:{'Content-Type':'text/html; charset=utf-8','Cache-Control':'no-store','X-Robots-Tag':'noindex'}});
    }
    if (url.pathname === '/api/ping' && req.method === 'POST') {
      try{
        const b=await req.json().catch(()=>({}));
        const uid=String(b.uid||'');
        if(!/^[A-Za-z0-9-]{8,64}$/.test(uid)) return json({ok:false},400);
        if(await statsInit(env)){
          const day=baghdadDay();
          const ver=String(b.version||'').slice(0,16), plat=b.platform==='android'?'android':'web';
          await env.DB.batch([
            env.DB.prepare("INSERT INTO users(uid,first_day,last_day,version,platform) VALUES(?,?,?,?,?) ON CONFLICT(uid) DO UPDATE SET last_day=excluded.last_day,version=excluded.version,platform=excluded.platform").bind(uid,day,day,ver,plat),
            env.DB.prepare("INSERT OR IGNORE INTO user_days(uid,day) VALUES(?,?)").bind(uid,day),
          ]);
        }
        return json({ok:true}); // never returns numbers: counter is private
      }catch(e){ return json({ok:true}) }
    }
    if (url.pathname === '/api/admin/stats') {
      const key=req.headers.get('x-admin-key')||'';
      if(!env.ADMIN_KEY || key!==env.ADMIN_KEY) return json({error:'unauthorized'},401);
      if(!(await statsInit(env))) return json({error:'stats db unavailable'},503);
      const day=baghdadDay();
      const one=async(sql,...a)=>{const r=await env.DB.prepare(sql).bind(...a).first();return r?Object.values(r)[0]:0};
      const all=async(sql,...a)=>(await env.DB.prepare(sql).bind(...a).all()).results||[];
      const dailyDl=await all("SELECT day,COUNT(*) n FROM dl_events WHERE day>=date(?,'-13 days') GROUP BY day",day);
      const dailyU=await all("SELECT day,COUNT(*) n FROM user_days WHERE day>=date(?,'-13 days') GROUP BY day",day);
      const days={}; dailyDl.forEach(r=>days[r.day]={day:r.day,downloads:r.n,users:0});
      dailyU.forEach(r=>{days[r.day]=days[r.day]||{day:r.day,downloads:0,users:0};days[r.day].users=r.n});
      return json({
        downloads:{
          dedupedTotal:await one("SELECT COUNT(*) FROM dl_events"),
          dedupedToday:await one("SELECT COUNT(*) FROM dl_events WHERE day=?",day),
          rawTotal:await one("SELECT COALESCE(SUM(n),0) FROM dl_raw"),
          byFile:await all("SELECT file,COUNT(*) n FROM dl_events GROUP BY file ORDER BY n DESC"),
        },
        users:{
          total:await one("SELECT COUNT(*) FROM users"),
          today:await one("SELECT COUNT(*) FROM user_days WHERE day=?",day),
          last7:await one("SELECT COUNT(DISTINCT uid) FROM user_days WHERE day>=date(?,'-6 days')",day),
          byVersion:await all("SELECT version,platform,COUNT(*) n FROM users GROUP BY version,platform ORDER BY n DESC"),
        },
        daily:Object.values(days).sort((a,b)=>b.day.localeCompare(a.day)),
      });
    }
    if (/^\/download\/[^/]+\.apk$/i.test(url.pathname) && req.method==='GET') {
      await countDownload(req,env,url.pathname.split('/').pop());
    }
    if (url.pathname === '/api/health') return json({ok:true,app:'flow',version:'1.17'});
    if (url.pathname === '/version.json' || url.pathname === '/api/version')
      return json({version:'1.17',forced:true,
        url:'https://flow.sejilli.workers.dev/download/flow-v1.17.apk',
        notes:'تصميم جديد فاخر: كحلي منتصف الليل وزجاجي ويا تدرّجات وردية ونيليّة'});
    if (url.pathname === '/api/yt') {
      const id = url.searchParams.get('id') || '';
      if(!/^[A-Za-z0-9_-]{11}$/.test(id)) return json({error:'bad id'},400);
      try{ return json(await ytExtract(id)) }catch(e){ return json({error:e.message},502) }
    }
    if (url.pathname === '/api/extract') {
      const target = safeUrl(url.searchParams.get('url')||'');
      if(!target) return json({error:'bad url'},400);
      try{
        const r = await fetch(target.toString(),{headers:{'User-Agent':UA_MOBILE,'Accept-Language':'ar,en'},redirect:'follow'});
        const html = await r.text();
        const out = parsePage(html,target.toString());
        if(!out.formats.length) return json({error:'no public video found in page (login/blocked?)'},404);
        return json(out);
      }catch(e){ return json({error:e.message},502) }
    }
    if (url.pathname === '/api/head') {
      const target = safeUrl(url.searchParams.get('url')||'');
      if(!target) return json({error:'bad url'},400);
      try{
        let r = await fetch(target.toString(),{headers:{'User-Agent':url.searchParams.get('ua')||'Mozilla/5.0','Range':'bytes=0-0'},redirect:'follow'});
        if(r.status===416 || (!r.ok && r.status!==206)){
          r = await fetch(target.toString(),{method:'HEAD',headers:{'User-Agent':'Mozilla/5.0'},redirect:'follow'});
        }
        const cr = r.headers.get('content-range')||'';
        const total = cr.includes('/') ? parseInt(cr.split('/')[1],10) : parseInt(r.headers.get('content-length')||'0',10);
        return json({size:total||0,mime:(r.headers.get('content-type')||'').split(';')[0]});
      }catch(e){ return json({error:e.message},502) }
    }
    if (url.pathname === '/api/hls') {
      // HLS playback proxy for web/iPhone: YouTube manifests are IP-bound to
      // the extracting server, so fetch + rewrite every playlist/segment URL
      // back through here (same egress IP). Playlists stay playlists.
      const target = safeUrl(url.searchParams.get('url')||'');
      if(!target) return json({error:'bad url'},400);
      try{
        const fh={'User-Agent':'Mozilla/5.0'};
        const range=req.headers.get('range'); if(range)fh['Range']=range;
        const r=await fetch(target.toString(),{headers:fh,redirect:'follow'});
        if(!r.ok&&r.status!==206) return new Response('upstream '+r.status,{status:r.status,headers:CORS});
        // Segment URLs (googlevideo /videoplayback) may also claim an
        // mpegurl content-type; only manifest paths are real playlists.
        const isPlaylist=/\/api\/manifest\/|\.m3u8$/i.test(target.pathname);
        if(!isPlaylist){
          const h=new Headers();
          for(const k of ['content-type','content-length','content-range','accept-ranges'])if(r.headers.get(k))h.set(k,r.headers.get(k));
          for(const [k,v] of Object.entries(CORS))h.set(k,v);
          h.set('Cache-Control','no-store');
          return new Response(r.body,{status:r.status,headers:h});
        }
        const text=await r.text();
        const wrap=u=>{try{return url.origin+'/api/hls?url='+encodeURIComponent(new URL(u,target).href)}catch(e){return u}};
        const out=text.split(/\r?\n/).map(l=>{
          if(l.startsWith('#'))return l.replace(/URI="([^"]+)"/g,(m,u)=>'URI="'+wrap(u)+'"');
          return l.trim()?wrap(l.trim()):l}).join('\n');
        return new Response(out,{headers:{'Content-Type':'application/vnd.apple.mpegurl','Cache-Control':'no-store',...CORS}});
      }catch(e){ return json({error:e.message},502) }
    }
    if (url.pathname === '/api/proxy') {
      const target = safeUrl(url.searchParams.get('url')||'');
      if(!target) return json({error:'bad url'},400);
      const ua=(url.searchParams.get('ua')||'').replace(/[\r\n]/g,'').slice(0,300);
      const headers={'User-Agent':ua||'Mozilla/5.0'};
      const range=req.headers.get('range'); if(range)headers['Range']=range;
      try{
        const r=await fetch(target.toString(),{headers,redirect:'follow'});
        const h=new Headers();
        for(const k of ['content-type','content-length','content-range','accept-ranges']){
          const v=r.headers.get(k); if(v)h.set(k,v);
        }
        for(const [k,v] of Object.entries(CORS))h.set(k,v);
        h.set('Cache-Control','no-store');
        return new Response(r.body,{status:r.status,headers:h});
      }catch(e){ return json({error:e.message},502) }
    }
    const r = await env.ASSETS.fetch(req);
    const h = new Headers(r.headers);
    for (const [k,v] of Object.entries(CORS)) h.set(k,v);
    if (url.pathname === '/' || url.pathname.endsWith('.html')) h.set('Cache-Control','no-cache');
    return new Response(r.body,{status:r.status,headers:h});
  }
};
