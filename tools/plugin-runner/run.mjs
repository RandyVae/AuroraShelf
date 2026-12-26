#!/usr/bin/env node
/**
 * Zero-dependency Node.js validator & smoke runner for AuroraCore JS plugins.
 * Usage:
 *   node tools/plugin-runner/run.mjs --validate-all
 *   node tools/plugin-runner/run.mjs --smoke plugins/sources/nhentai.js --method feed --args '["latest",{"page":1}]'
 */
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, "../..");
const RUNTIME_PATH = path.join(ROOT, "plugins/runtime/aurora_runtime.js");
const PLUGIN_DIRS = ["sources", "metadata", "reverse-search"];

function createSandbox({ allowLiveHttp = false } = {}) {
  const memStore = new Map();
  const sandbox = {
    URL,
    URLSearchParams,
    atob,
    btoa,
    Date,
    Math,
    JSON,
    Object,
    Array,
    String,
    Number,
    Boolean,
    RegExp,
    Map,
    Set,
    Error,
    Promise,
    parseInt,
    parseFloat,
    isNaN,
    isFinite,
    encodeURIComponent,
    decodeURIComponent,
    setTimeout,
    clearTimeout,
    console,
    auroraHostCall(op, argsJson) {
      const args = JSON.parse(argsJson || "{}");
      if (op.startsWith("crypto.")) {
        if (op === "crypto.sha256Hex") {
          return JSON.stringify({ ok: true, value: crypto.createHash("sha256").update(String(args.input || "")).digest("hex") });
        }
        if (op === "crypto.md5Hex") {
          const val = Array.isArray(args.input)
            ? args.input.map((s) => crypto.createHash("md5").update(String(s)).digest("hex"))
            : crypto.createHash("md5").update(String(args.input || "")).digest("hex");
          return JSON.stringify({ ok: true, value: val });
        }
        if (op === "crypto.uuid") {
          return JSON.stringify({ ok: true, value: crypto.randomUUID() });
        }
        return JSON.stringify({ ok: false, code: "UNSUPPORTED", message: op });
      }
      if (op === "store.get") {
        return JSON.stringify({ ok: true, value: memStore.has(args.key) ? memStore.get(args.key) : null });
      }
      if (op === "store.set") {
        memStore.set(args.key, args.value);
        return JSON.stringify({ ok: true, value: null });
      }
      if (op === "store.flush" || op === "log.emit") {
        return JSON.stringify({ ok: true, value: null });
      }
      if (!allowLiveHttp && op === "http.request") {
        return JSON.stringify({ ok: false, code: "BLOCKED", message: "offline validation mode" });
      }
      return JSON.stringify({ ok: false, code: "UNSUPPORTED", message: op });
    },
  };
  vm.createContext(sandbox);
  const runtimeSrc = fs.readFileSync(RUNTIME_PATH, "utf8");
  vm.runInContext(runtimeSrc, sandbox, { filename: "aurora_runtime.js" });
  return sandbox;
}

function listPluginFiles() {
  const files = [];
  for (const dir of PLUGIN_DIRS) {
    const abs = path.join(ROOT, "plugins", dir);
    if (!fs.existsSync(abs)) continue;
    for (const name of fs.readdirSync(abs).sort()) {
      if (name.endsWith(".js")) files.push({ channel: dir, file: name, fullPath: path.join(abs, name) });
    }
  }
  return files;
}

function validateAll() {
  const files = listPluginFiles();
  if (!files.length) {
    console.error("No plugin scripts found under plugins/");
    process.exit(1);
  }
  const seenKeys = new Set();
  const manifests = [];
  for (const item of files) {
    const src = fs.readFileSync(item.fullPath, "utf8");
    const sha256 = crypto.createHash("sha256").update(Buffer.from(src, "utf8")).digest("hex");
    const sb = createSandbox({ allowLiveHttp: false });
    vm.runInContext(src, sb, { filename: item.file });
    const manifestJson = vm.runInContext("JSON.stringify(Aurora.manifest())", sb);
    const manifest = JSON.parse(manifestJson);
    if (seenKeys.has(manifest.key)) {
      throw new Error(`Duplicate plugin key: ${manifest.key}`);
    }
    seenKeys.add(manifest.key);
    manifests.push({ channel: item.channel, file: item.file, sha256, manifest });
    console.log(`[PASS] ${item.channel}/${item.file} -> key=${manifest.key} v${manifest.version} caps=${Object.keys(manifest.capabilities).filter((k) => manifest.capabilities[k]).join(",")}`);
  }
  console.log(`\nValidated ${manifests.length} plugin(s) cleanly.`);
}

