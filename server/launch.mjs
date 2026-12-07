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
        if (!out.write(chunk)) await new Promise((r) => out.once("drain", r));
      }
      await new Promise((r, j) => out.end((e) => (e ? j(e) : r())));
      if (!state.total) break;
    } catch (e) {
      // Slow internet drops: carry on from where it stopped. A wrong code doesn't get better.
      if (e.code >= 400 && e.code < 500) throw e;
      if (tries > 40) throw e;
      say("download stopped, going on:", e.message);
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
  return `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Kimem</title><style>
:root{--bg:#FAFAF8;--ink:#18181B;--ink2:#52525B;--line:#E4E4E7;--bad:#B42318}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.5 system-ui,-apple-system,"Noto Sans Ethiopic",sans-serif}
main{max-width:420px;margin:0 auto;padding:48px 20px}
h1{font-size:22px;font-weight:600;margin:0 0 8px}p{color:var(--ink2);margin:0 0 20px}
.langs{display:flex;gap:4px;margin-bottom:32px}.langs button{border:0;background:none;padding:6px 10px;border-radius:8px;color:var(--ink2);font:inherit;font-size:13px}
.langs button[aria-pressed=true]{background:#EFEFEC;color:var(--ink)}
input{width:100%;height:56px;border:1px solid var(--line);border-radius:12px;background:#fff;font:600 28px/1 ui-monospace,monospace;letter-spacing:.3em;text-align:center}
input:focus{outline:2px solid var(--ink);outline-offset:1px}
.go{margin-top:12px;width:100%;height:52px;border:0;border-radius:12px;background:var(--ink);color:#fff;font:inherit;font-weight:600}
.go:disabled{opacity:.4}.bad{color:var(--bad);margin-top:12px}
.bar{height:6px;background:var(--line);border-radius:3px;overflow:hidden;margin-top:8px}.bar i{display:block;height:100%;background:var(--ink);width:0}
</style></head><body><main>
<div class="langs" id="langs"></div>
<h1 data-t="title"></h1>
<div id="code"><p data-t="ask"></p>
<form id="f"><input id="c" inputmode="numeric" autocomplete="one-time-code" maxlength="6" pattern="[0-9]{6}" required>
<button class="go" id="go" data-t="start"></button></form><p class="bad" id="err" hidden></p></div>
<div id="busy" hidden><p id="msg"></p><div class="bar"><i id="bar"></i></div></div>
</main><script>
const T={en:{title:"Kimem on this tablet",ask:"Enter the 6-digit code from kimem.app: Settings, Kimem Box. The internet is needed this once.",start:"Start",download:"Downloading Kimem",unpack:"Unpacking",begin:"Starting Kimem",code:"That code didn't work. Make a new one on kimem.app.",tries:"Too many tries. Wait 10 minutes.",net:"No internet. Connect this tablet to the internet for this first setup.",other:"Something went wrong. Try again."},
am:{title:"Kimem በዚህ ታብሌት ላይ",ask:"ከkimem.app፣ ቅንብሮች፣ Kimem Box ላይ ያለውን ባለ 6 አሃዝ ኮድ ያስገቡ። ኢንተርኔት የሚያስፈልገው ለዚህ ጊዜ ብቻ ነው።",start:"ጀምር",download:"Kimem በመውረድ ላይ",unpack:"በመክፈት ላይ",begin:"Kimem በመጀመር ላይ",code:"ኮዱ አልሰራም። በkimem.app ላይ አዲስ ኮድ ይስሩ።",tries:"ብዙ ሙከራ ሆኗል። 10 ደቂቃ ይጠብቁ።",net:"ኢንተርኔት የለም። ለዚህ የመጀመሪያ ዝግጅት ታብሌቱን ከኢንተርኔት ጋር ያገናኙ።",other:"ችግር ተፈጥሯል። እንደገና ይሞክሩ።"},
om:{title:"Kimem tablet kana irratti",ask:"Koodii lakkoofsa 6 kimem.app irraa galchaa: Qindaa'ina, Kimem Box. Interneetiin yeroo kana qofa barbaachisa.",start:"Jalqabi",download:"Kimem buufamaa jira",unpack:"Banamaa jira",begin:"Kimem jalqabamaa jira",code:"Koodiin kun hin hojjenne. kimem.app irratti haaraa uumaa.",tries:"Yaaliin baay'ateera. Daqiiqaa 10 eegaa.",net:"Interneetiin hin jiru. Qophii jalqabaa kanaaf tablet kana interneetitti walqabsiisaa.",other:"Rakkoon uumame. Irra deebi'aa yaalaa."},
ti:{title:"Kimem ኣብዚ ታብሌት",ask:"ካብ kimem.app፣ ቅጥዕታት፣ Kimem Box ዘሎ 6 ኣሃዛት ዘለዎ ኮድ ኣእትዉ። ኢንተርነት ዘድሊ ነዚ ሕጂ ጥራይ እዩ።",start:"ጀምር",download:"Kimem ይወርድ ኣሎ",unpack:"ይኽፈት ኣሎ",begin:"Kimem ይጅምር ኣሎ",code:"እቲ ኮድ ኣይሰርሐን። ኣብ kimem.app ሓድሽ ስርሑ።",tries:"ብዙሕ ፈተነ ኮይኑ። 10 ደቒቕ ተጸበዩ።",net:"ኢንተርነት የለን። ነዚ ቀዳማይ ምድላው ነዚ ታብሌት ምስ ኢንተርነት ኣራኽብዎ።",other:"ጸገም ተፈጢሩ። ደጊምኩም ፈትኑ።"}};
const N={en:"English",am:"አማርኛ",om:"Oromoo",ti:"ትግርኛ"};
let L=localStorage.getItem("kimem.lang")||(navigator.language||"en").slice(0,2);if(!T[L])L="en";
const $=(i)=>document.getElementById(i);
function lang(l){L=l;try{localStorage.setItem("kimem.lang",l)}catch(e){}document.documentElement.lang=l;
document.querySelectorAll("[data-t]").forEach(e=>e.textContent=T[L][e.dataset.t]);
$("langs").innerHTML=Object.keys(N).map(k=>'<button type="button" aria-pressed="'+(k===L)+'" data-l="'+k+'">'+N[k]+'</button>').join("");}
$("langs").onclick=(e)=>{const l=e.target.dataset&&e.target.dataset.l;if(l)lang(l)};lang(L);
$("f").onsubmit=async(e)=>{e.preventDefault();$("go").disabled=true;
await fetch("/__kimem/setup",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({code:$("c").value})}).catch(()=>{});poll();};
async function poll(){let s;try{s=await (await fetch("/__kimem/state")).json()}catch(e){s=null}
if(!s||s.step==="start"||s.step==="ready"){$("code").hidden=true;$("busy").hidden=false;$("msg").textContent=T[L].begin;$("bar").style.width="100%";
const ok=await fetch("/box",{cache:"no-store"}).then(r=>r.ok&&!r.headers.get("x-kimem-setup")).catch(()=>false);if(ok){location.replace("/");return}setTimeout(poll,1500);return}
if(s.step==="code"){$("code").hidden=false;$("busy").hidden=true;$("go").disabled=false;$("err").hidden=!s.error;if(s.error)$("err").textContent=T[L][s.error]||T[L].other;return}
$("code").hidden=true;$("busy").hidden=false;$("msg").textContent=s.step==="unpack"?T[L].unpack:T[L].download+(s.total?" "+Math.floor(100*s.got/s.total)+"%":"");
$("bar").style.width=(s.step==="unpack"?100:s.total?100*s.got/s.total:5)+"%";setTimeout(poll,700)}
poll();
</script></body></html>`;
}

