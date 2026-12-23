/* Clean-room AuroraCore comic plugin: mangadex_org */
(function () {
  const API = "https://api.mangadex.org";
  const UPLOADS = "https://uploads.mangadex.org";
  const REQ_HEADERS = { "User-Agent": "Netgrey/2.21" };
  function pickTitle(attrs, fallbackId) {
    const titles = (attrs && attrs.title) || {};
    const alts = Array.isArray(attrs && attrs.altTitles) ? attrs.altTitles : [];
    const findAlt = function (keys) {
      for (let i = 0; i < keys.length; i++) {
        const k = keys[i];
        for (let j = 0; j < alts.length; j++) {
          const entry = alts[j];
          if (entry && entry[k]) return String(entry[k]);
        }
      }
      return "";
    };
    const zh = titles["zh-hk"] || titles.zh || titles["zh-hans"] || findAlt(["zh-hk", "zh", "zh-hans"]);
    if (zh) return String(zh);
    const fallback = titles.en || titles.ja || titles["ja-ro"] || titles["ko-ro"] || findAlt(["en", "ja", "ja-ro", "ko-ro"]);
    if (fallback) return String(fallback);
    const vals = Object.values(titles).filter(Boolean);
    if (vals.length) return String(vals[0]);
    return String(fallbackId);
  }
  function mapManga(m) {
    const attrs = m.attributes || {};
    const title = pickTitle(attrs, m.id);
    const rels = Array.isArray(m.relationships) ? m.relationships : [];
    const coverRel = rels.find(function (r) { return r.type === "cover_art" && r.attributes && r.attributes.fileName; });
    const cover = coverRel ? (UPLOADS + "/covers/" + m.id + "/" + coverRel.attributes.fileName + ".256.jpg") : "";
    const tags = Array.isArray(attrs.tags) ? attrs.tags.map(function (t) { return (t.attributes && t.attributes.name && t.attributes.name.en) || ""; }).filter(Boolean) : [];
    return { id: String(m.id), title: String(title), cover: cover, tags: tags, mediaKind: "comic" };
  }
  const def = {
    key: "mangadex_org",
    name: "MangaDex",
    version: "1.2.1",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "mainstream",
    color: "#FF6740",
    description: "MangaDex 官方 v5 API 多语言漫画聚合",
    homepage: "https://mangadex.org",
    domains: ["api.mangadex.org", "uploads.mangadex.org", "mangadex.org"],
    imageHeaders: { "User-Agent": "Netgrey/2.22" },
    linkPatterns: ["mangadex\\.org/title/([0-9a-f-]{36})"],
    network: { mode: "auto" },
    defaultFeed: "popular",
    feeds: [
      { key: "popular", label: "热门" },
      { key: "latest", label: "最新" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const limit = 24;
      const offset = (page - 1) * limit;
      const order = key === "latest" ? { "order[latestUploadedChapter]": "desc" } : { "order[followedCount]": "desc" };
      const data = await this.http.json(API + "/manga", {
        params: Object.assign({ limit: limit, offset: offset, "includes[]": "cover_art" }, order),
        headers: REQ_HEADERS,
      });
      const rows = Array.isArray(data && data.data) ? data.data : [];
      return { items: rows.map(mapManga), page: page, hasNext: offset + rows.length < Number(data.total || 0) };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const limit = 24;
      const offset = (page - 1) * limit;
      const data = await this.http.json(API + "/manga", {
        params: { title: kw, limit: limit, offset: offset, "includes[]": "cover_art" },
        headers: REQ_HEADERS,
      });
      const rows = Array.isArray(data && data.data) ? data.data : [];
      return { items: rows.map(mapManga), page: page, hasNext: offset + rows.length < Number(data.total || 0) };
    },
    async detail(id) {
      const info = await this.http.json(API + "/manga/" + encodeURIComponent(id), { params: { "includes[]": "cover_art" }, headers: REQ_HEADERS });
      const meta = mapManga(info.data || { id: id });
      const feed = await this.http.json(API + "/manga/" + encodeURIComponent(id) + "/feed", {
        params: { limit: 100, "order[chapter]": "asc" },
        headers: REQ_HEADERS,
      });
      const chapters = (Array.isArray(feed && feed.data) ? feed.data : []).map(function (ch) {
        const a = ch.attributes || {};
        return {
          id: String(ch.id),
          title: (a.chapter ? ("Ch." + a.chapter + " ") : "") + (a.title || ("[" + (a.translatedLanguage || "?") + "]")),
        };
      });
      return Object.assign(meta, { url: "https://mangadex.org/title/" + id, chapters: chapters });
    },
    async chapter(chapterId) {
      const atHome = await this.http.json(API + "/at-home/server/" + encodeURIComponent(chapterId), { headers: REQ_HEADERS });
      const base = atHome.baseUrl || "";
      const ch = atHome.chapter || {};
      const hash = ch.hash || "";
      const files = Array.isArray(ch.dataSaver) && ch.dataSaver.length ? ch.dataSaver : (Array.isArray(ch.data) ? ch.data : []);
      const folder = Array.isArray(ch.dataSaver) && ch.dataSaver.length ? "data-saver" : "data";
      return files.map(function (f) { return { url: base + "/" + folder + "/" + hash + "/" + f }; });
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "search", label: "搜索标题", hint: "输入漫画标题" },
      { key: "work", label: "作品更新", hint: "填写 MangaDex UUID" },
    ],
  });
  Aurora.register(def);
})();
