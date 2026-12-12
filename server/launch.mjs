// Kimem on an Android tablet (the APK carries Node, the database and this file; never Kimem itself).
//
// First start: a small page on the Kimem port asks for the 6-digit code from kimem.app (Settings →
// Kimem Box), downloads this release of Kimem with it (like a Kimem Box on a PC), unpacks it and pairs.
// Then, every start: the database (PGlite, db/db.mjs), migrations, the Kimem server and the box worker,
// each its own Node process, started again if one stops. The app's screen is http://127.0.0.1:PORT.
//
//   libnode.so launch.mjs   with KIMEM_HOME, KIMEM_PORT, KIMEM_CLOUD_URL, KIMEM_NATIVE_DIR
import { spawn } from "node:child_process";
import { randomBytes } from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import net from "node:net";
import path from "node:path";
import { pipeline } from "node:stream/promises";
import { Writable } from "node:stream";
import zlib from "node:zlib";

const H = path.dirname(new URL(import.meta.url).pathname);
const HOME = process.env.KIMEM_HOME ?? path.join(H, "..");
const DATA = path.join(HOME, "data");
const APPS = path.join(HOME, "app");
const PORT = Number(process.env.KIMEM_PORT ?? 3300);
const CLOUD = (process.env.KIMEM_CLOUD_URL ?? "https://kimem.app").replace(/\/+$/, "");
const DB_PORT = process.env.KIMEM_DB_PORT ?? "5544";
const node = process.execPath;
fs.mkdirSync(DATA, { recursive: true });
fs.mkdirSync(APPS, { recursive: true });

const say = (...a) => console.log(new Date().toISOString(), ...a);

// Node's own list of trusted certificates misses the chain kimem.app sends (Let's Encrypt's newer
// roots), so every call to kimem.app failed with "unable to get local issuer certificate" and the
// setup page said "No internet" on a working Wi-Fi (SM-T500, 7 Dec 2026). Trust what Android trusts
// too: here, and in Kimem's server and worker through NODE_EXTRA_CA_CERTS.
function androidCerts() {
  const out = [];
  for (const d of ["/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts"]) {
    let names = [];
    try {
      names = fs.readdirSync(d);
    } catch {
      continue;
    }
    for (const f of names) {
      try {
        const m = fs.readFileSync(path.join(d, f), "utf8").match(/-----BEGIN CERTIFICATE-----[\s\S]+?-----END CERTIFICATE-----/);
        if (m) out.push(m[0]);
      } catch {}
    }
  }
  return [...new Set(out)];
}
{
  const extra = androidCerts();
  if (extra.length) {
    const tls = process.getBuiltinModule("node:tls");
    try {
      tls.setDefaultCACertificates([...tls.getCACertificates("bundled"), ...extra]);
    } catch (e) {
      say("certificates:", e.message);
    }
    const file = path.join(DATA, "android-ca.pem");
    try {
      fs.writeFileSync(file, extra.join("\n") + "\n");
      process.env.NODE_EXTRA_CA_CERTS = file;
    } catch {}
  }
}
const read = (f) => {
  try {
    return fs.readFileSync(f, "utf8").trim();
  } catch {
    return "";
  }
};

/** This device's own secret between its server and its worker (made once). */
function secret() {
  const f = path.join(DATA, "secret");
  const s = read(f);
  if (s.length >= 32) return s;
  const n = randomBytes(24).toString("hex");
  fs.writeFileSync(f, n, { mode: 0o600 });
  return n;
}

/** The installed Kimem: app/<version>, named in app/current once it is fully unpacked. */
function installed() {
  const v = read(path.join(APPS, "current"));
  return v && fs.existsSync(path.join(APPS, v, "package.json")) ? path.join(APPS, v) : null;
}

// ---------------------------------------------------------------------------------------------------
// First start: the code, the download, unpacking.

const state = { step: "code", got: 0, total: 0, error: "" };

/**
 * Downloads this release of Kimem: with the pairing code the first time (`code=`), with the box's
 * token for updates. Resumes where a dropped download stopped.
 */
async function download(query, headers = {}, file = path.join(HOME, "download.tar.gz")) {
  const url = `${CLOUD}/api/box/image?os=android${query}`;
  const check = await fetch(`${url}&check=1`, { headers, signal: AbortSignal.timeout(30_000) });
  const info = await check.json().catch(() => ({}));
  if (!check.ok) throw Object.assign(new Error(info.error ?? `kimem.app said ${check.status}`), { code: check.status });
  const version = String(info.version ?? "").replace(/[^\w.-]/g, "") || "dev";
  // A download for another version (a release went out meanwhile) starts again.
  if (read(`${file}.version`) !== version) fs.rmSync(file, { force: true });
  fs.writeFileSync(`${file}.version`, version);
  state.total = info.bytes ?? 0;
  for (let tries = 0; ; tries++) {
    const have = fs.existsSync(file) ? fs.statSync(file).size : 0;
    state.got = have;
    if (state.total && have >= state.total) break;
    try {
      const res = await fetch(url, { headers: have ? { ...headers, Range: `bytes=${have}-` } : headers, signal: AbortSignal.timeout(10 * 60_000) });
      if (res.status === 416) break;
      if (!res.ok) {
        const j = await res.json().catch(() => ({}));
        throw Object.assign(new Error(j.error ?? `kimem.app said ${res.status}`), { code: res.status });
      }
      if (have && res.status !== 206) fs.rmSync(file, { force: true }); // no resume: from the start
      const out = fs.createWriteStream(file, { flags: res.status === 206 ? "a" : "w" });
      for await (const chunk of res.body) {
        state.got += chunk.length;
        state.retrying = false;
        if (!out.write(chunk)) await new Promise((r) => out.once("drain", r));
      }
      await new Promise((r, j) => out.end((e) => (e ? j(e) : r())));
      if (!state.total) break;
    } catch (e) {
      // Slow internet drops: carry on from where it stopped. A wrong code doesn't get better.
      if (e.code >= 400 && e.code < 500) throw e;
      if (tries > 40) throw e;
      say("download stopped, going on:", e.message);
      state.retrying = true;
      await new Promise((r) => setTimeout(r, Math.min(2000 * (tries + 1), 30_000)));
    }
  }
  return { file, version };
}

