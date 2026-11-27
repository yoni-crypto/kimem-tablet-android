#!/usr/bin/env node
/**
 * Puts the newest Kimem web app inside the APK: downloads the signed bundle from kimem.app, checks its
 * sha256 and Ed25519 signature (the same public key as Release.kt), unpacks it into
 * app/src/main/assets/web and writes KIMEM_WEB_BUILD / KIMEM_WEB_VERSION to $GITHUB_ENV.
 */
import { execFileSync } from "node:child_process";
import { createHash, createPublicKey, verify } from "node:crypto";
import { appendFileSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const PUBLIC_KEY = "Qxa63Ce9qnXTCcHsjtsvjJ9Yx0Eo0G9fTDbJJsQwLBE=";
const cloud = process.env.KIMEM_CLOUD ?? "https://kimem.app";
const root = dirname(dirname(fileURLToPath(import.meta.url)));

const res = await fetch(`${cloud}/api/tablet/release?kind=bundle`);
if (res.status !== 200) throw new Error(`no bundle on ${cloud} yet (${res.status}): publish one first`);
const m = await res.json();
const data = Buffer.from(await (await fetch(new URL(m.url, cloud))).arrayBuffer());
const sha256 = createHash("sha256").update(data).digest("hex");
const key = createPublicKey({ key: Buffer.concat([Buffer.from("302a300506032b6570032100", "hex"), Buffer.from(PUBLIC_KEY, "base64")]), format: "der", type: "spki" });
const text = `kimem-tablet\nbundle\n${m.build}\n${m.version}\n${sha256}`;
if (sha256 !== m.sha256 || !verify(null, Buffer.from(text), key, Buffer.from(m.signature, "base64"))) throw new Error("bundle failed the signature check");

const web = join(root, "app/src/main/assets/web");
rmSync(web, { recursive: true, force: true });
mkdirSync(web, { recursive: true });
const zip = join(root, "bundle.zip");
writeFileSync(zip, data);
execFileSync("unzip", ["-q", zip, "-d", web]);
rmSync(zip);
if (process.env.GITHUB_ENV) appendFileSync(process.env.GITHUB_ENV, `KIMEM_WEB_BUILD=${m.build}\nKIMEM_WEB_VERSION=${m.version}\n`);
console.log(`web app ${m.version} (build ${m.build}) inside the APK`);