/** The setup page until Kimem is installed; resolves with the app's folder. */
function setup() {
  return new Promise((resolve) => {
    let running = false;
    const server = http.createServer(async (req, res) => {
      res.setHeader("Cache-Control", "no-store");
      res.setHeader("X-Kimem-Setup", "1");
      if (req.url === "/__kimem/state") return res.end(JSON.stringify(state));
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
  const want = String((await check?.json().catch(() => ({})))?.version ?? "").replace(/[^\w.-]/g, "");
  if (!check?.ok || !want) return say("update: kimem.app not reachable");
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
  // Keeps this version and the one before it; older ones go.
  for (const v of fs.readdirSync(APPS)) if (v !== want && v !== version && v !== "current") fs.rmSync(path.join(APPS, v), { recursive: true, force: true });
  say(`update: ${want} ready, starting again`);
  stopAll(0);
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
  keep("server", ["--max-old-space-size=512", path.join(app, "server.js")], {
    cwd: app,
    env: { PORT: String(PORT), HOSTNAME: "0.0.0.0", DATABASE_POOL_SIZE: "4" },
  }),
  keep("worker", [path.join(app, "box/worker.cjs")], { cwd: app, env: { PORT: String(PORT), KIMEM_UPDATE_FILE: UPDATE_FILE } }),
];
say(`kimem ${version} starting on ${PORT}`);
setInterval(() => void updates(), 30_000).unref();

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
