/* Clean-room AuroraCore comic plugin: hitomi_la (Nozomi binary index + gg.js WebP CDN) */
(function () {
  const BASE = "https://hitomi.la";
  const LTN = "https://ltn.gold-usergeneratedcontent.net";
  const THUMB_CDN = "https://tn.gold-usergeneratedcontent.net";
  const PAGE_SIZE = 18;
  const GG_TTL_MS = 30 * 60 * 1000;

  let ggCache = null;
  const infoCache = Aurora.utils.lruMap(128);

  function parseGg(text) {
    const bMatch = /\bb\s*:\s*['"]([^'"]+)['"]/.exec(text);
    const defaultMatch = /var\s+o\s*=\s*([01])/.exec(text);
    const defaultO = defaultMatch ? Number(defaultMatch[1]) : 0;
    const cases = new Set();
    const caseRe = /case\s+(\d+)\s*:/g;
    let m;
    while ((m = caseRe.exec(text)) !== null) {
      cases.add(Number(m[1]));
    }
    const assignedRe = /switch\s*\([^)]*\)[\s\S]*?o\s*=\s*([01])/;
    const am = assignedRe.exec(text);
    const matchedO = am ? Number(am[1]) : (1 - defaultO);
    return {
      at: Date.now(),
      b: bMatch ? bMatch[1] : "",
      defaultO: defaultO,
      matchedO: matchedO,
      cases: cases,
    };
  }

  async function getGg(http) {
    if (ggCache && (Date.now() - ggCache.at) < GG_TTL_MS && ggCache.b) {
      return ggCache;
    }
    const raw = await http.text(LTN + "/gg.js", { headers: { Referer: BASE + "/" } });
    ggCache = parseGg(raw);
    return ggCache;
  }

  function thumbUrlForHash(hash) {
    const h = String(hash || "").trim();
    if (h.length < 3) return "";
    return THUMB_CDN + "/webpbigtn/" + h.slice(-1) + "/" + h.slice(-3, -1) + "/" + h + ".webp";
  }

  function fullUrlForHash(hash, gg) {
    const h = String(hash || "").trim();
    const m = /(..)(.)$/.exec(h);
    if (!m || !gg || !gg.b) return "";
    const g = parseInt(m[2] + m[1], 16);
    const o = gg.cases.has(g) ? gg.matchedO : gg.defaultO;
    return "https://w" + (o + 1) + ".gold-usergeneratedcontent.net/" + gg.b + g + "/" + h + ".webp";
  }

  function decodeNozomiIds(b64) {
    const bin = atob(String(b64 || ""));
    const ids = [];
    const count = Math.floor(bin.length / 4);
    for (let i = 0; i < count; i++) {
      const o = i * 4;
      const val = ((bin.charCodeAt(o) & 0xff) << 24) |
        ((bin.charCodeAt(o + 1) & 0xff) << 16) |
        ((bin.charCodeAt(o + 2) & 0xff) << 8) |
        (bin.charCodeAt(o + 3) & 0xff);
      const id = val >>> 0;
      if (id > 0) ids.push(String(id));
    }
    return ids;
  }

  async function fetchGalleryIds(http, nozomiPath, page) {
    const start = (page - 1) * PAGE_SIZE * 4;
    const end = start + PAGE_SIZE * 4 - 1;
    const res = await http.request({
      url: LTN + "/" + nozomiPath.replace(/^\/+/, ""),
      method: "GET",
      headers: {
        Referer: BASE + "/",
        Range: "bytes=" + start + "-" + end,
      },
      responseType: "base64",
    });
    if (res.status === 404 || res.status === 416) {
      return { ids: [], hasNext: false };
    }
    if (!res.ok) {
      throw Aurora.error("HTTP", "Hitomi 索引返回 HTTP " + res.status, { status: res.status, url: res.url });
    }
    const ids = decodeNozomiIds(res.body);
    let hasNext = ids.length >= PAGE_SIZE;
    const cr = String((res.headers && res.headers["content-range"]) || "");
    const totalM = /\/(\d+)\s*$/.exec(cr);
    if (totalM) {
      hasNext = (end + 1) < Number(totalM[1]);
    }
    return { ids: ids, hasNext: hasNext };
  }

  async function fetchGalleryInfo(http, id) {
    const cleanId = String(id).trim();
    const cached = infoCache.get(cleanId);
    if (cached) return cached;
    const raw = await http.text(LTN + "/galleries/" + encodeURIComponent(cleanId) + ".js", {
      headers: { Referer: BASE + "/" },
    });
    const jsonText = raw.replace(/^\s*var\s+galleryinfo\s*=\s*/, "").replace(/;\s*$/, "");
    const info = JSON.parse(jsonText);
    infoCache.set(cleanId, info);
    return info;
  }

  function mapInfo(info, fallbackId) {
    const id = String(info.id || fallbackId);
    const files = Array.isArray(info.files) ? info.files : [];
    const firstHash = files.length > 0 ? files[0].hash : "";
    const tags = Array.isArray(info.tags) ? info.tags.map(function (t) { return t.tag; }).filter(Boolean) : [];
    const authors = Array.isArray(info.artists) ? info.artists.map(function (a) { return a.artist; }).filter(Boolean) : [];
    return {
      id: id,
      title: String(info.title || id),
      cover: thumbUrlForHash(firstHash),
      pages: files.length,
      tags: tags,
      authors: authors,
      subtitle: authors.join(", "),
      url: BASE + "/reader/" + id + ".html",
      mediaKind: "comic",
    };
  }

  const def = {
    key: "hitomi_la",
    name: "Hitomi.la",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "doujin",
    color: "#E11D48",
    description: "Hitomi.la Nozomi 二进制索引与直连 WebP 画廊",
    homepage: BASE,
    domains: ["hitomi.la", "ltn.gold-usergeneratedcontent.net", "gold-usergeneratedcontent.net"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "index",
    feeds: [
      { key: "index", label: "中文最新" },
      { key: "all", label: "全部最新" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const nozomi = key === "all" ? "index-all.nozomi" : "index-chinese.nozomi";
      const res = await fetchGalleryIds(this.http, nozomi, page);
      const http = this.http;
      const rows = await Aurora.utils.mapLimit(res.ids, 6, async function (gid) {
        try {
          const info = await fetchGalleryInfo(http, gid);
          return mapInfo(info, gid);
        } catch (_) {
          return null;
        }
      });
      return { items: rows.filter(Boolean), page: page, hasNext: res.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const tagSlug = encodeURIComponent(kw.toLowerCase().replace(/\s+/g, "_"));
      let res = await fetchGalleryIds(this.http, "tag/" + tagSlug + "-chinese.nozomi", page);
      if (!res.ids.length && page === 1) {
        res = await fetchGalleryIds(this.http, "tag/" + tagSlug + "-all.nozomi", page);
      }
      const http = this.http;
      const rows = await Aurora.utils.mapLimit(res.ids, 6, async function (gid) {
        try {
          const info = await fetchGalleryInfo(http, gid);
          return mapInfo(info, gid);
        } catch (_) {
          return null;
        }
      });
      return { items: rows.filter(Boolean), page: page, hasNext: res.hasNext };
    },
    async detail(id) {
      const info = await fetchGalleryInfo(this.http, id);
      const base = mapInfo(info, id);
      return Object.assign(base, {
        chapters: null,
        singleChapterId: base.id,
      });
    },
    async chapter(id) {
      const [info, gg] = await Promise.all([
        fetchGalleryInfo(this.http, id),
        getGg(this.http),
      ]);
      const files = Array.isArray(info.files) ? info.files : [];
      const pages = files.map(function (f) {
        return {
          url: fullUrlForHash(f.hash, gg),
          width: Number(f.width || 0),
          height: Number(f.height || 0),
          headers: { Referer: BASE + "/" },
        };
      }).filter(function (p) { return Boolean(p.url); });
      return { pages: pages };
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "tag", label: "标签", hint: "例如 stockings" }],
  });
  Aurora.register(def);
})();