async function smokeOne(pluginRel, method, argsJson) {
  const fullPath = path.resolve(ROOT, pluginRel);
  const src = fs.readFileSync(fullPath, "utf8");
  const sb = createSandbox({ allowLiveHttp: true });
  // Provide Node async fetch wrapper inside sandbox
  sb.auroraAsyncFetch = async (optsJson) => {
    const opts = JSON.parse(optsJson);
    let urlStr = String(opts.url || "");
    if (opts.params && typeof opts.params === "object") {
      const u = new URL(urlStr);
      for (const [k, v] of Object.entries(opts.params)) {
        if (v !== undefined && v !== null && v !== "") u.searchParams.set(k, String(v));
      }
      urlStr = u.href;
    }
    const headers = {
      "User-Agent": "Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.5 Mobile/15E148 Safari/604.1",
      ...(opts.headers || {}),
    };
    let reqBody = opts.body ?? undefined;
    if (opts.json !== undefined) {
      headers["Content-Type"] = headers["Content-Type"] || "application/json";
      reqBody = JSON.stringify(opts.json);
    } else if (opts.form !== undefined) {
      headers["Content-Type"] = headers["Content-Type"] || "application/x-www-form-urlencoded";
      reqBody = new URLSearchParams(opts.form).toString();
    }
    const res = await fetch(urlStr, {
      method: opts.method || "GET",
      headers,
      body: reqBody,
      redirect: opts.followRedirects === false ? "manual" : "follow",
    });
    const body = opts.responseType === "base64"
      ? Buffer.from(await res.arrayBuffer()).toString("base64")
      : await res.text();
    const respHeaders = {};
    res.headers.forEach((v, k) => { respHeaders[k.toLowerCase()] = v; });
    return { status: res.status, ok: res.ok, url: res.url, headers: respHeaders, body, json: () => JSON.parse(body) };
  };
  vm.runInContext(src, sb, { filename: path.basename(fullPath) });
  await vm.runInContext("Aurora.setup(undefined, '{}')", sb);
  vm.runInContext(`
    Aurora.__liveWrap = async function(m, a) {
      const ctx = Object.assign(Object.create(Aurora.__pending), {
        config: {},
        http: {
          request: (o) => auroraAsyncFetch(JSON.stringify(o || {})),
          get: (u, o) => auroraAsyncFetch(JSON.stringify({ ...(o || {}), url: u, method: 'GET' })),
          post: (u, o) => auroraAsyncFetch(JSON.stringify({ ...(o || {}), url: u, method: 'POST' })),
          text: async (u, o) => {
            const r = await auroraAsyncFetch(JSON.stringify({ ...(o || {}), url: u, method: (o && o.method) || 'GET' }));
            if (r.status === 404) throw Aurora.error('NOT_FOUND', '内容不存在', { status: 404, url: r.url });
            if (!r.ok) throw Aurora.error('HTTP', 'HTTP ' + r.status, { status: r.status, url: r.url });
            return r.body;
          },
          json: async (u, o) => {
            const r = await auroraAsyncFetch(JSON.stringify({ ...(o || {}), url: u, method: (o && o.method) || 'GET' }));
            if (r.status === 404) throw Aurora.error('NOT_FOUND', '内容不存在', { status: 404, url: r.url });
            if (!r.ok) throw Aurora.error('HTTP', 'HTTP ' + r.status, { status: r.status, url: r.url });
            return r.json();
          },
        },
        store: { get: (_, f) => f, set: () => {}, flush: async () => {} },
        cookies: { get: () => ({}), set: () => {}, clear: () => {} },
        log: () => {},
      });
      return JSON.stringify(await ctx[m].apply(ctx, JSON.parse(a)));
    };
  `, sb);
  const out = await vm.runInContext(`Aurora.__liveWrap(${JSON.stringify(method)}, ${JSON.stringify(argsJson || "[]")})`, sb);
  console.log(out.slice(0, 2000));
}

const args = process.argv.slice(2);
if (args.includes("--validate-all")) {
  validateAll();
} else if (args.includes("--smoke")) {
  const si = args.indexOf("--smoke");
  const mi = args.indexOf("--method");
  const ai = args.indexOf("--args");
  await smokeOne(args[si + 1], args[mi + 1] || "feed", ai !== -1 ? args[ai + 1] : "[]");
} else {
  console.error("Usage: run.mjs --validate-all | --smoke <plugin.js> --method <fn> --args '<json>'");
  process.exit(1);
}
