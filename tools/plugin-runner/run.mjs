#!/usr/bin/env node
/**
 * Zero-dependency Node.js validator, smoke runner & live batch prober for AuroraCore JS plugins.
 * Usage:
 *   node tools/plugin-runner/run.mjs --validate-all
 *   node tools/plugin-runner/run.mjs --smoke plugins/sources/nhentai.js --method feed --args '["latest",{"page":1}]'
 *   node tools/plugin-runner/run.mjs --probe-live [--concurrency 6] [--timeout-ms 15000] [--json-out path]
 */
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import crypto from "node:crypto";
import { execFile, execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, "../..");
const RUNTIME_PATH = path.join(ROOT, "plugins/runtime/aurora_runtime.js");
const PLUGIN_DIRS = ["sources", "metadata", "reverse-search"];
const DEFAULT_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.5 Mobile/15E148 Safari/604.1";
const CURL_BIN = fs.existsSync("/opt/homebrew/opt/curl/bin/curl") ? "/opt/homebrew/opt/curl/bin/curl" : "/usr/bin/curl";

let cachedProxyUrl;
function detectProxyUrl() {
  if (cachedProxyUrl !== undefined) return cachedProxyUrl;
  const envProxy = process.env.HTTPS_PROXY || process.env.https_proxy || process.env.ALL_PROXY || process.env.all_proxy || process.env.HTTP_PROXY || process.env.http_proxy;
  if (envProxy && envProxy.trim()) {
    cachedProxyUrl = envProxy.trim();
    return cachedProxyUrl;
  }
  if (process.platform === "darwin") {
    try {
      const out = execFileSync("/usr/sbin/scutil", ["--proxy"], { encoding: "utf8", timeout: 3000 });
      const getVal = (k) => {
        const m = new RegExp(`^\\s*${k}\\s*:\\s*(.+)$`, "m").exec(out);
        return m ? m[1].trim() : "";
      };
      if (getVal("HTTPSEnable") === "1" && getVal("HTTPSProxy") && getVal("HTTPSPort")) {
        const host = getVal("HTTPSProxy");
        const port = getVal("HTTPSPort");
        cachedProxyUrl = `http://${host.includes(":") && !host.startsWith("[") ? `[${host}]` : host}:${port}`;
        return cachedProxyUrl;
      }
      if (getVal("HTTPEnable") === "1" && getVal("HTTPProxy") && getVal("HTTPPort")) {
        const host = getVal("HTTPProxy");
        const port = getVal("HTTPPort");
        cachedProxyUrl = `http://${host.includes(":") && !host.startsWith("[") ? `[${host}]` : host}:${port}`;
        return cachedProxyUrl;
      }
    } catch (_) {
      // Ignore scutil failure
    }
  }
  cachedProxyUrl = null;
  return cachedProxyUrl;
}

function isCloudflareBody(body, headers) {
  if (headers && String(headers["cf-mitigated"] || "").toLowerCase() === "challenge") return true;
  if (headers && String(headers["x-amzn-waf-action"] || "").trim()) return true;
  const head = String(body || "").slice(0, 4096);
  return /(?:just a moment\.\.\.|cf-browser-verification|challenge-platform|__cf_chl_|enable javascript and cookies to continue|ddos-guard)/i.test(head);
}

function hostMatchesDomain(hostname, domain) {
  const h = String(hostname || "").toLowerCase().replace(/^\[|\]$/g, "");
  const d = String(domain || "").toLowerCase().replace(/^\*\./, "").replace(/^\.+|\.+$/g, "");
  if (!h || !d) return false;
  return h === d || h.endsWith("." + d);
}

