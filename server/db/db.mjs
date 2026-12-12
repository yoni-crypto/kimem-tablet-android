// Kimem's database on a tablet: PGlite (Postgres in WebAssembly) behind a small Postgres wire server,
// so the unchanged Kimem server and box worker connect to it like to any Postgres.
//
// PGlite is one Postgres session shared by every client connection. To keep clients apart:
//  - a client's messages run as whole requests (up to Sync, Flush or a simple Query), never split;
//  - each client's "unnamed" prepared statement gets a private name, so a request from another client
//    between its Parse and its Bind can't replace it;
//  - a client inside a transaction goes first while it keeps talking; if it goes quiet (it's waiting
//    on another of its own connections) the others go on, so nothing can wait forever;
//  - NOTIFY messages go to the clients that LISTEN on that channel (the box worker wakes on them).
//   node db.mjs <dataDir> [port]
import net from "node:net";
import { PGlite } from "@electric-sql/pglite";

const dir = process.argv[2] ?? "./data";
const port = Number(process.argv[3] ?? 5544);
const DEBUG = !!process.env.KDEBUG;
const t0 = Date.now();
// PGlite's own start settings, plus less memory than a server's Postgres: a tablet shares 3-4 GB with
// everything else and Android stops the app when memory runs out (the restaurant's data is ~100 MB).
const db = await PGlite.create(dir, {
  startParams: [
    ...["--single", "-F", "-O", "-j", "-c", "search_path=public", "-c", "exit_on_error=false", "-c", "log_checkpoints=false"],
    ...["-c", "max_worker_processes=0", "-c", "max_parallel_workers=0", "-c", "max_parallel_workers_per_gather=0"],
    ...["-c", "io_method=sync", "-c", "max_parallel_maintenance_workers=0"],
    ...["-c", "shared_buffers=32MB", "-c", "work_mem=2MB", "-c", "maintenance_work_mem=16MB", "-c", "temp_buffers=2MB"],
  ],
});

const conns = new Set();
const queue = []; // { conn, msg, startup, flush, closes }
let owner = null; // the client in a transaction
let ownerIdle = 0; // when its last request finished
let running = false;
let nextId = 1;
const GRACE_MS = 250;
const SYNC = Buffer.from([0x53, 0, 0, 0, 4]);

function* frameTypes(b) {
  let i = 0;
  while (i + 5 <= b.length) {
    yield String.fromCharCode(b[i]);
    i += 1 + b.readInt32BE(i + 1);
  }
}

function msg(type, body) {
  const head = Buffer.alloc(5);
  head[0] = type.charCodeAt(0);
  head.writeInt32BE(body.length + 4, 1);
  return Buffer.concat([head, body]);
}
const cstr = (s) => Buffer.concat([Buffer.from(s, "utf8"), Buffer.from([0])]);
function readCstr(b, at) {
  const end = b.indexOf(0, at);
  return [b.subarray(at, end).toString("utf8"), end + 1];
}

/** Gives the client's unnamed statement a private name (and closes the old one before a new Parse). */
function rename(conn, type, data) {
  const body = data.subarray(5);
  const own = `__k${conn.id}`;
  if (type === "P") {
    const [name, at] = readCstr(body, 0);
    if (name !== "") return { out: [data] };
    // Close first: a named statement can't be parsed twice (the unnamed one just gets replaced).
    return { out: [msg("C", Buffer.concat([Buffer.from("S"), cstr(own)])), msg("P", Buffer.concat([cstr(own), body.subarray(at)]))], closes: 1 };
  }
  if (type === "B") {
    const [portal, a1] = readCstr(body, 0);
    const [stmt, a2] = readCstr(body, a1);
    if (stmt !== "") return { out: [data] };
    return { out: [msg("B", Buffer.concat([cstr(portal), cstr(own), body.subarray(a2)]))] };
  }
  if ((type === "D" || type === "C") && body[0] === 0x53 /* S */) {
    const [name] = readCstr(body, 1);
    if (name !== "") return { out: [data] };
    return { out: [msg(type, Buffer.concat([Buffer.from("S"), cstr(own)]))] };
  }
  return { out: [data] };
}