/** Unpacks a .tar.gz (ustar, GNU long names, pax names) into dir. Only files and folders. */
async function untar(file, dir) {
  fs.mkdirSync(dir, { recursive: true });
  const root = path.resolve(dir) + path.sep;
  let buf = Buffer.alloc(0);
  let cur = null; // { fd, left, pad } of the file being written, or a long name being read
  let longName = null;
  let paxPath = null;
  let done = false;
  const where = (name) => {
    const p = path.resolve(dir, name.replace(/^\.\//, ""));
    if (!p.startsWith(root) && p + path.sep !== root) throw new Error(`unsafe path in the download: ${name}`);
    return p;
  };
  const str = (b, a, n) => b.subarray(a, a + n).toString("utf8").replace(/\0.*$/s, "");
  const num = (b, a, n) => parseInt(str(b, a, n).trim() || "0", 8);
  const take = () => {
    for (;;) {
      if (done) return;
      if (cur) {
        const n = Math.min(cur.left, buf.length);
        if (cur.fd !== undefined) fs.writeSync(cur.fd, buf, 0, n);
        else cur.parts.push(buf.subarray(0, n));
        cur.left -= n;
        buf = buf.subarray(n);
        if (cur.left > 0) return;
        if (buf.length < cur.pad) return; // its padding comes with the next chunk
        buf = buf.subarray(cur.pad);
        if (cur.fd !== undefined) {
          fs.closeSync(cur.fd);
          if (cur.mode & 0o111) fs.chmodSync(cur.path, 0o755);
        } else cur.done(Buffer.concat(cur.parts));
        cur = null;
        continue;
      }
      if (buf.length < 512) return;
      const h = buf.subarray(0, 512);
      buf = buf.subarray(512);
      if (h.every((x) => x === 0)) {
        done = true;
        return;
      }
      const size = num(h, 124, 12);
      const type = String.fromCharCode(h[156] || 48);
      const prefix = str(h, 345, 155);
      let name = longName ?? paxPath ?? (prefix ? `${prefix}/${str(h, 0, 100)}` : str(h, 0, 100));
      const pad = (512 - (size % 512)) % 512;
      if (type === "L" || type === "x" || type === "g") {
        cur = {
          left: size,
          pad,
          parts: [],
          done: (b) => {
            if (type === "L") longName = b.toString("utf8").replace(/\0.*$/s, "");
            else if (type === "x") {
              const m = /\d+ path=([^\n]*)\n/.exec(b.toString("utf8"));
              if (m) paxPath = m[1];
            }
          },
        };
        continue;
      }
      longName = null;
      paxPath = null;
      if (type === "5") {
        fs.mkdirSync(where(name), { recursive: true });
        continue;
      }
      if (type === "0" || type === "7") {
        const p = where(name);
        fs.mkdirSync(path.dirname(p), { recursive: true });
        cur = { fd: fs.openSync(p, "w"), path: p, mode: num(h, 100, 8), left: size, pad };
        continue;
      }
      // Links and anything else: the bundle has none (deploy/box/bundle.sh checks); skip the data.
      cur = { left: size, pad, parts: [], done: () => {} };
    }
  };
  const sink = new Writable({
    write(chunk, _e, cb) {
      try {
        buf = buf.length ? Buffer.concat([buf, chunk]) : chunk;
        take();
        cb();
      } catch (e) {
        cb(e);
      }
    },
  });
  await pipeline(fs.createReadStream(file), zlib.createGunzip(), sink);
  if (cur?.fd !== undefined) fs.closeSync(cur.fd);
}

async function install(code) {
  try {
    state.error = "";
    state.step = "download";
    const { file, version } = await download(`&code=${code}`);
    state.step = "unpack";
    const dir = path.join(APPS, version);
    fs.rmSync(`${dir}.part`, { recursive: true, force: true });
    await untar(file, `${dir}.part`);
    if (!fs.existsSync(path.join(`${dir}.part`, "package.json"))) throw new Error("the download isn't Kimem");
    fs.rmSync(dir, { recursive: true, force: true });
    fs.renameSync(`${dir}.part`, dir);
    fs.writeFileSync(path.join(DATA, "pair-code"), code, { mode: 0o600 });
    fs.writeFileSync(path.join(APPS, "current"), version);
    fs.rmSync(file, { force: true });
    fs.rmSync(`${file}.version`, { force: true });
    state.step = "start";
    say(`installed Kimem ${version}`);
    return true;
  } catch (e) {
    say("setup failed:", e.message, e.cause?.code ?? "");
    state.step = "code";
    // "No internet" only when it really is the connection; a certificate problem isn't the Wi-Fi.
    const cert = /CERT|SSL|TLS/i.test(String(e.cause?.code ?? ""));
    state.error = e.code === 401 || e.code === 404 ? "code" : e.code === 429 ? "tries" : !cert && (e.cause || /fetch failed|timeout/i.test(e.message)) ? "net" : "other";
    state.detail = e.message;
    return false;
  }
}

function setupPage() {
  // The same look as the app's start page (assets/start): logo, Geist, the footer with the languages.
  return `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>Kimem</title><style>
@font-face{font-family:Geist;src:url(/__kimem/look/geist-latin.woff2) format("woff2");font-weight:100 900;font-display:swap}
@font-face{font-family:"Noto Ethiopic";src:url(/__kimem/look/noto-ethiopic.woff2) format("woff2");font-weight:100 900;font-display:swap}
:root{--surface:#fff;--surface-2:#f4f3f0;--ink:#181816;--ink-2:#3b3a36;--muted:#6f6d67;--faint:#9c9a93;--line:#e7e5e0;--line-strong:#d6d3cc;--accent:#1f6f54;--bad:#c03a1e;--bad-soft:#fbe7e1}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
html,body{margin:0;background:#fff;color:var(--ink)}
body{font:15px/1.45 Geist,"Noto Ethiopic",ui-sans-serif,system-ui,sans-serif;-webkit-font-smoothing:antialiased;min-height:100vh;min-height:100dvh;display:flex;flex-direction:column}
button,input{font:inherit;color:inherit}
.top{display:flex;align-items:center;height:64px;padding:0 20px}
.logo{display:inline-flex;align-items:flex-end;gap:3px;color:#14130f}.logo img{display:block;width:26px;height:auto}
.logo .word{display:block;height:19px;width:auto;margin-bottom:2px;fill:currentColor}
.sr{position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0 0 0 0);white-space:nowrap}
main{flex:1;width:100%;max-width:480px;margin:0 auto;padding:8px 16px 48px}
h1{font-size:22px;line-height:1.25;letter-spacing:-.02em;margin:8px 0 4px;font-weight:600}
.sub{color:var(--muted);margin:0 0 16px;font-size:14px}
.panel{background:var(--surface);border:1px solid var(--line);border-radius:12px;padding:16px}
input{width:100%;height:56px;padding:0 12px;border:1px solid var(--line-strong);border-radius:10px;background:var(--surface);font-size:26px;font-weight:600;letter-spacing:.3em;text-align:center;font-variant-numeric:tabular-nums}
input:focus{outline:2px solid var(--accent);outline-offset:-1px;border-color:transparent}
.btn{width:100%;height:48px;margin-top:12px;border:0;border-radius:10px;background:var(--ink);color:#fff;font-weight:600}
.btn:active{opacity:.85}.btn[disabled]{opacity:.4}
.err{margin:12px 0 0;padding:10px 12px;border-radius:10px;background:var(--bad-soft);color:var(--bad);font-size:14px}
.track{height:8px;border-radius:99px;background:var(--surface-2);overflow:hidden}
.track i{display:block;height:100%;width:0;background:var(--accent);border-radius:99px;transition:width .3s ease}
.track.wait i{width:30%;animation:slide 1.2s ease-in-out infinite}
@keyframes slide{from{transform:translateX(-100%)}to{transform:translateX(340%)}}
.ptext{display:flex;justify-content:space-between;gap:12px;margin:8px 0 0;font-size:14px;color:var(--ink-2);font-variant-numeric:tabular-nums}
.ptext b{font-weight:600;color:var(--ink)}
.steps{list-style:none;margin:16px 0 0;padding:0;display:grid;gap:8px;font-size:14px;color:var(--faint)}
.steps li{display:flex;align-items:center;gap:10px}
.steps li::before{content:"";flex:none;width:8px;height:8px;border-radius:50%;background:var(--line-strong)}
.steps li.now{color:var(--ink)}.steps li.now::before{background:var(--accent);box-shadow:0 0 0 4px #e5f1ec}
.steps li.done{color:var(--muted)}.steps li.done::before{background:var(--accent)}
.hint{color:var(--muted);font-size:13.5px;margin:16px 2px 0}
.foot{display:flex;flex-wrap:wrap;justify-content:center;column-gap:16px;padding:0 20px 24px;font-size:13px;color:var(--faint)}
.foot>span,.foot a{padding:8px 0}.foot a{color:inherit;text-decoration:none}
.langs{display:flex;flex-wrap:wrap;justify-content:center;column-gap:12px}
.langs button{border:0;background:none;padding:8px 0;font-size:13px;color:var(--faint)}
.langs button[aria-pressed=true]{color:var(--ink);font-weight:500}
</style></head><body>
<header class="top"><span class="logo"><img src="/__kimem/look/kimem-mark.webp" alt=""><span class="sr">Kimem</span>__WORD__</span></header>
<main>
<h1 data-t="title"></h1>
<div id="code"><p class="sub" data-t="ask"></p>
<form class="panel" id="f"><input id="c" inputmode="numeric" autocomplete="one-time-code" maxlength="6" pattern="[0-9]{6}" required aria-label="Code">
<button class="btn" id="go" data-t="start"></button><p class="err" id="err" hidden></p></form></div>
<div id="busy" hidden><p class="sub" data-t="once"></p>
<div class="panel"><div class="track" id="track"><i id="bar"></i></div><p class="ptext"><span id="msg"></span><b id="pct"></b></p>
<ul class="steps"><li id="s1" data-t="s1"></li><li id="s2" data-t="s2"></li><li id="s3" data-t="s3"></li></ul></div>
<p class="hint" data-t="keep"></p></div>
</main>
<footer class="foot"><span>© 2026 Kimem</span><a href="https://kimem.app/privacy" data-t="privacy"></a><a href="https://kimem.app/terms" data-t="terms"></a><span class="langs" id="langs"></span></footer>
<script>
const T={en:{lost:"Connection lost. Trying again…",title:"Setting up the Main",ask:"Enter the 6-digit code from kimem.app: Settings, Kimem Box. The internet is needed this once.",start:"Start",once:"Kimem is coming onto this device. This happens once.",s1:"Downloading Kimem",s2:"Unpacking",s3:"Starting Kimem",of:"{a} of {b} MB",wait:"Connecting…",keep:"Keep Kimem open and the device on charge. If the internet drops, it carries on by itself.",code:"That code didn't work. Make a new one on kimem.app.",tries:"Too many tries. Wait 10 minutes.",net:"No internet. Connect this device to the internet for this first setup.",other:"Something went wrong. Try again.",privacy:"Privacy",terms:"Terms"},
am:{lost:"ግንኙነቱ ተቋርጧል። እንደገና በመሞከር ላይ…",title:"ዋናውን በማዘጋጀት ላይ",ask:"ከkimem.app፣ ቅንብሮች፣ Kimem Box ላይ ያለውን ባለ 6 አሃዝ ኮድ ያስገቡ። ኢንተርኔት የሚያስፈልገው ለዚህ ጊዜ ብቻ ነው።",start:"ጀምር",once:"ቅመም ወደዚህ መሣሪያ እየገባ ነው። ይህ አንድ ጊዜ ብቻ ነው።",s1:"ቅመምን በማውረድ ላይ",s2:"በመክፈት ላይ",s3:"ቅመምን በመጀመር ላይ",of:"ከ{b} ሜባ {a}",wait:"በመገናኘት ላይ…",keep:"ቅመምን ክፍት ያድርጉ፣ መሣሪያውም ቻርጅ ላይ ይሁን። ኢንተርኔቱ ቢቋረጥ በራሱ ይቀጥላል።",code:"ኮዱ አልሰራም። በkimem.app ላይ አዲስ ኮድ ይስሩ።",tries:"ብዙ ሙከራ ሆኗል። 10 ደቂቃ ይጠብቁ።",net:"ኢንተርኔት የለም። ለዚህ የመጀመሪያ ዝግጅት መሣሪያውን ከኢንተርኔት ጋር ያገናኙ።",other:"ችግር ተፈጥሯል። እንደገና ይሞክሩ።",privacy:"ግላዊነት",terms:"ውሎች"},
om:{lost:"Walqunnaminni citeera. Irra deebi'ee yaalaa jira…",title:"Ijoo qopheessaa jira",ask:"Koodii lakkoofsa 6 kimem.app irraa galchaa: Qindaa'ina, Kimem Box. Interneetiin yeroo kana qofa barbaachisa.",start:"Jalqabi",once:"Kimem meeshaa kana irratti galaa jira. Kun al tokko qofa.",s1:"Kimem buusaa jira",s2:"Banaa jira",s3:"Kimem jalqabaa jira",of:"MB {b} keessaa {a}",wait:"Walqunnamaa jira…",keep:"Kimem banaa dhiisaa, meeshaan chaarjii irra haa jiraatu. Interneetiin yoo citee ofumaan itti fufa.",code:"Koodiin kun hin hojjenne. kimem.app irratti haaraa uumaa.",tries:"Yaaliin baay'ateera. Daqiiqaa 10 eegaa.",net:"Interneetiin hin jiru. Qophii jalqabaa kanaaf meeshaa kana interneetitti walqabsiisaa.",other:"Rakkoon uumame. Irra deebi'aa yaalaa.",privacy:"Dhuunfaa",terms:"Haalota"},
ti:{lost:"ርክብ ተቋሪጹ። እንደገና ይፍትን ኣሎ…",title:"ቀንዲ ይዳሎ ኣሎ",ask:"ካብ kimem.app፣ ቅጥዕታት፣ Kimem Box ዘሎ 6 ኣሃዛት ዘለዎ ኮድ ኣእትዉ። ኢንተርነት ዘድሊ ነዚ ሕጂ ጥራይ እዩ።",start:"ጀምር",once:"ቅመም ናብዚ መሳርሒ ይኣቱ ኣሎ። እዚ ሓንሳብ ጥራይ እዩ።",s1:"ቅመም ይወርድ ኣሎ",s2:"ይኽፈት ኣሎ",s3:"ቅመም ይጅምር ኣሎ",of:"ካብ {b} ሜባ {a}",wait:"ይራኸብ ኣሎ…",keep:"ቅመም ክፉት ግደፉ፣ መሳርሒውን ኣብ ቻርጅ ይኹን። ኢንተርነት እንተ ተቋሪጹ ባዕሉ ይቕጽል።",code:"እቲ ኮድ ኣይሰርሐን። ኣብ kimem.app ሓድሽ ስርሑ።",tries:"ብዙሕ ፈተነ ኮይኑ። 10 ደቒቕ ተጸበዩ።",net:"ኢንተርነት የለን። ነዚ ቀዳማይ ምድላው ነዚ መሳርሒ ምስ ኢንተርነት ኣራኽብዎ።",other:"ጸገም ተፈጢሩ። ደጊምኩም ፈትኑ።",privacy:"ብሕትነት",terms:"ውዕላት"}};
const N={en:"English",am:"አማርኛ",om:"Afaan Oromoo",ti:"ትግርኛ"};
let L=localStorage.getItem("kimem.lang")||(document.cookie.match(/kimem-lang=(\w+)/)||[])[1]||(navigator.language||"en").slice(0,2);if(!T[L])L="en";
const $=(i)=>document.getElementById(i);let last=null;
function lang(l){L=l;try{localStorage.setItem("kimem.lang",l)}catch(e){}document.documentElement.lang=l;
document.querySelectorAll("[data-t]").forEach(e=>e.textContent=T[L][e.dataset.t]);
$("langs").innerHTML=Object.keys(N).map(k=>'<button type="button" aria-pressed="'+(k===L)+'" data-l="'+k+'">'+N[k]+'</button>').join("");if(last)draw(last);}
$("langs").onclick=(e)=>{const l=e.target.dataset&&e.target.dataset.l;if(l)lang(l)};
$("f").onsubmit=async(e)=>{e.preventDefault();$("go").disabled=true;
await fetch("/__kimem/setup",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({code:$("c").value})}).catch(()=>{});poll();};
const mb=(n)=>(n/1e6).toFixed(1);
function steps(n){["s1","s2","s3"].forEach((id,i)=>{$(id).className=i+1<n?"done":i+1===n?"now":""})}
function draw(s){last=s;
if(s.step==="code"){$("code").hidden=false;$("busy").hidden=true;$("go").disabled=false;$("err").hidden=!s.error;if(s.error)$("err").textContent=T[L][s.error]||T[L].other;return}
$("code").hidden=true;$("busy").hidden=false;
const dl=s.step==="download",n=dl?1:s.step==="unpack"?2:3,known=dl&&s.total>0;steps(n);
$("track").classList.toggle("wait",dl?!known:n===3);
$("bar").style.width=dl?(known?(100*s.got/s.total).toFixed(1)+"%":""):n===2?"100%":"";
$("msg").textContent=dl&&s.retrying?T[L].lost:dl?(known?T[L].of.replace("{a}",mb(s.got)).replace("{b}",mb(s.total)):T[L].wait):T[L]["s"+n]+"…";
$("pct").textContent=known?Math.floor(100*s.got/s.total)+"%":"";}
async function poll(){let s;try{s=await (await fetch("/__kimem/state")).json()}catch(e){s=null}
if(!s||s.step==="start"||s.step==="ready"){draw({step:"start"});
const ok=await fetch("/box",{cache:"no-store"}).then(r=>r.ok&&!r.headers.get("x-kimem-setup")).catch(()=>false);if(ok){location.replace("/");return}setTimeout(poll,1500);return}
draw(s);setTimeout(poll,s.step==="code"?3000:700)}
lang(L);poll();
</script></body></html>`.replace("__WORD__", WORD);
}

const WORD = `<svg class="word" viewBox="0 0 23 7" shape-rendering="crispEdges" aria-hidden="true"><rect x="0" y="0" width="1" height="1"/><rect x="0" y="2" width="1" height="1"/><rect x="3" y="2" width="1" height="1"/><rect x="4" y="2" width="1" height="1"/><rect x="6" y="2" width="1" height="1"/><rect x="7" y="2" width="1" height="1"/><rect x="11" y="2" width="1" height="1"/><rect x="12" y="2" width="1" height="1"/><rect x="13" y="2" width="1" height="1"/><rect x="17" y="2" width="1" height="1"/><rect x="18" y="2" width="1" height="1"/><rect x="20" y="2" width="1" height="1"/><rect x="21" y="2" width="1" height="1"/><rect x="0" y="3" width="1" height="1"/><rect x="2" y="3" width="1" height="1"/><rect x="5" y="3" width="1" height="1"/><rect x="8" y="3" width="1" height="1"/><rect x="10" y="3" width="1" height="1"/><rect x="14" y="3" width="1" height="1"/><rect x="16" y="3" width="1" height="1"/><rect x="19" y="3" width="1" height="1"/><rect x="22" y="3" width="1" height="1"/><rect x="0" y="4" width="1" height="1"/><rect x="2" y="4" width="1" height="1"/><rect x="5" y="4" width="1" height="1"/><rect x="8" y="4" width="1" height="1"/><rect x="10" y="4" width="1" height="1"/><rect x="11" y="4" width="1" height="1"/><rect x="12" y="4" width="1" height="1"/><rect x="13" y="4" width="1" height="1"/><rect x="16" y="4" width="1" height="1"/><rect x="19" y="4" width="1" height="1"/><rect x="22" y="4" width="1" height="1"/><rect x="0" y="5" width="1" height="1"/><rect x="2" y="5" width="1" height="1"/><rect x="5" y="5" width="1" height="1"/><rect x="8" y="5" width="1" height="1"/><rect x="10" y="5" width="1" height="1"/><rect x="16" y="5" width="1" height="1"/><rect x="19" y="5" width="1" height="1"/><rect x="22" y="5" width="1" height="1"/><rect x="0" y="6" width="1" height="1"/><rect x="2" y="6" width="1" height="1"/><rect x="5" y="6" width="1" height="1"/><rect x="8" y="6" width="1" height="1"/><rect x="11" y="6" width="1" height="1"/><rect x="12" y="6" width="1" height="1"/><rect x="13" y="6" width="1" height="1"/><rect x="16" y="6" width="1" height="1"/><rect x="19" y="6" width="1" height="1"/><rect x="22" y="6" width="1" height="1"/></svg>`;

const LOOK = path.join(path.dirname(new URL(import.meta.url).pathname), "look");
const LOOK_TYPES = { ".webp": "image/webp", ".woff2": "font/woff2" };

function setup() {
  return new Promise((resolve) => {
    let running = false;
    const server = http.createServer(async (req, res) => {
      res.setHeader("Cache-Control", "no-store");
      res.setHeader("X-Kimem-Setup", "1");
      if (req.url === "/__kimem/state") return res.end(JSON.stringify(state));
      // The setup page's logo and fonts (server/look).
      if (req.url?.startsWith("/__kimem/look/")) {
        const name = path.basename(req.url.slice(14));
        const type = LOOK_TYPES[path.extname(name)];
        if (!type) return (res.statusCode = 404), res.end();
        return fs.readFile(path.join(LOOK, name), (err, data) => {
          if (err) return (res.statusCode = 404), res.end();
          res.setHeader("Content-Type", type);
          res.setHeader("Cache-Control", "max-age=86400");
          res.end(data);
        });
      }
      if (req.url === "/__kimem/setup" && req.method === "POST") {
        let body = "";
        for await (const c of req) body += c;
        const code = String(JSON.parse(body || "{}").code ?? "").replace(/\D/g, "");
        if (code.length !== 6) return res.end(JSON.stringify({ ok: false }));
        if (!running) {
          running = true;
          void install(code).then((ok) => {
            running = false;
            if (!ok) return;
            // The page keeps asking until Kimem itself answers on this port.
            server.close();
            server.closeAllConnections?.();
            resolve(installed());
          });
        }
        return res.end(JSON.stringify({ ok: true }));
      }
      res.setHeader("Content-Type", "text/html; charset=utf-8");
      res.end(setupPage());
    });
    server.listen(PORT, "0.0.0.0", () => say(`setup page on ${PORT}`));
  });
}

// ---------------------------------------------------------------------------------------------------
// Running Kimem.

/** A log file per part; an old one over 4 MB starts again (a tablet runs for months). */
function log(name) {
  const f = path.join(DATA, `${name}.log`);
  try {
    if (fs.statSync(f).size > 4 << 20) fs.renameSync(f, `${f}.old`);
  } catch {}
  return fs.openSync(f, "a");
}

const kids = new Set();
let stopping = false;
let env = {};

function run(name, args, opts = {}) {
  const fd = log(name);
  const p = spawn(node, args, { cwd: opts.cwd ?? H, env: { ...env, ...opts.env }, stdio: ["ignore", opts.pipe ? "pipe" : fd, fd] });
  if (opts.pipe) p.stdout.on("data", (d) => fs.writeSync(fd, d));
  p.on("exit", () => fs.closeSync(fd));
  return p;
}

/** Keeps one part running: started again after it stops (waiting longer each time it fails fast). */
function keep(name, args, opts) {
  let wait = 1000;
  let off = false;
  let cur = null;
  const start = () => {
    if (stopping || off) return;
    const t = Date.now();
    const p = run(name, args, opts);
    cur = p;
    kids.add(p);
    writePids();
    p.on("exit", (code, sig) => {
      kids.delete(p);
      writePids();
      if (stopping || off) return;
      say(`${name} stopped (${code ?? sig}); starting it again`);
      wait = Date.now() - t > 60_000 ? 1000 : Math.min(wait * 2, 30_000);
      setTimeout(start, wait);
    });
  };
  start();
  return {
    /** Stops it for good (an update); resolves once it has exited. */
    stop: () =>
      new Promise((resolve) => {
        off = true;
        if (!cur || cur.exitCode !== null || cur.signalCode !== null) return resolve();
        cur.once("exit", () => resolve());
        cur.kill("SIGTERM");
        setTimeout(() => cur.kill("SIGKILL"), 10_000).unref();
      }),
  };
}

function db() {
  return new Promise((resolve, reject) => {
    const p = run("db", [path.join(H, "db/db.mjs"), path.join(DATA, "pg"), DB_PORT], { pipe: true });
    kids.add(p);
    writePids();
    let up = false;
    p.stdout.on("data", (d) => {
      if (!up && String(d).includes("ready")) {
        up = true;
        resolve(p);
      }
    });
    p.on("exit", (code) => {
      kids.delete(p);
      if (!up) reject(new Error(`database didn't start (${code})`));
      else if (!stopping) {
        // Everything uses it: the app starts the whole thing again.
        say("database stopped; starting again");
        stopAll(75);
      }
    });
  });
}

// Migrations run once per version: a restart (or Android stopping the app) skips them, so starting is
// quicker and never needs the extra memory of one more node.
const migratedFile = path.join(DATA, "migrated");
function migrate(app, version) {
  if (fs.existsSync(migratedFile) && fs.readFileSync(migratedFile, "utf8").trim() === version) return Promise.resolve(false);
  return new Promise((resolve, reject) => {
    const p = run("migrate", [path.join(app, "box/migrate.cjs")], { cwd: app });
    p.on("exit", (code) => {
      if (code !== 0) return reject(new Error(`migrations failed (${code})`));
      try {
        fs.writeFileSync(migratedFile, version);
      } catch {}
      resolve(true);
    });
  });
}

/** Who runs now (this launcher and its parts), so the next start can stop what a killed app left. */
const pidFile = path.join(DATA, "pids");
function writePids() {
  try {
    fs.writeFileSync(pidFile, [process.pid, ...[...kids].map((k) => k.pid)].join("\n"));
  } catch {}
}

/**
 * One Kimem per tablet. Android kills an app's processes together, but a launcher that crashed leaves
 * its parts running: two databases on the same folder would break it, so they go first.
 */
async function stopLeftovers() {
  const pids = read(pidFile).split("\n").map(Number).filter((p) => p > 1 && p !== process.pid);
  let any = false;
  for (const pid of pids) {
    const cmd = read(`/proc/${pid}/cmdline`).replace(/\0/g, " ");
    if (!cmd.includes(H) && !cmd.includes(HOME)) continue; // gone, or someone else's now
    try {
      process.kill(pid, "SIGKILL");
      any = true;
      say(`stopped a leftover process ${pid}`);
    } catch {}
  }
  if (any) await new Promise((r) => setTimeout(r, 1000));
}

// ---------------------------------------------------------------------------------------------------
// Updates, like a Kimem Box on Windows: "Update now" on kimem.app (the worker writes UPDATE_FILE), and
// by itself at night (3 to 5 in the morning). The new version downloads while this one keeps running;
// then the server and worker stop, migrations run, and the launcher exits so the app starts it again
// on the new version. A failed download or migration leaves the old version running.

const UPDATE_FILE = path.join(DATA, "update-now");
const RESULT_FILE = path.join(DATA, "update-result.json");
const PREPARED_FILE = path.join(DATA, "update-ready");
let updating = false;

function result(version, ok, why = "", detail = "") {
  const d = String(detail).replace(/[^\x20-\x7E]/g, " ").replace(/\s+/g, " ").trim().slice(-300);
  try {
    fs.writeFileSync(RESULT_FILE, JSON.stringify({ at: new Date().toISOString(), version, ok, why, detail: d }));
  } catch {}
}

/** One value from the database (the box's token): Postgres' simple query, no client library here. */
function queryOne(sqlText) {
  return new Promise((resolve, reject) => {
    const sock = net.connect(Number(DB_PORT), "127.0.0.1");
    const params = Buffer.from("user\0postgres\0database\0postgres\0\0");
    const start = Buffer.alloc(8);
    start.writeInt32BE(8 + params.length);
    start.writeInt32BE(196608, 4);
    sock.write(Buffer.concat([start, params]));
    let buf = Buffer.alloc(0);
    let value = null;
    let asked = false;
    const done = (err, v) => {
      sock.end(Buffer.from([0x58, 0, 0, 0, 4]));
      sock.destroy();
      err ? reject(err) : resolve(v);
    };
    sock.setTimeout(15_000, () => done(new Error("database didn't answer")));
    sock.on("error", (e) => done(e));
    sock.on("data", (d) => {
      buf = Buffer.concat([buf, d]);
      while (buf.length >= 5) {
        const type = String.fromCharCode(buf[0]);
        const len = buf.readInt32BE(1);
        if (buf.length < 1 + len) return;
        const body = buf.subarray(5, 1 + len);
        buf = buf.subarray(1 + len);
        if (type === "E") return done(new Error(body.toString("utf8").replace(/\0/g, " ").trim()));
        if (type === "D" && body.readInt16BE(0) > 0) {
          const n = body.readInt32BE(2);
          value = n < 0 ? null : body.subarray(6, 6 + n).toString("utf8");
        }
        if (type === "Z") {
          if (asked) return done(null, value);
          asked = true;
          const q = Buffer.from(`${sqlText}\0`);
          const h = Buffer.alloc(5);
          h[0] = 0x51;
          h.writeInt32BE(4 + q.length, 1);
          sock.write(Buffer.concat([h, q]));
        }
      }
    });
  });
}

let lastNight = "";
async function updates() {
  if (updating || stopping) return;
  const asked = fs.existsSync(UPDATE_FILE);
  const now = new Date();
  const night = now.getHours() >= 3 && now.getHours() < 5 && lastNight !== now.toDateString();
  if (!asked && !night) return;
  if (night) lastNight = now.toDateString();
  updating = true;
  try {
    await update(asked);
  } catch (e) {
    say("update:", e.message);
  } finally {
    fs.rmSync(UPDATE_FILE, { force: true });
    updating = false;
  }
}

async function update(asked) {
  const token = await queryOne("select token from kimem_node").catch(() => null);
  if (!token) return say("update: not paired yet");
  const headers = { Authorization: `Bearer ${token}` };
  const check = await fetch(`${CLOUD}/api/box/image?os=android&check=1`, { headers, signal: AbortSignal.timeout(30_000) }).catch(() => null);
  let want = String((await check?.json().catch(() => ({})))?.version ?? "").replace(/[^\w.-]/g, "");
  // No internet: the version downloaded ahead of time (prepare below) is put in place all the same.
  if (!check?.ok || !want) {
    const ready = prepared();
    if (!ready) return say("update: kimem.app not reachable, nothing downloaded ahead");
    say(`update: kimem.app not reachable, using ${ready} downloaded ahead`);
    want = ready;
  }
  if (want === version) return asked && say(`update: already on ${version}`);
  // A version that failed here is tried again only when asked ("Try again" on kimem.app), not nightly.
  const last = (() => {
    try {
      return JSON.parse(read(RESULT_FILE));
    } catch {
      return null;
    }
  })();
  if (!asked && last && last.version === want && !last.ok && last.why !== "download") return say(`update: ${want} failed before; waiting for "Try again"`);
  // The download and the unpacked copy need room next to the running version (about 30 + 140 MB).
  const free = (() => {
    try {
      const st = fs.statfsSync(HOME);
      return st.bavail * st.bsize;
    } catch {
      return Infinity;
    }
  })();
  if (free < 400 << 20) {
    result(want, false, "space", `${Math.round(free / 1048576)} MB free`);
    return say(`update: only ${Math.round(free / 1048576)} MB free, staying on ${version}`);
  }
  say(`update: ${version} -> ${want}${asked ? " (asked on kimem.app)" : ""}`);
  const dir = path.join(APPS, want);
  // Downloaded ahead already: straight to putting it in place.
  if (prepared() !== want)
  try {
    const { file } = await download("", headers, path.join(HOME, "update.tar.gz"));
    fs.rmSync(`${dir}.part`, { recursive: true, force: true });
    await untar(file, `${dir}.part`);
    if (!fs.existsSync(path.join(`${dir}.part`, "package.json"))) throw new Error("the download isn't Kimem");
    fs.rmSync(dir, { recursive: true, force: true });
    fs.renameSync(`${dir}.part`, dir);
    fs.rmSync(file, { force: true });
    fs.rmSync(`${file}.version`, { force: true });
  } catch (e) {
    fs.rmSync(`${dir}.part`, { recursive: true, force: true });
    result(want, false, "download", e.message);
    return say("update: download failed, staying on", version, e.message);
  }
  // Nobody may write while the database changes shape.
  await Promise.all(parts.map((p) => p.stop()));
  try {
    await migrate(dir, want);
  } catch (e) {
    result(want, false, "migrate", read(path.join(DATA, "migrate.log")).slice(-300));
    say("update: migrations failed, back to", version);
    return stopAll(0);
  }
  fs.writeFileSync(path.join(APPS, "current"), want);
  fs.writeFileSync(path.join(DATA, "updated-from"), version);
  result(want, true);
  fs.rmSync(PREPARED_FILE, { force: true });
  // Keeps this version and the one before it; older ones go.
  for (const v of fs.readdirSync(APPS)) if (v !== want && v !== version && v !== "current") fs.rmSync(path.join(APPS, v), { recursive: true, force: true });
  say(`update: ${want} ready, starting again`);
  stopAll(0);
}

/** A newer version already downloaded and unpacked (by prepare), or null. */
function prepared() {
  const v = read(PREPARED_FILE).replace(/[^\w.-]/g, "");
  return v && v > version && fs.existsSync(path.join(APPS, v, "package.json")) ? v : null;
}

/**
 * Downloads a new version as soon as kimem.app has it, without putting it in place, so "Update now"
 * and the night update work even when the internet is down at that moment (12 Dec, Goro).
 */
async function prepare() {
  if (updating || stopping) return;
  const token = await queryOne("select token from kimem_node").catch(() => null);
  if (!token) return;
  const headers = { Authorization: `Bearer ${token}` };
  const check = await fetch(`${CLOUD}/api/box/image?os=android&check=1`, { headers, signal: AbortSignal.timeout(30_000) }).catch(() => null);
  const want = String((await check?.json().catch(() => ({})))?.version ?? "").replace(/[^\w.-]/g, "");
  if (!check?.ok || !want || want <= version || prepared() === want) return;
  const free = (() => {
    try {
      const st = fs.statfsSync(HOME);
      return st.bavail * st.bsize;
    } catch {
      return Infinity;
    }
  })();
  if (free < 400 << 20) return;
  updating = true;
  const dir = path.join(APPS, want);
  try {
    say(`update: downloading ${want} ahead`);
    const { file } = await download("", headers, path.join(HOME, "update.tar.gz"));
    fs.rmSync(`${dir}.part`, { recursive: true, force: true });
    await untar(file, `${dir}.part`);
    if (!fs.existsSync(path.join(`${dir}.part`, "package.json"))) throw new Error("the download isn't Kimem");
    fs.rmSync(dir, { recursive: true, force: true });
    fs.renameSync(`${dir}.part`, dir);
    fs.rmSync(file, { force: true });
    fs.rmSync(`${file}.version`, { force: true });
    // Only the newest one downloaded ahead is kept.
    const old = read(PREPARED_FILE).replace(/[^\w.-]/g, "");
    if (old && old !== want && old !== version) fs.rmSync(path.join(APPS, old), { recursive: true, force: true });
    fs.writeFileSync(PREPARED_FILE, want);
    say(`update: ${want} ready for "Update now"`);
  } catch (e) {
    fs.rmSync(`${dir}.part`, { recursive: true, force: true });
    say("update: downloading ahead stopped:", e.message);
  } finally {
    updating = false;
  }
}

function stopAll(code) {
  stopping = true;
  for (const p of kids) p.kill("SIGTERM");
  setTimeout(() => process.exit(code), 3000).unref();
  if (!kids.size) process.exit(code);
  let left = kids.size;
  for (const p of kids)
    p.on("exit", () => {
      if (--left === 0) process.exit(code);
    });
}
process.on("SIGTERM", () => stopAll(0));
process.on("SIGINT", () => stopAll(0));

await stopLeftovers();
writePids();
const app = installed() ?? (await setup());
const version = path.basename(app);
const code = read(path.join(DATA, "pair-code"));
env = {
  ...process.env,
  DATABASE_URL: `postgres://postgres@127.0.0.1:${DB_PORT}/postgres`,
  KIMEM_BOX_SECRET: secret(),
  KIMEM_CLOUD_URL: CLOUD,
  APP_URL: CLOUD,
  KIMEM_MODE: "box",
  // The box pages say "the Main" and "Wi-Fi" here, not "the box" and "router" (src/app/box/page.tsx).
  KIMEM_DEVICE: "android",
  KIMEM_TICK: "off",
  KIMEM_VERSION: version,
  NODE_ENV: "production",
  ...(code ? { KIMEM_PAIR_CODE: code } : {}),
};
const t0 = Date.now();
try {
  await db();
  say(`database up in ${Date.now() - t0} ms`);
  if (await migrate(app, version)) say(`migrations done in ${Date.now() - t0} ms`);
} catch (e) {
  say(String(e?.message ?? e));
  stopAll(1);
  await new Promise(() => {});
}
const parts = [
  // Small young-generation blocks (V8's default is 16 MB each, three of them): 30-40 MB less on a phone
// where Android closes Kimem when memory runs short (the A32's log), for slightly more frequent tiny GCs.
  keep("server", ["--max-old-space-size=512", "--max-semi-space-size=4", path.join(app, "server.js")], {
    cwd: app,
    env: { PORT: String(PORT), HOSTNAME: "0.0.0.0", DATABASE_POOL_SIZE: "4" },
  }),
  keep("worker", [path.join(app, "box/worker.cjs")], { cwd: app, env: { PORT: String(PORT), KIMEM_UPDATE_FILE: UPDATE_FILE } }),
];
say(`kimem ${version} starting on ${PORT}`);
setInterval(() => void updates(), 30_000).unref();
// A new version is looked for every 10 minutes (one small request) and downloaded once.
setTimeout(() => void prepare(), 120_000).unref();
setInterval(() => void prepare(), 600_000).unref();

// Just updated: the new version must answer within 3 minutes, or the one before it comes back.
const from = read(path.join(DATA, "updated-from"));
if (from && from !== version && fs.existsSync(path.join(APPS, from, "package.json"))) {
  const until = Date.now() + 180_000;
  for (;;) {
    const ok = await fetch(`http://127.0.0.1:${PORT}/api/ready`, { signal: AbortSignal.timeout(5000) }).then((r) => r.ok).catch(() => false);
    if (ok) {
      fs.rmSync(path.join(DATA, "updated-from"), { force: true });
      say(`update: ${version} is up`);
      break;
    }
    if (Date.now() > until) {
      result(version, false, "start", read(path.join(DATA, "server.log")).slice(-300));
      fs.writeFileSync(path.join(APPS, "current"), from);
      fs.rmSync(path.join(DATA, "updated-from"), { force: true });
      say(`update: ${version} didn't start, back to ${from}`);
      stopAll(0);
      break;
    }
    await new Promise((r) => setTimeout(r, 3000));
  }
} else fs.rmSync(path.join(DATA, "updated-from"), { force: true });

// Removed on kimem.app (Settings → Kimem Box → Remove): a tablet has no terminal for
// "kimem-box reset", so it does that itself and shows the 6-digit code page again. The old database
// is kept aside (pg-removed) in case something on it never reached kimem.app; the one before goes.
let removedSeen = 0;
setInterval(async () => {
  if (stopping) return;
  const s = await fetch(`http://127.0.0.1:${PORT}/api/box/local/status`, { signal: AbortSignal.timeout(5000) })
    .then((r) => (r.ok ? r.json() : null))
    .catch(() => null);
  removedSeen = s?.mode === "retired" ? removedSeen + 1 : 0;
  // Stopped (or removed) before the first copy finished: nothing on it to keep, so right away.
  if (removedSeen < (s?.ready ? 4 : 1)) return;
  say(`removed on kimem.app${s.pending ? ` (${s.pending} changes never sent)` : ""}: back to the code page`);
  stopping = true;
  await Promise.all(parts.map((p) => p.stop()));
  for (const p of kids) p.kill("SIGTERM");
  await new Promise((r) => setTimeout(r, 2000));
  fs.rmSync(path.join(DATA, "pg-removed"), { recursive: true, force: true });
  try {
    fs.renameSync(path.join(DATA, "pg"), path.join(DATA, "pg-removed"));
  } catch {}
  for (const f of ["pair-code", "secret", "migrated", "updated-from"]) fs.rmSync(path.join(DATA, f), { force: true });
  fs.rmSync(path.join(APPS, "current"), { force: true });
  process.exit(0);
}, 15_000).unref();

// Room on the tablet: only this version and (just after an update) the one before it stay; a version
// that failed and half-done downloads go.
if (!stopping) {
  const keepToo = read(path.join(DATA, "updated-from"));
  for (const v of fs.readdirSync(APPS)) if (v !== version && v !== keepToo && v !== "current") fs.rmSync(path.join(APPS, v), { recursive: true, force: true });
  fs.rmSync(path.join(HOME, "update.tar.gz"), { force: true });
  fs.rmSync(path.join(HOME, "update.tar.gz.version"), { force: true });
}