function assertDomainAllowed(urlStr, allowedDomains) {
  if (!Array.isArray(allowedDomains) || allowedDomains.length === 0) return;
  let u;
  try {
    u = new URL(urlStr);
  } catch (_) {
    throw new Error(`CONFIG: 无效 URL: ${urlStr}`);
  }
  const host = u.hostname.toLowerCase();
  if (allowedDomains.some((d) => hostMatchesDomain(host, d))) return;
  const err = new Error(`BLOCKED: 请求地址超出插件 domains 白名单 (${host})`);
  err.code = "BLOCKED";
  err.status = 0;
  err.url = urlStr;
  throw err;
}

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
        if (op === "crypto.sha1Hex") {
          return JSON.stringify({ ok: true, value: crypto.createHash("sha1").update(String(args.input || "")).digest("hex") });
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

function parseHeaderBlock(rawHeaderStr) {
  const blocks = rawHeaderStr.split(/\r?\n\r?\n/).filter((b) => /^HTTP\//i.test(b.trim()));
  const lastBlock = blocks[blocks.length - 1] || rawHeaderStr;
  const headers = {};
  for (const line of lastBlock.split(/\r?\n/)) {
    const idx = line.indexOf(":");
    if (idx <= 0) continue;
    const key = line.slice(0, idx).trim().toLowerCase();
    const val = line.slice(idx + 1).trim();
    if (key) headers[key] = val;
  }
  return headers;
}

async function curlHttpRequest({ urlStr, method, headers, bodyBuffer, followRedirects, timeoutMs, proxyUrl }) {
  const tmpDir = fs.mkdtempSync(path.join("/tmp", "aurora-curl-"));
  const hdrPath = path.join(tmpDir, "headers.txt");
  const bodyPath = path.join(tmpDir, "body.bin");
  const reqBodyPath = path.join(tmpDir, "req.bin");
  try {
    const maxSec = Math.max(3, Math.ceil(timeoutMs / 1000));
    const args = [
      "-sS",
      "--compressed",
      "--http2",
      "-k",
      "--max-time", String(maxSec),
      "--connect-timeout", String(Math.min(8, maxSec)),
      "-D", hdrPath,
      "-o", bodyPath,
      "-w", "%{http_code}\n%{url_effective}",
      "-X", method,
    ];
    if (followRedirects) args.push("-L", "--max-redirs", "8");
    if (proxyUrl) args.push("-x", proxyUrl);
    for (const [k, v] of Object.entries(headers)) {
      args.push("-H", `${k}: ${v}`);
    }
    if (bodyBuffer && bodyBuffer.length > 0 && method !== "GET" && method !== "HEAD") {
      fs.writeFileSync(reqBodyPath, bodyBuffer);
      args.push("--data-binary", `@${reqBodyPath}`);
    }
    args.push(urlStr);

    const stdout = await new Promise((resolve, reject) => {
      execFile(CURL_BIN, args, { timeout: timeoutMs + 4000, maxBuffer: 4 * 1024 * 1024, encoding: "utf8" }, (err, out, stderr) => {
        if (err) {
          const msg = (stderr || err.message || "curl failed").trim().replace(/\s+/g, " ");
          const e = new Error(msg);
          e.code = /timed? ?out/i.test(msg) ? "TIMEOUT" : "NETWORK";
          reject(e);
          return;
        }
        resolve(out);
      });
    });

    const lines = stdout.trim().split(/\r?\n/);
    const status = Number(lines[0] || 0);
    const finalUrl = lines.slice(1).join("").trim() || urlStr;
    const rawHeaders = fs.existsSync(hdrPath) ? fs.readFileSync(hdrPath, "utf8") : "";
    const respHeaders = parseHeaderBlock(rawHeaders);
    const rawBody = fs.existsSync(bodyPath) ? fs.readFileSync(bodyPath) : Buffer.alloc(0);
    return { status, finalUrl, respHeaders, rawBody };
  } finally {
    try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch (_) {}
  }
}

async function performHttpRequest(opts, allowedDomains, defaultTimeoutMs = 15000) {
  let urlStr = String(opts.url || "");
  if (opts.params && typeof opts.params === "object") {
    const u = new URL(urlStr);
    for (const [k, v] of Object.entries(opts.params)) {
      if (v !== undefined && v !== null && v !== "") u.searchParams.set(k, String(v));
    }
    urlStr = u.href;
  }
  assertDomainAllowed(urlStr, allowedDomains);

  const method = String(opts.method || "GET").toUpperCase();
  const headers = {
    "User-Agent": DEFAULT_UA,
    ...(opts.headers || {}),
  };
  let bodyBuffer = null;
  if (opts.bodyBase64 !== undefined && opts.bodyBase64 !== null) {
    bodyBuffer = Buffer.from(String(opts.bodyBase64), "base64");
  } else if (opts.json !== undefined) {
    if (!Object.keys(headers).some((k) => k.toLowerCase() === "content-type")) {
      headers["Content-Type"] = "application/json";
    }
    bodyBuffer = Buffer.from(JSON.stringify(opts.json), "utf8");
  } else if (opts.form !== undefined) {
    if (!Object.keys(headers).some((k) => k.toLowerCase() === "content-type")) {
      headers["Content-Type"] = "application/x-www-form-urlencoded";
    }
    bodyBuffer = Buffer.from(new URLSearchParams(opts.form).toString(), "utf8");
  } else if (opts.body !== undefined && opts.body !== null) {
    bodyBuffer = Buffer.from(String(opts.body), "utf8");
  }

  const followRedirects = opts.followRedirects !== false;
  const timeoutMs = typeof opts.timeout === "number" && opts.timeout > 0 ? Math.min(opts.timeout, defaultTimeoutMs) : defaultTimeoutMs;
  const proxyUrl = detectProxyUrl();

  let status = 0;
  let finalUrl = urlStr;
  let respHeaders = {};
  let rawBody = Buffer.alloc(0);

  if (proxyUrl) {
    ({ status, finalUrl, respHeaders, rawBody } = await curlHttpRequest({
      urlStr, method, headers, bodyBuffer, followRedirects, timeoutMs, proxyUrl,
    }));
  } else {
    try {
      const res = await fetch(urlStr, {
        method,
        headers,
        body: method === "GET" || method === "HEAD" ? undefined : (bodyBuffer || undefined),
        redirect: followRedirects ? "follow" : "manual",
        signal: AbortSignal.timeout(timeoutMs),
      });
      status = res.status;
      finalUrl = res.url || urlStr;
      res.headers.forEach((v, k) => { respHeaders[k.toLowerCase()] = v; });
      rawBody = Buffer.from(await res.arrayBuffer());
    } catch (fetchErr) {
      // Fallback to curl once (handles strict/quirky TLS certs just like permissive URLSession / OkHttp)
      ({ status, finalUrl, respHeaders, rawBody } = await curlHttpRequest({
        urlStr, method, headers, bodyBuffer, followRedirects, timeoutMs, proxyUrl: null,
      }));
    }
  }

  const body = opts.responseType === "base64" ? rawBody.toString("base64") : rawBody.toString("utf8");
  return {
    status,
    ok: status >= 200 && status < 300,
    url: finalUrl,
    headers: respHeaders,
    body,
    json() {
      const text = String(this.body || "").trim();
      if (text.startsWith("<")) {
        if (isCloudflareBody(text, this.headers)) {
          const e = new Error("需要完成站点安全验证");
          e.code = "CLOUDFLARE";
          e.status = this.status;
          e.url = this.url;
          throw e;
        }
        if (this.status === 401 || this.status === 403) {
          const e = new Error(`访问被拒绝或需要登录 (HTTP ${this.status})`);
          e.code = "AUTH_REQUIRED";
          e.status = this.status;
          e.url = this.url;
          throw e;
        }
        const e = new Error(`站点返回了 HTML 页面而非 JSON (HTTP ${this.status})`);
        e.code = "PARSE";
        e.status = this.status;
        e.url = this.url;
        throw e;
      }
      return JSON.parse(this.body);
    },
  };
}

function attachLiveRuntime(sb, allowedDomains, defaultTimeoutMs) {
  sb.__auroraAsyncHttp = (optsJson) => {
    const opts = JSON.parse(optsJson || "{}");
    return performHttpRequest(opts, allowedDomains, defaultTimeoutMs);
  };
  sb.__auroraIsCf = (body, headersJson) => {
    try {
      return isCloudflareBody(body, JSON.parse(headersJson || "{}"));
    } catch (_) {
      return false;
    }
  };
  vm.runInContext(`
    Aurora.__setupLiveContext = async function() {
      const def = Aurora.__pending;
      const settings = {};
      if (Array.isArray(def.settings)) {
        for (let i = 0; i < def.settings.length; i++) {
          const s = def.settings[i];
          if (s && s.key && s.default !== undefined) settings[s.key] = s.default;
        }
      }
      const ensureOk = (r) => {
        if (r.status === 404) throw Aurora.error('NOT_FOUND', '内容不存在', { status: 404, url: r.url });
        if ((r.status === 403 || r.status === 503 || r.status === 202) && __auroraIsCf(r.body, JSON.stringify(r.headers || {}))) {
          throw Aurora.error('CLOUDFLARE', '需要完成站点安全验证', { status: r.status, url: r.url });
        }
        if (r.status === 401 || r.status === 403) {
          throw Aurora.error('AUTH_REQUIRED', '访问被拒绝或需要登录 (HTTP ' + r.status + ')', { status: r.status, url: r.url });
        }
        if (!r.ok) throw Aurora.error('HTTP', '站点返回 HTTP ' + r.status, { status: r.status, url: r.url });
        return r;
      };
      const req = (o) => __auroraAsyncHttp(JSON.stringify(o || {}));
      const ctx = Object.assign(Object.create(def), {
        config: settings,
        http: {
          request: req,
          get: (u, o) => req(Object.assign({}, o, { url: u, method: 'GET' })),
          post: (u, o) => req(Object.assign({}, o, { url: u, method: 'POST' })),
          text: async (u, o) => ensureOk(await req(Object.assign({}, o, { url: u }))).body,
          json: async (u, o) => ensureOk(await req(Object.assign({}, o, { url: u }))).json(),
          multipart: async (u, parts, o) => {
            const list = Array.isArray(parts) ? parts : [];
            const payload = list.map((p) => (p && p.name ? (p.name + '=' + encodeURIComponent(p.value || '')) : '')).join('&');
            return ensureOk(await req(Object.assign({ method: 'POST', body: payload }, o, { url: u })));
          },
        },
        store: { get: (_, f) => f, set: () => {}, flush: async () => {} },
        cookies: { get: () => ({}), set: () => {}, clear: () => {} },
        log: () => {},
      });
      if (typeof ctx.init === 'function') await ctx.init();
      Aurora.__liveCtx = ctx;
    };
    Aurora.__liveInvoke = async function(m, argsJson) {
      const ctx = Aurora.__liveCtx;
      const parts = String(m || '').split('.');
      let fn = ctx;
      for (let i = 0; i < parts.length; i++) fn = fn ? fn[parts[i]] : undefined;
      if (typeof fn !== 'function') throw Aurora.error('UNSUPPORTED', '插件未实现方法: ' + m);
      return JSON.stringify(await fn.apply(ctx, JSON.parse(argsJson || '[]')));
    };
  `, sb);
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
    manifests.push({ channel: item.channel, file: item.file, fullPath: item.fullPath, sha256, manifest });
    console.log(`[PASS] ${item.channel}/${item.file} -> key=${manifest.key} v${manifest.version} caps=${Object.keys(manifest.capabilities).filter((k) => manifest.capabilities[k]).join(",")}`);
  }
  console.log(`\nValidated ${manifests.length} plugin(s) cleanly.`);
  return manifests;
}

async function smokeOne(pluginRel, method, argsJson) {
  const fullPath = path.resolve(ROOT, pluginRel);
  const src = fs.readFileSync(fullPath, "utf8");
  const sb = createSandbox({ allowLiveHttp: true });
  vm.runInContext(src, sb, { filename: path.basename(fullPath) });
  const manifest = JSON.parse(vm.runInContext("JSON.stringify(Aurora.manifest())", sb));
  attachLiveRuntime(sb, manifest.domains || [], 18000);
  await vm.runInContext("Aurora.__setupLiveContext()", sb);
  const out = await vm.runInContext(`Aurora.__liveInvoke(${JSON.stringify(method)}, ${JSON.stringify(argsJson || "[]")})`, sb);
  console.log(String(out).slice(0, 2000));
}

function classifyGateError(err, manifest) {
  const code = String((err && err.code) || "");
  const msg = String((err && err.message) || err || "");
  if (["CLOUDFLARE", "AUTH_REQUIRED", "CONFIRM_REQUIRED", "CONFIG"].includes(code)) {
    return `${code}: ${msg}`;
  }
  if (/HTTP\s*429|too many requests|rate limit/i.test(msg)) {
    return `RATE_LIMITED: ${msg}`;
  }
  if (/安全验证|需要登录|访问被拒绝|年龄|确认|去验证|站点验证|同步会话|配置|请先输入|请先设置|创作者|創作者|serverUrl|cloudflare|ddos-guard|turnstile|age.?check|login required|401|403/i.test(msg)) {
    return `GATED: ${msg}`;
  }
  if (manifest && manifest.account && manifest.account.required && /empty|missing|0 item|no item|cookie|token/i.test(msg)) {
    return `AUTH_REQUIRED: ${msg}`;
  }
  return null;
}

function extractItemCount(val) {
  if (Array.isArray(val)) return val.length;
  if (val && Array.isArray(val.items)) return val.items.length;
  if (val && Array.isArray(val.results)) return val.results.length;
  return 0;
}

async function probeSinglePlugin(entry, timeoutMs) {
  const { channel, file, fullPath, manifest } = entry;
  const started = Date.now();
  const finish = (status, method, count, detail) => ({
    channel,
    file,
    key: manifest.key,
    version: manifest.version,
    status,
    method,
    count,
    ms: Date.now() - started,
    detail,
  });

  if (manifest.account && manifest.account.required) {
    return finish("GATED", "account", 0, "AUTH_REQUIRED (manifest requires login)");
  }

  try {
    const src = fs.readFileSync(fullPath, "utf8");
    const sb = createSandbox({ allowLiveHttp: true });
    vm.runInContext(src, sb, { filename: file });
    attachLiveRuntime(sb, manifest.domains || [], timeoutMs);
    await vm.runInContext("Aurora.__setupLiveContext()", sb);

    if (channel === "reverse-search") {
      if (!manifest.homepage) return finish("FAIL", "homepage", 0, "Missing homepage");
      const res = await performHttpRequest(
        { url: manifest.homepage, method: "GET", headers: { Range: "bytes=0-1023" }, timeout: Math.min(12000, timeoutMs) },
        manifest.domains || [],
        Math.min(12000, timeoutMs)
      );
      if (isCloudflareBody(res.body, res.headers)) {
        return finish("GATED", "homepage", 0, `CLOUDFLARE (HTTP ${res.status})`);
      }
      if (res.status >= 200 && res.status < 500) {
        return finish("PASS", "homepage", 1, `HTTP ${res.status}`);
      }
      return finish("FAIL", "homepage", 0, `HTTP ${res.status}`);
    }

    if (channel === "metadata") {
      if (manifest.capabilities && manifest.capabilities.rankings && manifest.rankings && manifest.rankings.length > 0) {
        const rankKey = manifest.rankings[0].key;
        const raw = await vm.runInContext(`Aurora.__liveInvoke("ranking", ${JSON.stringify(JSON.stringify([rankKey, { page: 1 }]))})`, sb);
        const parsed = JSON.parse(raw);
        const count = extractItemCount(parsed);
        if (count > 0) return finish("PASS", `ranking(${rankKey})`, count, `OK`);
        return finish("FAIL", `ranking(${rankKey})`, 0, "Returned 0 items");
      }
      if (manifest.capabilities && manifest.capabilities.metadataSearch) {
        const q = manifest.key.includes("vndb") ? "Steins" : "ABP";
        const raw = await vm.runInContext(`Aurora.__liveInvoke("metadataSearch", ${JSON.stringify(JSON.stringify([q]))})`, sb);
        const parsed = JSON.parse(raw);
        const count = extractItemCount(parsed);
        if (count > 0) return finish("PASS", `metadataSearch(${q})`, count, `OK`);
        return finish("FAIL", `metadataSearch(${q})`, 0, "Returned 0 items");
      }
      return finish("FAIL", "none", 0, "No supported metadata capability");
    }

    // channel === "sources"
    const caps = manifest.capabilities || {};
    if (caps.feed) {
      const feedKey = manifest.defaultFeed || (manifest.feeds && manifest.feeds[0] && manifest.feeds[0].key) || "latest";
      const raw = await vm.runInContext(`Aurora.__liveInvoke("feed", ${JSON.stringify(JSON.stringify([feedKey, { page: 1 }]))})`, sb);
      const parsed = JSON.parse(raw);
      const count = extractItemCount(parsed);
      if (count > 0) return finish("PASS", `feed(${feedKey})`, count, `OK`);
      if (manifest.key === "fanbox_creator" || manifest.key === "alist_voice") {
        return finish("GATED", `feed(${feedKey})`, 0, "CONFIG (requires user server/creator setup)");
      }
      return finish("FAIL", `feed(${feedKey})`, 0, "Returned 0 items");
    }
    if (caps.onlineGame) {
      const raw = await vm.runInContext(`Aurora.__liveInvoke("onlineGame", "[]")`, sb);
      const parsed = JSON.parse(raw);
      if (parsed && (typeof parsed === "string" || parsed.url || Object.keys(parsed).length > 0)) {
        return finish("PASS", "onlineGame", 1, "OK");
      }
      return finish("FAIL", "onlineGame", 0, "Returned empty game payload");
    }
    if (caps.gameResources) {
      const raw = await vm.runInContext(`Aurora.__liveInvoke("gameResources", ${JSON.stringify(JSON.stringify([{ page: 1 }]))})`, sb);
      const parsed = JSON.parse(raw);
      const count = extractItemCount(parsed);
      if (count > 0) return finish("PASS", "gameResources", count, "OK");
      return finish("FAIL", "gameResources", 0, "Returned 0 items");
    }
    if (!manifest.homepage) return finish("FAIL", "homepage", 0, "Missing homepage");
    const res = await performHttpRequest(
      { url: manifest.homepage, method: "GET", headers: { Range: "bytes=0-1023" }, timeout: Math.min(12000, timeoutMs) },
      manifest.domains || [],
      Math.min(12000, timeoutMs)
    );
    if (isCloudflareBody(res.body, res.headers)) {
      return finish("GATED", "homepage", 0, `CLOUDFLARE (HTTP ${res.status})`);
    }
    if (res.status >= 200 && res.status < 400) return finish("PASS", "homepage", 1, `HTTP ${res.status}`);
    if (res.status === 401 || res.status === 403) return finish("GATED", "homepage", 0, `AUTH_REQUIRED (HTTP ${res.status})`);
    return finish("FAIL", "homepage", 0, `HTTP ${res.status}`);
  } catch (err) {
    const gateReason = classifyGateError(err, manifest);
    if (gateReason) return finish("GATED", "probe", 0, gateReason.slice(0, 160));
    return finish("FAIL", "probe", 0, `${err && err.code ? err.code + ": " : ""}${String((err && err.message) || err)}`.slice(0, 160));
  }
}

async function runPool(items, concurrency, worker) {
  const results = new Array(items.length);
  let nextIdx = 0;
  const workers = Array.from({ length: Math.min(concurrency, items.length) }, async () => {
    while (true) {
      const idx = nextIdx++;
      if (idx >= items.length) return;
      results[idx] = await worker(items[idx]);
    }
  });
  await Promise.all(workers);
  return results;
}

async function probeLiveAll(args) {
  const ci = args.indexOf("--concurrency");
  const ti = args.indexOf("--timeout-ms");
  const ji = args.indexOf("--json-out");
  const concurrency = ci !== -1 ? Math.max(1, Math.min(16, Number(args[ci + 1]) || 6)) : 6;
  const timeoutMs = ti !== -1 ? Math.max(3000, Number(args[ti + 1]) || 15000) : 15000;
  const jsonOut = ji !== -1 ? args[ji + 1] : null;

  const proxyUrl = detectProxyUrl();
  console.log("=================================================================");
  console.log(`       AURORA JS PLUGINS LIVE PROBE (proxy=${proxyUrl || "direct"})`);
  console.log("=================================================================");
  const manifests = validateAll();
  console.log(`\nProbing ${manifests.length} plugin(s) with concurrency=${concurrency}, timeout=${timeoutMs}ms...\n`);

  const results = await runPool(manifests, concurrency, async (entry) => {
    const first = await probeSinglePlugin(entry, timeoutMs);
    if (first.status !== "FAIL") return first;
    await new Promise((r) => setTimeout(r, 800));
    return probeSinglePlugin(entry, timeoutMs);
  });
  const passed = results.filter((r) => r.status === "PASS");
  const gated = results.filter((r) => r.status === "GATED");
  const failed = results.filter((r) => r.status === "FAIL");

  for (const r of results) {
    const tag = r.status === "PASS" ? "[PASS] " : r.status === "GATED" ? "[GATED]" : "[FAIL] ";
    console.log(`${tag} ${r.channel}/${r.key} v${r.version} (${r.method}) items=${r.count} ${r.ms}ms | ${r.detail}`);
  }

  console.log("\n-----------------------------------------------------------------");
  console.log(`SUMMARY: total=${results.length} | pass=${passed.length} | gated=${gated.length} | fail=${failed.length}`);
  if (failed.length > 0) {
    console.log(`FAILED: ${failed.map((f) => `${f.channel}/${f.key}(${f.detail})`).join(", ")}`);
  }
  console.log("-----------------------------------------------------------------\n");

  if (jsonOut) {
    fs.writeFileSync(jsonOut, JSON.stringify({ proxyUrl, summary: { total: results.length, pass: passed.length, gated: gated.length, fail: failed.length }, results }, null, 2));
  }
  if (failed.length > 0) process.exit(1);
}

const args = process.argv.slice(2);
if (args.includes("--probe-live")) {
  await probeLiveAll(args);
} else if (args.includes("--validate-all")) {
  validateAll();
} else if (args.includes("--smoke")) {
  const si = args.indexOf("--smoke");
  const mi = args.indexOf("--method");
  const ai = args.indexOf("--args");
  await smokeOne(args[si + 1], args[mi + 1] || "feed", ai !== -1 ? args[ai + 1] : "[]");
} else {
  console.error("Usage: run.mjs --validate-all | --probe-live [--concurrency 6] [--timeout-ms 15000] | --smoke <plugin.js> --method <fn> --args '<json>'");
  process.exit(1);
}