function frames(conn) {
  const out = [];
  for (;;) {
    const b = conn.buf;
    if (!conn.started) {
      if (b.length < 8) break;
      const len = b.readInt32BE(0);
      const code = b.readInt32BE(4);
      if (len === 8 && (code === 80877103 || code === 80877104)) {
        conn.buf = b.subarray(8);
        conn.sock.write("N"); // no SSL / GSS: a plain connection on 127.0.0.1
        continue;
      }
      if (len === 16 && code === 80877102) {
        conn.buf = b.subarray(16); // cancel: not supported
        continue;
      }
      if (b.length < len) break;
      out.push({ startup: true, data: b.subarray(0, len) });
      conn.buf = b.subarray(len);
      conn.started = true;
      continue;
    }
    if (b.length < 5) break;
    const len = 1 + b.readInt32BE(1);
    if (b.length < len) break;
    out.push({ type: String.fromCharCode(b[0]), data: b.subarray(0, len) });
    conn.buf = b.subarray(len);
  }
  return out;
}

function onData(conn, chunk) {
  conn.buf = conn.buf.length ? Buffer.concat([conn.buf, chunk]) : Buffer.from(chunk);
  for (const f of frames(conn)) {
    if (f.startup) {
      queue.push({ conn, msg: Buffer.from(f.data), startup: true });
      continue;
    }
    if (f.type === "X") {
      conn.sock.end();
      continue;
    }
    const r = rename(conn, f.type, Buffer.from(f.data));
    conn.batch.push(...r.out);
    conn.closes += r.closes ?? 0;
    // A request ends with Sync (extended protocol), Flush, or is one simple Query.
    if (f.type === "S" || f.type === "Q" || f.type === "H" || f.type === "c" || f.type === "f") {
      const m = Buffer.concat(conn.batch);
      queue.push({ conn, msg: m, flush: f.type === "H", closes: conn.closes });
      conn.batch = [];
      conn.closes = 0;
      watchListen(conn, m);
    }
  }
  pump();
}

/** LISTEN / UNLISTEN in the request's text: who gets which notifications. */
function watchListen(conn, m) {
  const text = m.toString("latin1");
  for (const x of text.matchAll(/\b(un)?listen\s+"?([A-Za-z0-9_]+|\*)"?/gi)) {
    if (x[1]) x[2] === "*" ? conn.listens.clear() : conn.listens.delete(x[2]);
    else conn.listens.add(x[2]);
  }
}

/** The answer as the client expects it: our extra CloseComplete / ReadyForQuery out, notifications routed. */
function deliver(job, out, guest = false) {
  const keep = [];
  const ms = [];
  let i = 0;
  while (i + 5 <= out.length) {
    const len = 1 + out.readInt32BE(i + 1);
    ms.push(out.subarray(i, i + len));
    i += len;
  }
  let closes = job.closes ?? 0;
  let lastZ = -1;
  if (job.flush) for (let k = ms.length - 1; k >= 0; k--) if (ms[k][0] === 0x5a) { lastZ = k; break; }
  for (let k = 0; k < ms.length; k++) {
    const m = ms[k];
    if (k === lastZ) continue; // the Sync we added after a Flush
    if (m[0] === 0x33 /* 3 */ && closes > 0 && ms[k + 1]?.[0] === 0x31 /* 1 */) {
      closes--; // the Close we added before a Parse
      continue;
    }
    if (m[0] === 0x41 /* A: NotificationResponse */) {
      const s = m.subarray(9);
      const channel = s.subarray(0, s.indexOf(0)).toString("utf8");
      for (const c of conns) if (c.listens.has(channel) && !c.sock.destroyed) c.sock.write(m);
      continue;
    }
    // Ran inside another client's open transaction (see pump): to this client the session is idle,
    // as it would be on its own connection. Told "in a transaction", the Kimem server's driver
    // refuses the answer (UNSAFE_TRANSACTION: the barman's Accept at Goro, 12 Dec).
    if (guest && m[0] === 0x5a && m.length === 6 && m[5] === 0x54 /* T */) {
      keep.push(Buffer.from([0x5a, 0, 0, 0, 5, 0x49 /* I */]));
      continue;
    }
    keep.push(m);
  }
  if (i < out.length) keep.push(out.subarray(i));
  if (keep.length && !job.conn.sock.destroyed) job.conn.sock.write(Buffer.concat(keep));
}

