#!/usr/bin/env node
/**
 * Puts what "Kimem on this tablet" runs Kimem with inside the APK (never Kimem itself: the tablet
 * downloads that from kimem.app with its pairing code). The runtime is built by scripts/make-runtime.sh
 * and published as a release of this repo; checked against its sha256 here:
 *   app/runtime/jniLibs/arm64-v8a   node (libnode.so), its libraries and argon2
 *   app/runtime/assets/server       launch.mjs, db/db.mjs (server/ here) and PGlite
 * KIMEM_RUNTIME_FILE=/path/to.tar.gz uses a local copy instead of downloading it.
 */
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { cpSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const TAG = "node24.22.3-pglite0.6.1-r1";
const SHA256 = process.env.KIMEM_RUNTIME_SHA256 ?? "d72a9787efbd5bf7dafc47b2f6e9176554e78d521b2d09d96a073a4d8eaa5b95";
const URL = `https://github.com/yoni-crypto/kimem-tablet-android/releases/download/runtime-${TAG}/kimem-runtime-${TAG}.tar.gz`;
const root = dirname(dirname(fileURLToPath(import.meta.url)));
const out = join(root, "app/runtime");

const data = process.env.KIMEM_RUNTIME_FILE
  ? readFileSync(process.env.KIMEM_RUNTIME_FILE)
  : await (async () => {
      const res = await fetch(URL);
      if (!res.ok) throw new Error(`runtime ${TAG}: ${res.status} from ${URL}`);
      return Buffer.from(await res.arrayBuffer());
    })();
const sha = createHash("sha256").update(data).digest("hex");
if (sha !== SHA256) throw new Error(`runtime ${TAG} failed its check: sha256 ${sha}`);

rmSync(out, { recursive: true, force: true });
const tmp = join(root, "app/runtime.tmp");
rmSync(tmp, { recursive: true, force: true });
mkdirSync(tmp, { recursive: true });
writeFileSync(join(tmp, "rt.tar.gz"), data);
execFileSync("tar", ["-C", tmp, "-xzf", join(tmp, "rt.tar.gz")]);
mkdirSync(join(out, "assets/server/db/node_modules/@electric-sql"), { recursive: true });
renameSync(join(tmp, "jniLibs"), join(out, "jniLibs"));
renameSync(join(tmp, "pglite"), join(out, "assets/server/db/node_modules/@electric-sql/pglite"));
cpSync(join(root, "server"), join(out, "assets/server"), { recursive: true });
writeFileSync(join(out, "assets/server/RUNTIME"), `${TAG}\n`);
rmSync(tmp, { recursive: true, force: true });
console.log(`runtime ${TAG} inside the APK`);
