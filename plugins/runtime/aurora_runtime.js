/* AuroraCore Plugin Runtime v1 (Clean-Room ES2020)
 * Runs inside embedded QuickJS (Android/iOS) and Node.js (tools/plugin-runner/run.mjs).
 */
(function (globalScope) {
  "use strict";

  // Pure ES2020 URLSearchParams & URL polyfills for embedded QuickJS (which omits WHATWG globals).
  function encodeQueryComponent(str) {
    return encodeURIComponent(String(str)).replace(/%20/g, "+");
  }
  function decodeQueryComponent(str) {
    try { return decodeURIComponent(String(str).replace(/\+/g, " ")); } catch (_) { return String(str); }
  }
  function normalizePathname(rawPath) {
    const parts = String(rawPath || "/").split("/");
    const out = [];
    for (let i = 0; i < parts.length; i++) {
      const seg = parts[i];
      if (seg === "." || (i === 0 && seg === "")) continue;
      if (seg === "..") {
        if (out.length > 0) out.pop();
        continue;
      }
      out.push(seg);
    }
    return "/" + out.join("/");
  }
  function parseQueryPairs(input) {
    const pairs = [];
    if (input == null) return pairs;
    if (typeof input === "string") {
      const raw = input.startsWith("?") ? input.slice(1) : input;
      if (!raw) return pairs;
      const chunks = raw.split("&");
      for (let i = 0; i < chunks.length; i++) {
        if (!chunks[i]) continue;
        const eq = chunks[i].indexOf("=");
        if (eq === -1) pairs.push([decodeQueryComponent(chunks[i]), ""]);
        else pairs.push([decodeQueryComponent(chunks[i].slice(0, eq)), decodeQueryComponent(chunks[i].slice(eq + 1))]);
      }
      return pairs;
    }
    if (Array.isArray(input)) {
      for (let i = 0; i < input.length; i++) {
        if (Array.isArray(input[i]) && input[i].length >= 2) {
          pairs.push([String(input[i][0]), String(input[i][1])]);
        }
      }
      return pairs;
    }
    if (typeof input === "object") {
      if (typeof input.entries === "function") {
        const list = input.entries();
        if (Array.isArray(list)) {
          for (let i = 0; i < list.length; i++) pairs.push([String(list[i][0]), String(list[i][1])]);
          return pairs;
        }
      }
      const keys = Object.keys(input);
      for (let i = 0; i < keys.length; i++) {
        pairs.push([String(keys[i]), String(input[keys[i]])]);
      }
    }
    return pairs;
  }

  function PolyfillURLSearchParams(init, onChange) {
    this._pairs = parseQueryPairs(init);
    this._onChange = typeof onChange === "function" ? onChange : null;
  }
  PolyfillURLSearchParams.prototype._notify = function () {
    if (this._onChange) this._onChange(this.toString());
  };
  PolyfillURLSearchParams.prototype.append = function (name, value) {
    this._pairs.push([String(name), String(value)]);
    this._notify();
  };
  PolyfillURLSearchParams.prototype.set = function (name, value) {
    const key = String(name);
    const val = String(value);
    let replaced = false;
    const next = [];
    for (let i = 0; i < this._pairs.length; i++) {
      if (this._pairs[i][0] === key) {
        if (!replaced) { next.push([key, val]); replaced = true; }
      } else {
        next.push(this._pairs[i]);
      }
    }
    if (!replaced) next.push([key, val]);
    this._pairs = next;
    this._notify();
  };
  PolyfillURLSearchParams.prototype.get = function (name) {
    const key = String(name);
    for (let i = 0; i < this._pairs.length; i++) {
      if (this._pairs[i][0] === key) return this._pairs[i][1];
    }
    return null;
  };
  PolyfillURLSearchParams.prototype.getAll = function (name) {
    const key = String(name);
    const out = [];
    for (let i = 0; i < this._pairs.length; i++) {
      if (this._pairs[i][0] === key) out.push(this._pairs[i][1]);
    }
    return out;
  };
  PolyfillURLSearchParams.prototype.has = function (name) {
    return this.get(name) !== null;
  };
  PolyfillURLSearchParams.prototype.delete = function (name) {
    const key = String(name);
    this._pairs = this._pairs.filter(function (p) { return p[0] !== key; });
    this._notify();
  };
  PolyfillURLSearchParams.prototype.forEach = function (fn, thisArg) {
    for (let i = 0; i < this._pairs.length; i++) {
      fn.call(thisArg, this._pairs[i][1], this._pairs[i][0], this);
    }
  };
  PolyfillURLSearchParams.prototype.entries = function () {
    return this._pairs.map(function (p) { return [p[0], p[1]]; });
  };
  PolyfillURLSearchParams.prototype.toString = function () {
    return this._pairs.map(function (p) {
      return encodeQueryComponent(p[0]) + "=" + encodeQueryComponent(p[1]);
    }).join("&");
  };

  function parseAbsoluteParts(raw) {
    const s = String(raw).trim();
    if (!s || /[\u0000-\u001F\u007F]/.test(s)) throw new TypeError("Invalid URL");
    const m = /^([A-Za-z][A-Za-z0-9+.-]*):\/\/([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(s);
    if (!m) throw new TypeError("Invalid URL: " + s);
    const protocol = m[1].toLowerCase() + ":";
    const authority = m[2];
    let userinfo = "";
    let hostport = authority;
    const at = authority.lastIndexOf("@");
    if (at !== -1) {
      userinfo = authority.slice(0, at);
      hostport = authority.slice(at + 1);
    }
    if (!hostport || /\s/.test(hostport)) throw new TypeError("Invalid URL host");
    let username = "";
    let password = "";
    if (userinfo) {
      const colon = userinfo.indexOf(":");
      if (colon === -1) username = userinfo;
      else { username = userinfo.slice(0, colon); password = userinfo.slice(colon + 1); }
    }
    let hostname = hostport;
    let port = "";
    if (hostport.startsWith("[")) {
      const close = hostport.indexOf("]");
      if (close === -1) throw new TypeError("Invalid IPv6 host");
      hostname = hostport.slice(0, close + 1).toLowerCase();
      if (hostport[close + 1] === ":") port = hostport.slice(close + 2);
    } else {
      const colon = hostport.lastIndexOf(":");
      if (colon !== -1) {
        hostname = hostport.slice(0, colon).toLowerCase();
        port = hostport.slice(colon + 1);
      } else {
        hostname = hostport.toLowerCase();
      }
    }
    if (!hostname) throw new TypeError("Empty URL hostname");
    if (port) {
      if (!/^\d+$/.test(port)) throw new TypeError("Invalid port");
      const pNum = Number(port);
      if (pNum < 0 || pNum > 65535) throw new TypeError("Port out of range");
      if ((protocol === "https:" && pNum === 443) || (protocol === "http:" && pNum === 80)) port = "";
      else port = String(pNum);
    }
    return {
      protocol: protocol,
      username: username,
      password: password,
      hostname: hostname,
      port: port,
      pathname: normalizePathname(m[3] || "/"),
      search: m[4] === "?" ? "" : (m[4] || ""),
      hash: m[5] === "#" ? "" : (m[5] || ""),
    };
  }

  function PolyfillURL(input, base) {
    const raw = String(input).trim();
    let parts;
    if (/^[A-Za-z][A-Za-z0-9+.-]*:\/\//.test(raw)) {
      parts = parseAbsoluteParts(raw);
    } else if (base != null) {
      const b = parseAbsoluteParts(base instanceof PolyfillURL ? base.href : String(base));
      if (raw.startsWith("//")) {
        parts = parseAbsoluteParts(b.protocol + raw);
      } else if (raw.startsWith("/")) {
        const qm = /^([^?#]*)(\?[^#]*)?(#.*)?$/.exec(raw);
        parts = {
          protocol: b.protocol, username: b.username, password: b.password,
          hostname: b.hostname, port: b.port,
          pathname: normalizePathname(qm[1] || "/"),
          search: qm[2] === "?" ? "" : (qm[2] || ""),
          hash: qm[3] === "#" ? "" : (qm[3] || ""),
        };
      } else if (raw.startsWith("?")) {
        const hi = raw.indexOf("#");
        const q = hi === -1 ? raw : raw.slice(0, hi);
        const h = hi === -1 ? "" : raw.slice(hi);
        parts = {
          protocol: b.protocol, username: b.username, password: b.password,
          hostname: b.hostname, port: b.port, pathname: b.pathname,
          search: q === "?" ? "" : q, hash: h === "#" ? "" : h,
        };
      } else if (raw.startsWith("#")) {
        parts = {
          protocol: b.protocol, username: b.username, password: b.password,
          hostname: b.hostname, port: b.port, pathname: b.pathname,
          search: b.search, hash: raw === "#" ? "" : raw,
        };
      } else {
        const qm = /^([^?#]*)(\?[^#]*)?(#.*)?$/.exec(raw);
        const dir = b.pathname.slice(0, b.pathname.lastIndexOf("/") + 1) || "/";
        parts = {
          protocol: b.protocol, username: b.username, password: b.password,
          hostname: b.hostname, port: b.port,
          pathname: normalizePathname(dir + (qm[1] || "")),
          search: qm[2] === "?" ? "" : (qm[2] || ""),
          hash: qm[3] === "#" ? "" : (qm[3] || ""),
        };
      }
    } else {
      throw new TypeError("Invalid URL: " + raw);
    }

    const self = this;
    this.protocol = parts.protocol;
    this.username = parts.username;
    this.password = parts.password;
    this.hostname = parts.hostname;
    this.port = parts.port;
    this.pathname = parts.pathname;
    this._search = parts.search;
    this.hash = parts.hash;
    this.searchParams = new PolyfillURLSearchParams(parts.search, function (serialized) {
      self._search = serialized ? "?" + serialized : "";
    });
  }
  Object.defineProperty(PolyfillURL.prototype, "host", {
    get: function () { return this.port ? this.hostname + ":" + this.port : this.hostname; },
    enumerable: true,
  });
  Object.defineProperty(PolyfillURL.prototype, "origin", {
    get: function () { return this.protocol + "//" + this.host; },
    enumerable: true,
  });
  Object.defineProperty(PolyfillURL.prototype, "search", {
    get: function () { return this._search; },
    set: function (v) {
      const raw = String(v || "");
      this._search = !raw || raw === "?" ? "" : (raw.startsWith("?") ? raw : "?" + raw);
      this.searchParams._pairs = parseQueryPairs(this._search);
    },
    enumerable: true,
  });
  Object.defineProperty(PolyfillURL.prototype, "href", {
    get: function () {
      const creds = this.username ? (this.password ? this.username + ":" + this.password + "@" : this.username + "@") : "";
      return this.protocol + "//" + creds + this.host + this.pathname + this._search + this.hash;
    },
    enumerable: true,
  });
  PolyfillURL.prototype.toString = function () { return this.href; };

  if (typeof globalScope.URLSearchParams !== "function") {
    globalScope.URLSearchParams = PolyfillURLSearchParams;
  }
  if (typeof globalScope.URL !== "function") {
    globalScope.URL = PolyfillURL;
  }
  const B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  function polyfillBtoa(input) {
    const str = String(input);
    let out = "";
    for (let i = 0; i < str.length; i += 3) {
      const a = str.charCodeAt(i) & 0xff;
      const b = i + 1 < str.length ? str.charCodeAt(i + 1) & 0xff : 0;
      const c = i + 2 < str.length ? str.charCodeAt(i + 2) & 0xff : 0;
      const n = (a << 16) | (b << 8) | c;
      out += B64_CHARS[(n >> 18) & 63] + B64_CHARS[(n >> 12) & 63] +
        (i + 1 < str.length ? B64_CHARS[(n >> 6) & 63] : "=") +
        (i + 2 < str.length ? B64_CHARS[n & 63] : "=");
    }
    return out;
  }
  function polyfillAtob(input) {
    const clean = String(input).replace(/[\t\n\f\r ]+/g, "").replace(/=+$/, "");
    let out = "";
    for (let i = 0; i < clean.length; i += 4) {
      const a = B64_CHARS.indexOf(clean[i]);
      const b = B64_CHARS.indexOf(clean[i + 1]);
      const c = i + 2 < clean.length ? B64_CHARS.indexOf(clean[i + 2]) : -1;
      const d = i + 3 < clean.length ? B64_CHARS.indexOf(clean[i + 3]) : -1;
      if (a < 0 || b < 0) break;
      out += String.fromCharCode(((a << 2) | (b >> 4)) & 0xff);
      if (c >= 0) out += String.fromCharCode((((b & 15) << 4) | (c >> 2)) & 0xff);
      if (d >= 0) out += String.fromCharCode((((c & 3) << 6) | d) & 0xff);
    }
    return out;
  }
  function b64ToBytes(b64) {
    const bin = polyfillAtob(b64);
    const bytes = new Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i) & 0xff;
    return bytes;
  }
  function utf8Bytes(str) {
    const s = unescape(encodeURIComponent(String(str)));
    const out = new Array(s.length);
    for (let i = 0; i < s.length; i++) out[i] = s.charCodeAt(i) & 0xff;
    return out;
  }
  function bytesToB64(bytes) {
    let bin = "";
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i] & 0xff);
    return polyfillBtoa(bin);
  }
  if (typeof globalScope.btoa !== "function") globalScope.btoa = polyfillBtoa;
  if (typeof globalScope.atob !== "function") globalScope.atob = polyfillAtob;
  const URL = globalScope.URL;
  const URLSearchParams = globalScope.URLSearchParams;

  const API_VERSION = 1;
  const VALID_TYPES = new Set(["comic", "video", "voice", "novel", "article", "tavern", "game"]);
  const VALID_CATEGORIES = new Set([
    "mainstream", "forum", "feed", "gallery", "illustration", "doujin",
    "anime", "jav", "adult", "shortvideo", "aiDrama", "recording",
    "live", "asmr", "novel", "tavern", "onlineGame", "game", "other",
  ]);
  const VALID_KEY_RE = /^[A-Za-z0-9_-]{1,100}$/;
  const SEMVER_RE = /^(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)$/;

  const VOID_TAGS = new Set([
    "area", "base", "br", "col", "embed", "hr", "img", "input",
    "link", "meta", "param", "source", "track", "wbr",
  ]);

  const HTML_ENTITIES = {
    amp: "&", lt: "<", gt: ">", quot: "\"", apos: "'", nbsp: " ",
    ndash: "\u2013", mdash: "\u2014", hellip: "\u2026", copy: "\u00A9",
    reg: "\u00AE", middot: "\u00B7", rsquo: "\u2019", lsquo: "\u2018",
    rdquo: "\u201D", ldquo: "\u201C",
  };

  function unescapeHtml(str) {
    if (str == null) return "";
    return String(str).replace(/&(#x[0-9a-fA-F]+|#\d+|[a-zA-Z]+);/g, function (match, ent) {
      if (ent[0] === "#") {
        const code = ent[1] === "x" || ent[1] === "X"
          ? parseInt(ent.slice(2), 16)
          : parseInt(ent.slice(1), 10);
        if (Number.isFinite(code) && code > 0 && code <= 0x10FFFF) {
          try { return String.fromCodePoint(code); } catch (_) { return match; }
        }
        return match;
      }
      const lower = ent.toLowerCase();
      return Object.prototype.hasOwnProperty.call(HTML_ENTITIES, lower) ? HTML_ENTITIES[lower] : match;
    });
  }

  function stripTags(html) {
    if (html == null) return "";
    return unescapeHtml(
      String(html)
        .replace(/<!--[\s\S]*?-->/g, " ")
        .replace(/<(script|style|noscript)[^>]*>[\s\S]*?<\/\1>/gi, " ")
        .replace(/<[^>]+>/g, " ")
    ).replace(/\s+/g, " ").trim();
  }

  // ---- Lightweight pure-JS HTML DOM parser & CSS selector engine ----

  function HtmlNode(tag, attrs, parent) {
    this.tagName = tag;
    this.attrs = attrs || Object.create(null);
    this.parentElement = parent || null;
    this.children = [];
    this.childNodes = [];
  }

  function buildDataset(attrs) {
    const data = Object.create(null);
    for (const k in attrs) {
      if (k.startsWith("data-")) {
        const camel = k.slice(5).replace(/-([a-z])/g, function (_, ch) { return ch.toUpperCase(); });
        data[camel] = attrs[k];
      }
    }
    return data;
  }

  function escapeHtmlAttr(str) {
    return String(str == null ? "" : str)
      .replace(/&/g, "&amp;")
      .replace(/"/g, "&quot;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;");
  }

  function escapeHtmlText(str) {
    return String(str == null ? "" : str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;");
  }

  function serializeNode(n) {
    if (typeof n === "string") return escapeHtmlText(n);
    if (!n || !n.tagName) return "";
    if (n.tagName === "#document") {
      return n.childNodes.map(serializeNode).join("");
    }
    let out = "<" + n.tagName;
    for (const k in n.attrs) {
      out += " " + k + "=\"" + escapeHtmlAttr(n.attrs[k]) + "\"";
    }
    if (VOID_TAGS.has(n.tagName)) return out + ">";
    out += ">";
    for (let i = 0; i < n.childNodes.length; i++) out += serializeNode(n.childNodes[i]);
    return out + "</" + n.tagName + ">";
  }

  Object.defineProperty(HtmlNode.prototype, "dataset", {
    get: function () { return buildDataset(this.attrs); },
  });

  Object.defineProperty(HtmlNode.prototype, "innerHTML", {
    get: function () {
      let out = "";
      for (let i = 0; i < this.childNodes.length; i++) out += serializeNode(this.childNodes[i]);
      return out;
    },
  });

  Object.defineProperty(HtmlNode.prototype, "textContent", {
    get: function () {
      let out = "";
      for (let i = 0; i < this.childNodes.length; i++) {
        const c = this.childNodes[i];
        if (typeof c === "string") out += c;
        else if (c.tagName !== "script" && c.tagName !== "style") out += c.textContent;
      }
      return out;
    },
  });

  Object.defineProperty(HtmlNode.prototype, "id", {
    get: function () { return this.attrs.id || ""; },
  });

  Object.defineProperty(HtmlNode.prototype, "className", {
    get: function () { return this.attrs["class"] || ""; },
  });

  HtmlNode.prototype.getAttribute = function (name) {
    const key = String(name).toLowerCase();
    return Object.prototype.hasOwnProperty.call(this.attrs, key) ? this.attrs[key] : null;
  };

  HtmlNode.prototype.hasAttribute = function (name) {
    return Object.prototype.hasOwnProperty.call(this.attrs, String(name).toLowerCase());
  };

  function splitSelectorList(selector) {
    const parts = [];
    let buf = "";
    let depth = 0;
    let quote = "";
    for (let i = 0; i < selector.length; i++) {
      const ch = selector[i];
      if (quote) {
        buf += ch;
        if (ch === quote && selector[i - 1] !== "\\") quote = "";
      } else if (ch === "\"" || ch === "'") {
        quote = ch;
        buf += ch;
      } else if (ch === "[" || ch === "(") {
        depth++;
        buf += ch;
      } else if (ch === "]" || ch === ")") {
        depth = Math.max(0, depth - 1);
        buf += ch;
      } else if (ch === "," && depth === 0) {
        if (buf.trim()) parts.push(buf.trim());
        buf = "";
      } else {
        buf += ch;
      }
    }
    if (buf.trim()) parts.push(buf.trim());
    return parts;
  }

  function tokenizeSelectorChain(sel) {
    const tokens = [];
    let i = 0;
    while (i < sel.length) {
      while (i < sel.length && /\s/.test(sel[i])) i++;
      if (i >= sel.length) break;
      let comb = " ";
      if (sel[i] === ">" || sel[i] === "+" || sel[i] === "~") {
        comb = sel[i];
        i++;
        while (i < sel.length && /\s/.test(sel[i])) i++;
      } else if (tokens.length === 0) {
        comb = "";
      }
      let buf = "";
      let depth = 0;
      let quote = "";
      while (i < sel.length) {
        const ch = sel[i];
        if (quote) {
          buf += ch;
          if (ch === quote && sel[i - 1] !== "\\") quote = "";
        } else if (ch === "\"" || ch === "'") {
          quote = ch;
          buf += ch;
        } else if (ch === "[" || ch === "(") {
          depth++;
          buf += ch;
        } else if (ch === "]" || ch === ")") {
          depth = Math.max(0, depth - 1);
          buf += ch;
        } else if (depth === 0 && (/\s/.test(ch) || ch === ">" || ch === "+" || ch === "~")) {
          break;
        } else {
          buf += ch;
        }
        i++;
      }
      if (buf) tokens.push({ comb: comb, simple: buf });
    }
    return tokens;
  }

  function matchesSimple(el, simple) {
    if (!el || el.tagName === "#document") return false;
    let i = 0;
    if (simple === "*") return true;
    const tagMatch = /^[a-zA-Z0-9_-]+/.exec(simple);
    if (tagMatch) {
      if (el.tagName !== tagMatch[0].toLowerCase()) return false;
      i = tagMatch[0].length;
    } else if (simple[0] === "*") {
      i = 1;
    }
    while (i < simple.length) {
      const ch = simple[i];
      if (ch === "#") {
        const m = /^#([a-zA-Z0-9_:-]+)/.exec(simple.slice(i));
        if (!m) return false;
        if ((el.attrs.id || "") !== m[1]) return false;
        i += m[0].length;
      } else if (ch === ".") {
        const m = /^\.([a-zA-Z0-9_:-]+)/.exec(simple.slice(i));
        if (!m) return false;
        const classes = (el.attrs["class"] || "").split(/\s+/);
        if (classes.indexOf(m[1]) === -1) return false;
        i += m[0].length;
      } else if (ch === "[") {
        const end = simple.indexOf("]", i);
        if (end === -1) return false;
        const inner = simple.slice(i + 1, end).trim();
        const am = /^([a-zA-Z0-9_:-]+)(?:\s*([*^$|~]?=)\s*(?:"([^"]*)"|'([^']*)'|([^\]]*)))?$/.exec(inner);
        if (!am) return false;
        const attrName = am[1].toLowerCase();
        const op = am[2];
        const expected = am[3] !== undefined ? am[3] : (am[4] !== undefined ? am[4] : am[5]);
        if (!Object.prototype.hasOwnProperty.call(el.attrs, attrName)) return false;
        if (op) {
          const actual = el.attrs[attrName];
          const exp = String(expected == null ? "" : expected);
          if (op === "=" && actual !== exp) return false;
          if (op === "*=" && actual.indexOf(exp) === -1) return false;
          if (op === "^=" && !actual.startsWith(exp)) return false;
          if (op === "$=" && !actual.endsWith(exp)) return false;
          if (op === "~=" && actual.split(/\s+/).indexOf(exp) === -1) return false;
          if (op === "|=" && actual !== exp && !actual.startsWith(exp + "-")) return false;
        }
        i = end + 1;
      } else if (ch === ":") {
        if (simple.slice(i).startsWith(":not(")) {
          let depth = 0;
          let j = i + 4;
          for (; j < simple.length; j++) {
            if (simple[j] === "(") depth++;
            else if (simple[j] === ")") {
              depth--;
              if (depth === 0) break;
            }
          }
          const inner = simple.slice(i + 5, j);
          if (matchesSelector(el, inner)) return false;
          i = j + 1;
        } else if (simple.slice(i).startsWith(":first-child")) {
          if (!el.parentElement || el.parentElement.children[0] !== el) return false;
          i += 12;
        } else if (simple.slice(i).startsWith(":last-child")) {
          if (!el.parentElement || el.parentElement.children[el.parentElement.children.length - 1] !== el) return false;
          i += 11;
        } else {
          return false;
        }
      } else {
        i++;
      }
    }
    return true;
  }

  function matchesChain(el, tokens, idx) {
    if (!matchesSimple(el, tokens[idx].simple)) return false;
    if (idx === 0) return true;
    const comb = tokens[idx].comb;
    if (comb === ">") {
      return el.parentElement ? matchesChain(el.parentElement, tokens, idx - 1) : false;
    }
    if (comb === " ") {
      let cur = el.parentElement;
      while (cur && cur.tagName !== "#document") {
        if (matchesChain(cur, tokens, idx - 1)) return true;
        cur = cur.parentElement;
      }
      return false;
    }
    if (comb === "+" || comb === "~") {
      if (!el.parentElement) return false;
      const sibs = el.parentElement.children;
      const pos = sibs.indexOf(el);
      if (comb === "+") return pos > 0 && matchesChain(sibs[pos - 1], tokens, idx - 1);
      for (let k = pos - 1; k >= 0; k--) {
        if (matchesChain(sibs[k], tokens, idx - 1)) return true;
      }
      return false;
    }
    return false;
  }

  function matchesSelector(el, selector) {
    const groups = splitSelectorList(selector);
    for (let g = 0; g < groups.length; g++) {
      const tokens = tokenizeSelectorChain(groups[g]);
      if (tokens.length > 0 && matchesChain(el, tokens, tokens.length - 1)) return true;
    }
    return false;
  }

  function walkElements(root, fn) {
    for (let i = 0; i < root.children.length; i++) {
      const child = root.children[i];
      if (fn(child) === false) return false;
      if (walkElements(child, fn) === false) return false;
    }
    return true;
  }

  HtmlNode.prototype.querySelector = function (selector) {
    const groups = splitSelectorList(String(selector || ""));
    const chains = groups.map(tokenizeSelectorChain).filter(function (c) { return c.length > 0; });
    if (chains.length === 0) return null;
    let found = null;
    walkElements(this, function (el) {
      for (let i = 0; i < chains.length; i++) {
        if (matchesChain(el, chains[i], chains[i].length - 1)) {
          found = el;
          return false;
        }
      }
      return true;
    });
    return found;
  };

  HtmlNode.prototype.querySelectorAll = function (selector) {
    const groups = splitSelectorList(String(selector || ""));
    const chains = groups.map(tokenizeSelectorChain).filter(function (c) { return c.length > 0; });
    const out = [];
    if (chains.length === 0) return out;
    walkElements(this, function (el) {
      for (let i = 0; i < chains.length; i++) {
        if (matchesChain(el, chains[i], chains[i].length - 1)) {
          out.push(el);
          break;
        }
      }
      return true;
    });
    return out;
  };

  HtmlNode.prototype.matches = function (selector) {
    return matchesSelector(this, String(selector || ""));
  };

  function parseHtml(html) {
    const src = String(html == null ? "" : html);
    const root = new HtmlNode("#document", null, null);
    const stack = [root];
    const len = src.length;
    let i = 0;

    while (i < len) {
      const lt = src.indexOf("<", i);
      if (lt === -1) {
        const text = unescapeHtml(src.slice(i));
        if (text) stack[stack.length - 1].childNodes.push(text);
        break;
      }
      if (lt > i) {
        const text = unescapeHtml(src.slice(i, lt));
        if (text) stack[stack.length - 1].childNodes.push(text);
      }
      if (src.startsWith("<!--", lt)) {
        const end = src.indexOf("-->", lt + 4);
        i = end === -1 ? len : end + 3;
        continue;
      }
      if (src.startsWith("<!", lt) || src.startsWith("<?", lt)) {
        const end = src.indexOf(">", lt + 2);
        i = end === -1 ? len : end + 1;
        continue;
      }
      if (src[lt + 1] === "/") {
        const end = src.indexOf(">", lt + 2);
        if (end === -1) break;
        const closeTag = src.slice(lt + 2, end).trim().toLowerCase();
        for (let k = stack.length - 1; k > 0; k--) {
          if (stack[k].tagName === closeTag) {
            stack.length = k;
            break;
          }
        }
        i = end + 1;
        continue;
      }
      // Opening tag
      let p = lt + 1;
      let tagEnd = p;
      while (tagEnd < len && /[a-zA-Z0-9_:-]/.test(src[tagEnd])) tagEnd++;
      if (tagEnd === p) {
        stack[stack.length - 1].childNodes.push("<");
        i = lt + 1;
        continue;
      }
      const tagName = src.slice(p, tagEnd).toLowerCase();
      p = tagEnd;
      const attrs = Object.create(null);
      let selfClosing = false;
      while (p < len) {
        while (p < len && /\s/.test(src[p])) p++;
        if (p >= len) break;
        if (src[p] === ">") { p++; break; }
        if (src[p] === "/" && src[p + 1] === ">") { selfClosing = true; p += 2; break; }
        let nameEnd = p;
        while (nameEnd < len && !/[\s=/>]/.test(src[nameEnd])) nameEnd++;
        if (nameEnd === p) { p++; continue; }
        const attrName = src.slice(p, nameEnd).toLowerCase();
        p = nameEnd;
        while (p < len && /\s/.test(src[p])) p++;
        let attrVal = "";
        if (src[p] === "=") {
          p++;
          while (p < len && /\s/.test(src[p])) p++;
          if (src[p] === "\"" || src[p] === "'") {
            const q = src[p++];
            const valEnd = src.indexOf(q, p);
            if (valEnd === -1) { attrVal = unescapeHtml(src.slice(p)); p = len; }
            else { attrVal = unescapeHtml(src.slice(p, valEnd)); p = valEnd + 1; }
          } else {
            let valEnd = p;
            while (valEnd < len && !/[\s>]/.test(src[valEnd])) valEnd++;
            attrVal = unescapeHtml(src.slice(p, valEnd));
            p = valEnd;
          }
        }
        attrs[attrName] = attrVal;
      }
      const parent = stack[stack.length - 1];
      const node = new HtmlNode(tagName, attrs, parent);
      parent.children.push(node);
      parent.childNodes.push(node);

      if (tagName === "script" || tagName === "style") {
        if (!selfClosing) {
          const closeRe = new RegExp("</" + tagName + "\\s*>", "i");
          const rest = src.slice(p);
          const m = closeRe.exec(rest);
          if (m) {
            node.childNodes.push(rest.slice(0, m.index));
            p += m.index + m[0].length;
          } else {
            node.childNodes.push(rest);
            p = len;
          }
        }
      } else if (!selfClosing && !VOID_TAGS.has(tagName)) {
        stack.push(node);
      }
      i = p;
    }
    return root;
  }

  function extractParagraphs(node) {
    if (!node) return [];
    const root = typeof node === "string" ? parseHtml(node) : node;
    const blocks = [];
    const blockTags = new Set(["p", "div", "li", "h1", "h2", "h3", "h4", "blockquote", "br"]);
    let current = "";
    function flush() {
      const cleaned = current.replace(/\s+/g, " ").trim();
      if (cleaned) blocks.push(cleaned);
      current = "";
    }
    function visit(n) {
      if (typeof n === "string") { current += n; return; }
      if (n.tagName === "script" || n.tagName === "style") return;
      if (n.tagName === "br") { flush(); return; }
      const isBlock = blockTags.has(n.tagName);
      if (isBlock) flush();
      for (let i = 0; i < n.childNodes.length; i++) visit(n.childNodes[i]);
      if (isBlock) flush();
    }
    visit(root);
    flush();
    return blocks;
  }

  // ---- URL & Domain Validation ----

  function isPrivateOrLocalHost(host) {
    const h = String(host || "").toLowerCase().replace(/^\[|\]$/g, "");
    if (!h || h === "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) return true;
    if (/^\d{1,3}(\.\d{1,3}){3}$/.test(h)) return true; // disallow raw IP literals in plugin URLs
    if (h.indexOf(":") !== -1) return true; // disallow raw IPv6 literals
    return !h.includes(".");
  }

  function hostMatchesDomains(host, domains) {
    const h = String(host || "").toLowerCase();
    if (!domains || !domains.length) return false;
    for (let i = 0; i < domains.length; i++) {
      const d = String(domains[i] || "").toLowerCase().replace(/^\.+/, "");
      if (d && (h === d || h.endsWith("." + d))) return true;
    }
    return false;
  }

  function parsePublicHttpsUrl(value, base, allowedDomains) {
    if (value == null) return null;
    try {
      const resolved = base ? new URL(String(value), String(base)) : new URL(String(value));
      if (resolved.protocol !== "https:") return null;
      if (resolved.username || resolved.password) return null;
      if (resolved.port && resolved.port !== "443") return null;
      if (isPrivateOrLocalHost(resolved.hostname)) return null;
      if (allowedDomains && allowedDomains.length > 0 && !hostMatchesDomains(resolved.hostname, allowedDomains)) {
        return null;
      }
      resolved.hash = "";
      return resolved.href;
    } catch (_) {
      return null;
    }
  }

  // ---- Error Helpers ----

  function AuroraError(code, message, extra) {
    const err = new Error(message || code);
    err.name = "AuroraError";
    err.code = String(code || "HTTP");
    err.extra = extra && typeof extra === "object" ? extra : {};
    if (err.extra.status !== undefined) err.status = err.extra.status;
    if (err.extra.url !== undefined) err.url = err.extra.url;
    if (err.extra.diagnostics !== undefined) err.diagnostics = err.extra.diagnostics;
    return err;
  }

  function createError(code, message, extra) {
    return AuroraError(code, message, extra);
  }

  function serializeError(err) {
    if (!err) return { code: "UNKNOWN", message: "未知错误" };
    const extra = err.extra || {};
    return {
      code: String(err.code || "PARSE"),
      message: String(err.message || err),
      status: err.status !== undefined ? err.status : extra.status,
      url: err.url !== undefined ? err.url : extra.url,
      params: extra.params || undefined,
      diagnostics: err.diagnostics || extra.diagnostics || undefined,
    };
  }

  // ---- Host Bridge Helpers ----

  function callHost(op, args) {
    if (typeof globalScope.auroraHostCall !== "function") {
      throw createError("UNSUPPORTED", "宿主能力不可用: " + op);
    }
    const raw = globalScope.auroraHostCall(op, JSON.stringify(args === undefined ? {} : args));
    const parsed = typeof raw === "string" ? JSON.parse(raw) : raw;
    if (!parsed || !parsed.ok) {
      throw createError(
        (parsed && parsed.code) || "NETWORK",
        (parsed && parsed.message) || "宿主调用失败",
        {
          status: parsed && parsed.status,
          url: parsed && parsed.url,
          diagnostics: parsed && parsed.diagnostics,
        }
      );
    }
    return parsed.value;
  }

  function withQuery(urlStr, params) {
    if (!params || typeof params !== "object") return urlStr;
    const u = new URL(urlStr);
    const keys = Object.keys(params);
    for (let i = 0; i < keys.length; i++) {
      const k = keys[i];
      const v = params[k];
      if (v === undefined || v === null || v === "") continue;
      u.searchParams.set(k, String(v));
    }
    return u.href;
  }

  function buildHttpClient(sourceDef) {
    const netCfg = sourceDef.network || {};
    async function request(opts) {
      const o = Object.assign({ method: "GET", headers: {} }, opts || {});
      o.url = withQuery(o.url, o.params);
      delete o.params;
      if (o.json !== undefined) {
        o.headers = Object.assign({ "Content-Type": "application/json" }, o.headers);
        o.body = JSON.stringify(o.json);
        delete o.json;
      } else if (o.form !== undefined) {
        const sp = new URLSearchParams();
        Object.keys(o.form).forEach(function (k) {
          if (o.form[k] !== undefined && o.form[k] !== null) sp.append(k, String(o.form[k]));
        });
        o.headers = Object.assign({ "Content-Type": "application/x-www-form-urlencoded" }, o.headers);
        o.body = sp.toString();
        delete o.form;
      }
      const res = callHost("http.request", {
        url: String(o.url),
        method: String(o.method || "GET").toUpperCase(),
        headers: o.headers || {},
        body: o.body !== undefined ? String(o.body) : null,
        bodyBase64: o.bodyBase64 !== undefined ? String(o.bodyBase64) : null,
        timeout: typeof o.timeout === "number" ? o.timeout : 15000,
        followRedirects: o.followRedirects !== false,
        readOnly: o.readOnly === true,
        responseType: o.responseType === "base64" ? "base64" : "text",
        mode: o.mode || netCfg.mode || "auto",
      });
      return {
        status: res.status,
        ok: res.status >= 200 && res.status < 300,
        url: res.url || o.url,
        headers: res.headers || {},
        body: res.body || "",
        json: function () {
          const text = String(this.body || "").trim();
          if (text.startsWith("<")) {
            if (isCloudflareBody(text, this.headers)) {
              throw createError("CLOUDFLARE", "需要完成站点安全验证", { status: this.status, url: this.url });
            }
            if (this.status === 401 || this.status === 403) {
              throw createError("AUTH_REQUIRED", "访问被拒绝或需要登录 (HTTP " + this.status + ")", { status: this.status, url: this.url });
            }
            throw createError("PARSE", "站点返回了 HTML 页面而非 JSON (HTTP " + this.status + ")", { status: this.status, url: this.url });
          }
          return JSON.parse(this.body);
        },
      };
    }

    function isCloudflareBody(body, headers) {
      if (headers && String(headers["cf-mitigated"] || "").toLowerCase() === "challenge") return true;
      const head = String(body || "").slice(0, 4096);
      return /(?:just a moment\.\.\.|cf-browser-verification|challenge-platform|__cf_chl_|enable javascript and cookies to continue)/i.test(head);
    }

    async function ensureOk(res) {
      if (res.status === 404) throw createError("NOT_FOUND", "内容不存在", { status: 404, url: res.url });
      if ((res.status === 403 || res.status === 503) && isCloudflareBody(res.body, res.headers)) {
        throw createError("CLOUDFLARE", "需要完成站点安全验证", { status: res.status, url: res.url });
      }
      if (res.status === 401 || res.status === 403) {
        throw createError("AUTH_REQUIRED", "访问被拒绝或需要登录 (HTTP " + res.status + ")", { status: res.status, url: res.url, params: { status: res.status } });
      }
      if (!res.ok) throw createError("HTTP", "站点返回 HTTP " + res.status, { status: res.status, url: res.url, params: { status: res.status } });
      return res;
    }

    return {
      request: request,
      get: function (url, opts) { return request(Object.assign({}, opts, { url: url, method: "GET" })); },
      post: function (url, opts) { return request(Object.assign({}, opts, { url: url, method: "POST" })); },
      text: async function (url, opts) { return (await ensureOk(await request(Object.assign({}, opts, { url: url })))).body; },
      json: async function (url, opts) { return (await ensureOk(await request(Object.assign({}, opts, { url: url })))).json(); },
      multipart: async function (url, parts, opts) {
        const boundary = "----AuroraForm" + Date.now().toString(16);
        const chunks = [];
        function pushStr(s) {
          const b = utf8Bytes(s);
          for (let j = 0; j < b.length; j++) chunks.push(b[j]);
        }
        const list = Array.isArray(parts) ? parts : [];
        for (let i = 0; i < list.length; i++) {
          const p = list[i];
          if (!p || !p.name) continue;
          pushStr("--" + boundary + "\r\n");
          if (p.base64) {
            const fname = String(p.filename || "image.jpg").replace(/["\r\n]/g, "_");
            const ctype = String(p.contentType || "image/jpeg");
            pushStr("Content-Disposition: form-data; name=\"" + p.name + "\"; filename=\"" + fname + "\"\r\n");
            pushStr("Content-Type: " + ctype + "\r\n\r\n");
            const fb = b64ToBytes(p.base64);
            for (let k = 0; k < fb.length; k++) chunks.push(fb[k]);
            pushStr("\r\n");
          } else {
            pushStr("Content-Disposition: form-data; name=\"" + p.name + "\"\r\n\r\n");
            pushStr(String(p.value !== undefined ? p.value : "") + "\r\n");
          }
        }
        pushStr("--" + boundary + "--\r\n");
        const o = Object.assign({ method: "POST", headers: {} }, opts || {});
        o.headers = Object.assign({ "Content-Type": "multipart/form-data; boundary=" + boundary }, o.headers);
        o.bodyBase64 = bytesToB64(chunks);
        o.url = url;
        return ensureOk(await request(o));
      },
    };
  }

  function buildStoreClient() {
    return {
      get: function (key, fallback) {
        const res = callHost("store.get", { key: String(key) });
        return res === null || res === undefined ? fallback : res;
      },
      set: function (key, value) {
        callHost("store.set", { key: String(key), value: value === undefined ? null : value });
      },
      flush: async function () {
        callHost("store.flush", {});
      },
    };
  }

  function buildCookieClient() {
    return {
      get: function (url) { return callHost("cookies.get", { url: String(url) }); },
      set: function (url, map) { callHost("cookies.set", { url: String(url), cookies: map || {} }); },
      clear: function (url) { callHost("cookies.clear", { url: String(url || "") }); },
    };
  }

  // ---- Domain Resolver ----

  function createDomainResolver(config) {
    if (!config || typeof config.initialOrigin !== "string" || typeof config.accept !== "function" ||
        typeof config.discover !== "function" || typeof config.verify !== "function") {
      throw createError("CONFIG", "域名解析配置无效");
    }
    function normalizeOrigin(value) {
      const parsed = parsePublicHttpsUrl(value, null, null);
      if (!parsed) return "";
      try {
        const u = new URL(parsed);
        return u.origin;
      } catch (_) { return ""; }
    }
    const initial = normalizeOrigin(config.initialOrigin);
    if (!initial) throw createError("CONFIG", "初始域名无效");

    function allowed(value) {
      const candidate = normalizeOrigin(value);
      return candidate && (candidate === initial || config.accept(candidate)) ? candidate : "";
    }

    function current(source) {
      const saved = source && source.store ? source.store.get("resolvedOrigin", "") : "";
      return allowed(saved) || initial;
    }

    function recoverable(err) {
      if (!err) return false;
      if (err.code === "TIMEOUT" || err.code === "CLOUDFLARE") return true;
      if (err.status === 403 || err.status === 502 || err.status === 503 || err.status === 504) return true;
      if (err.code === "NETWORK") {
        const r = err.diagnostics && err.diagnostics.reason;
        return !r || r === "DNS" || r === "CONNECTION" || r === "TIMEOUT";
      }
      return false;
    }

    async function requestAt(source, baseOrigin, path, options) {
      if (typeof path !== "string" || !path.startsWith("/") || path.startsWith("//")) {
        throw createError("CONFIG", "域名解析仅允许站内相对路径");
      }
      const target = new URL(path, baseOrigin).href;
      const res = await source.http.request(Object.assign({}, options, { url: target }));
      const finalOrigin = normalizeOrigin(res.url || target);
      if (!finalOrigin || finalOrigin !== baseOrigin) {
        if (!allowed(finalOrigin)) {
          throw createError("BLOCKED", "重定向超出允许域名范围", { url: res.url });
        }
      }
      return res;
    }

    async function refresh(source, failedOrigin) {
      const candidates = await config.discover(source.http);
      if (!Array.isArray(candidates) || candidates.length > 64) {
        throw createError("PARSE", "发布页返回的候选域名列表无效");
      }
      const seen = new Set();
      for (let i = 0; i < candidates.length; i++) {
        const c = allowed(candidates[i]);
        if (!c || c === failedOrigin || seen.has(c)) continue;
        seen.add(c);
        try {
          const probe = await requestAt(source, c, "/", { method: "GET", timeout: 10000 });
          if (probe.ok && config.verify(probe.body, c)) {
            if (source.store) source.store.set("resolvedOrigin", c);
            return c;
          }
        } catch (_) {}
      }
      throw createError("NETWORK", "所有候选镜像站均不可达");
    }

    return {
      currentOrigin: current,
      async request(source, path, options) {
        const opts = Object.assign({ method: "GET" }, options || {});
        const method = String(opts.method || "GET").toUpperCase();
        const replayable = method === "GET" || method === "HEAD" || (opts.readOnly === true && opts.allowDomainRetry === true);
        let origin = current(source);
        try {
          const res = await requestAt(source, origin, path, opts);
          if (!res.ok && replayable && (res.status === 403 || res.status === 502 || res.status === 503 || res.status === 504)) {
            origin = await refresh(source, origin);
            const retryRes = await requestAt(source, origin, path, opts);
            return { response: retryRes, origin: origin };
          }
          return { response: res, origin: origin };
        } catch (err) {
          if (replayable && recoverable(err)) {
            origin = await refresh(source, origin);
            const retryRes = await requestAt(source, origin, path, opts);
            return { response: retryRes, origin: origin };
          }
          throw err;
        }
      },
    };
  }

  // ---- Generic Update Subscriptions Helper ----

  function enableUpdateSubscriptions(def, rules) {
    if (!def || !rules || !Array.isArray(rules.dimensions)) return def;
    const dimensions = rules.dimensions.filter(function (d) {
      if (d.key === "posts") return typeof (def.subscription && def.subscription.posts) === "function";
      if (d.key === "work") return typeof def.detail === "function";
      return typeof def.search === "function";
    });
    if (!dimensions.length) return def;

    function bounded(v) {
      const text = String(v == null ? "" : v).trim();
      if (!text || text.length > 2048 || /[\u0000-\u001f]/.test(text)) {
        throw createError("CONFIG", "订阅目标无效");
      }
      return text;
    }

    def.updateSubscriptions = {
      dimensions: dimensions,
      query: function (target) {
        const dim = target && target.dimension;
        if (!dimensions.some(function (d) { return d.key === dim; }) || dim === "posts" || dim === "work") {
          throw createError("UNSUPPORTED", "不支持此订阅维度");
        }
        let keyword = bounded(target.target);
        let filters = Object.assign({}, rules.searchFilters || {});
        if (dim === "series") {
          filters.category = keyword;
          keyword = "";
        } else if (dim === "filter") {
          let parsed;
          try { parsed = JSON.parse(keyword); } catch (_) { throw createError("CONFIG", "订阅筛选条件无效"); }
          if (!parsed || typeof parsed.keyword !== "string" || typeof parsed.filters !== "object" || Array.isArray(parsed.filters)) {
            throw createError("CONFIG", "订阅筛选条件无效");
          }
          keyword = parsed.keyword;
          filters = Object.assign({}, filters, parsed.filters);
        }
        return { keyword: keyword, filters: filters };
      },
      normalize: async function (dimension, input) {
        if (!dimensions.some(function (d) { return d.key === dimension; })) {
          throw createError("UNSUPPORTED", "不支持此订阅维度");
        }
        let id = bounded(input);
        if (dimension === "posts") return this.subscription.normalize.call(this, id);
        if (dimension === "work") {
          const patterns = this.linkPatterns || [];
          for (let i = 0; i < patterns.length; i++) {
            const m = new RegExp(patterns[i]).exec(id);
            if (m && m[1]) { id = m[1]; break; }
          }
          const detail = await this.detail(id);
          if (!detail || !Array.isArray(detail.chapters) || !detail.chapters.length) {
            throw createError("UNSUPPORTED", "此作品没有可订阅的连载章节");
          }
          return { id: String(detail.id || id), label: String(detail.title || id) };
        }
        if (dimension === "code") {
          id = id.toUpperCase().replace(/[_\s]+/g, "-");
          if (!/^[A-Z0-9]{2,16}-\d{2,8}$/.test(id)) {
            throw createError("CONFIG", "请输入完整番号，例如 ABP-123");
          }
        }
        if (dimension === "series") {
          if (/^https:\/\//.test(id)) {
            const u = new URL(id);
            if (!hostMatchesDomains(u.hostname, this.domains)) {
              throw createError("CONFIG", "请使用本站详情页的系列链接");
            }
            id = u.pathname;
          }
          if (rules.seriesPattern && !new RegExp(rules.seriesPattern).test(id)) {
            throw createError("CONFIG", "请使用详情页的系列链接");
          }
        }
        if (dimension === "filter") {
          let parsed;
          try { parsed = JSON.parse(id); } catch (_) { throw createError("CONFIG", "订阅筛选条件无效"); }
          if (!parsed || typeof parsed.keyword !== "string" || typeof parsed.filters !== "object") {
            throw createError("CONFIG", "订阅筛选条件无效");
          }
          id = JSON.stringify({ keyword: parsed.keyword, filters: parsed.filters });
          return { id: id, label: parsed.label || parsed.keyword || "筛选订阅" };
        }
        return { id: id, label: id };
      },
      check: async function (spec, options) {
        const dim = spec.dimension;
        const target = spec.target;
        const cursor = options && options.cursor ? String(options.cursor) : null;
        if (dim === "posts") {
          const res = await this.subscription.posts.call(this, target, { cursor: cursor });
          return {
            items: (res.items || []).map(function (it) {
              return { id: String(it.id), title: String(it.title || it.text || it.id), kind: "post", workId: String(it.id), chapterId: "" };
            }),
            hasNext: Boolean(res.hasNext),
            cursor: res.cursor || "",
            windowed: true,
          };
        }
        if (dim === "work") {
          const detail = await this.detail(target);
          const chapters = Array.isArray(detail && detail.chapters) ? detail.chapters : [];
          return {
            items: chapters.map(function (ch) {
              return { id: String(target) + ":" + String(ch.id), title: String(ch.title || ch.id), kind: "chapter", workId: String(target), chapterId: String(ch.id) };
            }),
            hasNext: false,
            cursor: "",
            windowed: false,
          };
        }
        const q = this.updateSubscriptions.query(spec);
        let state = { page: 1, cursor: null };
        if (cursor) {
          try { state = JSON.parse(cursor); } catch (_) {}
        }
        const page = Math.max(1, Number(state.page) || 1);
        const res = await this.search({ keyword: q.keyword, page: page, cursor: state.cursor || undefined, filters: q.filters });
        const items = (res.items || []).filter(function (it) {
          if (dim === "code") {
            const code = String(it.workCode || "").toUpperCase();
            const title = String(it.title || "").toUpperCase();
            return code === q.keyword || title.includes(q.keyword);
          }
          return true;
        }).map(function (it) {
          return { id: String(it.id), title: String(it.title || it.id), kind: "work", workId: String(it.id), chapterId: "" };
        });
        const nextCursor = res.hasNext ? JSON.stringify({ page: page + 1, cursor: res.cursor || null }) : "";
        return { items: items, hasNext: Boolean(res.hasNext), cursor: nextCursor, windowed: true };
      },
    };
    return def;
  }

  // ---- Utilities ----

  function parseCount(raw) {
    if (typeof raw === "number") return Number.isFinite(raw) ? raw : 0;
    const s = String(raw || "").trim().replace(/,/g, "");
    if (!s) return 0;
    const m = /^([0-9]+(?:\.[0-9]+)?)\s*([kKmMbB万亿萬億])?/.exec(s);
    if (!m) return 0;
    let val = parseFloat(m[1]);
    const unit = (m[2] || "").toLowerCase();
    if (unit === "k") val *= 1e3;
    else if (unit === "m") val *= 1e6;
    else if (unit === "b") val *= 1e9;
    else if (unit === "万" || unit === "萬") val *= 1e4;
    else if (unit === "亿" || unit === "億") val *= 1e8;
    return Math.round(val);
  }

  function createLruMap(capacity) {
    if (!Number.isSafeInteger(capacity) || capacity < 0) throw createError("CONFIG", "LRU 容量无效");
    const map = new Map();
    return {
      get: function (k) {
        if (!map.has(k)) return undefined;
        const v = map.get(k);
        map.delete(k);
        map.set(k, v);
        return v;
      },
      set: function (k, v) {
        if (capacity === 0) return;
        if (map.has(k)) map.delete(k);
        map.set(k, v);
        if (map.size > capacity) {
          const oldest = map.keys().next().value;
          map.delete(oldest);
        }
      },
      has: function (k) { return map.has(k); },
      get size() { return map.size; },
    };
  }

  async function mapLimit(items, limit, fn) {
    if (!Number.isSafeInteger(limit) || limit <= 0) throw createError("CONFIG", "并发上限无效");
    const out = new Array(items.length);
    let idx = 0;
    async function worker() {
      while (idx < items.length) {
        const cur = idx++;
        out[cur] = await fn(items[cur], cur);
      }
    }
    const runners = [];
    for (let i = 0; i < Math.min(limit, items.length); i++) runners.push(worker());
    await Promise.all(runners);
    return out;
  }

  function createRateLimiter(minIntervalMs) {
    let nextTime = 0;
    return {
      wait: async function () {
        const now = Date.now();
        if (now < nextTime) {
          const delay = nextTime - now;
          nextTime += minIntervalMs;
          await new Promise(function (resolve) { setTimeout(resolve, delay); });
        } else {
          nextTime = now + minIntervalMs;
        }
      },
    };
  }

  function deriveDomains(def) {
    if (Array.isArray(def.domains) && def.domains.length > 0) {
      return def.domains.map(function (d) { return String(d).toLowerCase().replace(/^\.+/, ""); }).filter(Boolean);
    }
    const derived = new Set();
    const candidates = [def.homepage, def.network && def.network.origin, def.account && def.account.loginUrl, def.account && def.account.cookieUrl];
    for (let i = 0; i < candidates.length; i++) {
      if (!candidates[i]) continue;
      try {
        const h = new URL(candidates[i]).hostname.toLowerCase();
        if (h) derived.add(h);
      } catch (_) {}
    }
    return Array.from(derived);
  }

  function deriveCapabilities(def) {
    return {
      feed: typeof def.feed === "function",
      search: typeof def.search === "function",
      searchSuggestions: typeof def.searchSuggestions === "function",
      detail: typeof def.detail === "function",
      chapter: typeof def.chapter === "function",
      resolveImage: typeof def.resolveImage === "function",
      videos: typeof def.videos === "function",
      webVideo: typeof def.webVideo === "function",
      textChapter: typeof def.textChapter === "function",
      related: typeof def.related === "function",
      interaction: typeof def.interaction === "function",
      rankings: Array.isArray(def.rankings) && def.rankings.length > 0,
      metadataSearch: typeof def.metadataSearch === "function",
      metadataDetail: typeof def.metadataDetail === "function",
      metadataMagnets: typeof def.metadataMagnets === "function",
      reverseSearch: typeof def.reverseSearch === "function",
      subscription: Boolean(def.subscription && typeof def.subscription.normalize === "function" && typeof def.subscription.posts === "function"),
      album: Boolean(def.subscription && typeof def.subscription.media === "function"),
      subscriptionUpdates: Boolean(def.updateSubscriptions && typeof def.updateSubscriptions.check === "function"),
      onlineGame: typeof def.onlineGame === "function",
      gameResources: typeof def.gameResources === "function",
      accountStatus: Boolean(def.account && typeof def.account.status === "function"),
    };
  }

  function manifestOf(def) {
    if (!def || !VALID_KEY_RE.test(String(def.key || ""))) {
      throw createError("CONFIG", "插件 key 无效");
    }
    if (!def.name || typeof def.name !== "string") {
      throw createError("CONFIG", "插件 name 缺失");
    }
    if (!SEMVER_RE.test(String(def.version || ""))) {
      throw createError("CONFIG", "插件 version 必须为三段语义化版本");
    }
    if (!SEMVER_RE.test(String(def.minAppVersion || ""))) {
      throw createError("CONFIG", "插件 minAppVersion 必须为三段语义化版本");
    }
    if (def.maxAppVersion && !SEMVER_RE.test(String(def.maxAppVersion))) {
      throw createError("CONFIG", "插件 maxAppVersion 格式无效");
    }
    const type = VALID_TYPES.has(def.type) ? def.type : "comic";
    const category = VALID_CATEGORIES.has(def.category) ? def.category : "other";
    const domains = deriveDomains(def);
    return {
      apiVersion: API_VERSION,
      key: def.key,
      name: def.name,
      version: def.version,
      minAppVersion: def.minAppVersion,
      maxAppVersion: def.maxAppVersion || null,
      type: type,
      category: category,
      color: def.color || "#C8103E",
      description: def.description || "",
      homepage: def.homepage || "",
      domains: domains,
      linkPatterns: Array.isArray(def.linkPatterns) ? def.linkPatterns : [],
      idPattern: typeof def.idPattern === "string" ? def.idPattern : "",
      imageHeaders: def.imageHeaders && typeof def.imageHeaders === "object" ? def.imageHeaders : {},
      imageDecrypt: def.imageDecrypt || null,
      network: def.network || { mode: "auto" },
      media: def.media || null,
      defaultFeed: def.defaultFeed || (Array.isArray(def.feeds) && def.feeds[0] ? def.feeds[0].key : ""),
      feeds: Array.isArray(def.feeds) ? def.feeds : [],
      searchFilters: Array.isArray(def.searchFilters) ? def.searchFilters : [],
      rankings: Array.isArray(def.rankings) ? def.rankings : [],
      settings: Array.isArray(def.settings) ? def.settings : [],
      account: def.account ? {
        type: def.account.type || "cookies",
        title: def.account.title || "",
        hint: def.account.hint || "",
        required: Boolean(def.account.required),
        loginUrl: def.account.loginUrl || "",
        cookieUrl: def.account.cookieUrl || "",
        requiredCookies: Array.isArray(def.account.requiredCookies) ? def.account.requiredCookies : [],
        loginDomains: Array.isArray(def.account.loginDomains) ? def.account.loginDomains : [],
      } : null,
      metadataOnly: Boolean(def.metadataOnly),
      reverseSearchOnly: Boolean(def.reverseSearchOnly),
      reverseSearchCategory: def.reverseSearchCategory || null,
      updateSubscriptions: def.updateSubscriptions ? {
        dimensions: def.updateSubscriptions.dimensions || [],
      } : null,
      capabilities: deriveCapabilities(def),
      i18n: def.i18n || {},
    };
  }

  let activeInstance = null;

  const Aurora = {
    apiVersion: API_VERSION,
    __pending: null,
    register: function (def) {
      if (!def || typeof def !== "object") throw createError("CONFIG", "无效的插件定义");
      this.__pending = def;
      return def;
    },
    manifest: function (expectedKey) {
      const def = this.__pending;
      if (!def) throw createError("PARSE", "插件未调用 Aurora.register()");
      if (expectedKey && def.key !== expectedKey) throw createError("CONFIG", "插件 key 与清单不匹配");
      return manifestOf(def);
    },
    setup: async function (expectedKey, stateJson) {
      const def = this.__pending;
      if (!def) throw createError("PARSE", "插件未调用 Aurora.register()");
      if (expectedKey && def.key !== expectedKey) throw createError("CONFIG", "插件 key 不匹配");
      const state = typeof stateJson === "string" ? JSON.parse(stateJson) : (stateJson || {});
      const settings = Object.assign({}, state.settings || {});
      if (Array.isArray(def.settings)) {
        for (let i = 0; i < def.settings.length; i++) {
          const s = def.settings[i];
          if (s && s.key && settings[s.key] === undefined && s.default !== undefined) {
            settings[s.key] = s.default;
          }
        }
      }
      const ctx = Object.assign(Object.create(def), {
        config: settings,
        http: buildHttpClient(def),
        store: buildStoreClient(),
        cookies: buildCookieClient(),
        log: function (payload) {
          try { callHost("log.emit", payload || {}); } catch (_) {}
        },
      });
      activeInstance = ctx;
      if (typeof ctx.init === "function") {
        await ctx.init();
      }
      return manifestOf(def);
    },
    invoke: async function (methodPath, argsJson) {
      try {
        if (!activeInstance) throw createError("CONFIG", "插件尚未初始化");
        const parts = String(methodPath || "").split(".");
        let target = activeInstance;
        for (let i = 0; i < parts.length; i++) {
          target = target ? target[parts[i]] : undefined;
        }
        if (typeof target !== "function") {
          throw createError("UNSUPPORTED", "插件未实现方法: " + methodPath);
        }
        const args = typeof argsJson === "string" ? JSON.parse(argsJson) : (Array.isArray(argsJson) ? argsJson : []);
        const value = await target.apply(activeInstance, args);
        return JSON.stringify({ ok: true, value: value === undefined ? null : value });
      } catch (err) {
        return JSON.stringify({ ok: false, error: serializeError(err) });
      }
    },
    error: createError,
    html: {
      parse: parseHtml,
      text: function (node) { return node ? String(node.textContent || "").replace(/\s+/g, " ").trim() : ""; },
      strip: stripTags,
      unescape: unescapeHtml,
      paragraphs: extractParagraphs,
    },
    url: {
      parse: parsePublicHttpsUrl,
      site: function (source, value, base) {
        return parsePublicHttpsUrl(value, base || (source && source.homepage), source && source.domains);
      },
      response: function (source, response, requested) {
        const finalUrl = (response && response.url) || requested;
        const ok = parsePublicHttpsUrl(finalUrl, null, source && source.domains);
        if (!ok) throw createError("BLOCKED", "响应地址超出站点授权域名范围", { url: finalUrl });
        return ok;
      },
    },
    crypto: {
      md5Hex: function (input) { return callHost("crypto.md5Hex", { input: input }); },
      sha1Hex: function (input) { return callHost("crypto.sha1Hex", { input: input }); },
      sha256Hex: function (input) { return callHost("crypto.sha256Hex", { input: input }); },
      hmacSha256Hex: function (key, input) { return callHost("crypto.hmacSha256Hex", { key: String(key), input: String(input) }); },
      aesEcbDecrypt: function (base64, key) { return callHost("crypto.aesEcbDecrypt", { data: String(base64), key: String(key) }); },
      aesCbcDecrypt: function (base64, key, iv) { return callHost("crypto.aesCbcDecrypt", { data: String(base64), key: String(key), iv: String(iv) }); },
      randomBytes: function (length) { return callHost("crypto.randomBytes", { length: Number(length) }); },
      uuid: function () { return callHost("crypto.uuid", {}); },
    },
    utils: {
      rateLimiter: createRateLimiter,
      mapLimit: mapLimit,
      lruMap: createLruMap,
      parseCount: parseCount,
      formatDate: function (ts) {
        const d = new Date(Number(ts));
        return Number.isNaN(d.getTime()) ? "" : d.toISOString();
      },
    },
    createDomainResolver: createDomainResolver,
    enableUpdateSubscriptions: enableUpdateSubscriptions,
  };

  globalScope.Aurora = Aurora;
})(typeof globalThis !== "undefined" ? globalThis : this);