/** A client's request that begins a transaction (postgres.js sends "begin" as a simple query). */
function opensTransaction(job) {
  if (job.startup || job.msg[0] !== 0x51 /* Q */) return false;
  const text = job.msg.subarray(5, 40).toString("utf8").trimStart().toLowerCase();
  return text.startsWith("begin") || text.startsWith("start transaction");
}

let retry = null;
async function pump() {
  if (running) return;
  running = true;
  try {
    while (queue.length) {
      let k = 0;
      if (owner) {
        k = queue.findIndex((q) => q.conn === owner);
        if (k < 0) {
          const wait = GRACE_MS - (Date.now() - ownerIdle);
          if (wait > 0) {
            // The client in a transaction usually sends its next statement right away.
            retry ??= setTimeout(() => ((retry = null), pump()), wait);
            break;
          }
          // It went quiet (waiting on one of its own other connections): the others go on inside its
          // open transaction, but nobody starts a transaction of their own in there. Two
          // transactions merged into one made one's error undo the other's work.
          k = queue.findIndex((q) => !opensTransaction(q));
          if (k < 0) {
            retry ??= setTimeout(() => ((retry = null), pump()), 20);
            break;
          }
        }
      }
      const job = queue.splice(k, 1)[0];
      if (job.conn.sock.destroyed) continue;
      const parts = [];
      try {
        // PGlite answers only at a Sync: after a Flush, add one (dropped from the answer).
        await db.execProtocolRawStream(job.flush ? Buffer.concat([job.msg, SYNC]) : job.msg, { onRawData: (d) => parts.push(Buffer.from(d)) });
      } catch (e) {
        console.error("query failed:", e?.message ?? e);
      }
      const out = Buffer.concat(parts);
      if (DEBUG) console.error(`#${job.conn.id} in[${[...frameTypes(job.msg)].join("")}] out[${[...frameTypes(out)].join("")}]`);
      deliver(job, out, !!owner && owner !== job.conn);
      // A new connection starting up changes nothing: it used to clear the owner mid-transaction,
      // and the next guest then saw "in a transaction" and rolled the owner's work back.
      if (job.startup) continue;
      if (db.isInTransaction()) {
        if (owner !== job.conn && owner) console.error(`client #${job.conn.id} ran inside client #${owner.id}'s transaction`);
        owner = owner ?? job.conn;
        ownerIdle = Date.now();
      } else owner = null;
    }
  } finally {
    running = false;
  }
}

async function gone(conn) {
  conns.delete(conn);
  for (let i = queue.length - 1; i >= 0; i--) if (queue[i].conn === conn) queue.splice(i, 1);
  while (running) await new Promise((r) => setTimeout(r, 5));
  if (owner === conn) {
    // The client went away inside a transaction: undo it so the others can go on.
    if (db.isInTransaction()) await db.exec("rollback").catch(() => {});
    owner = null;
  }
  await db.exec(`deallocate "__k${conn.id}"`).catch(() => {});
  pump();
}

const server = net.createServer((sock) => {
  sock.setNoDelay(true);
  const conn = { id: nextId++, sock, buf: Buffer.alloc(0), batch: [], closes: 0, started: false, listens: new Set() };
  conns.add(conn);
  sock.on("data", (d) => onData(conn, d));
  sock.on("close", () => void gone(conn));
  sock.on("error", () => {});
});
server.listen(port, "127.0.0.1", () => console.log(`db ready on ${port} in ${Date.now() - t0} ms`));

const stop = async () => {
  server.close();
  await db.close().catch(() => {});
  process.exit(0);
};
process.on("SIGINT", stop);
process.on("SIGTERM", stop);
