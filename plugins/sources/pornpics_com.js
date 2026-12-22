/* Clean-room AuroraCore gallery plugin: pornpics_com */
(function () {
  const BASE = "https://www.pornpics.com";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = doc.querySelectorAll("li.thumbwook a.rel-link").slice(0, 24).map(function (a) {
      const href = a.getAttribute("href") || "";
      const img = a.querySelector("img");
      const slug = href.replace(/^https?:\/\/[^/]+\/galleries\//, "").replace(/\/+$/, "");
      if (!slug) return null;
      return {
        id: slug,
        title: (img && img.getAttribute("alt")) || slug,
        cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "",
        url: href.startsWith("http") ? href : BASE + href,
        mediaKind: "comic",
      };
    }).filter(Boolean);
    return { items: items, hasNext: items.length >= 16 };
  }
  const def = {
    key: "pornpics_com",
    name: "PornPics 图集",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "gallery",
    color: "#F97316",
    description: "PornPics 分类高清图集画廊",
    homepage: BASE,
    domains: ["www.pornpics.com", "pornpics.com", "cdni.pornpics.com"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "popular",
    feeds: [
      { key: "popular", label: "热门" },
      { key: "recent", label: "最新" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const path = key === "recent" ? "/recent/" : "/popular/";
      const html = await this.http.text(BASE + path, { params: page > 1 ? { offset: (page - 1) * 20 } : undefined });
      const parsed = parseCards(html);
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      if (!kw) return { items: [], hasNext: false };
      const html = await this.http.text(BASE + "/search/srch.php", { params: { q: kw, lang: "en" } });
      const parsed = parseCards(html);
      return { items: parsed.items, hasNext: false };
    },
    async detail(id) {
      const url = BASE + "/galleries/" + String(id).replace(/^\/+/, "") + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      return { id: String(id), title: Aurora.html.text(doc.querySelector("h1")) || id, url: url, chapters: null, singleChapterId: String(id) };
    },
    async chapter(id) {
      const url = BASE + "/galleries/" + String(id).replace(/^\/+/, "") + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      return doc.querySelectorAll("li.thumbwook a").map(function (a) {
        return { url: a.getAttribute("href") || "", headers: { Referer: url } };
      }).filter(function (x) { return x.url.startsWith("https://"); });
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "search", label: "关键词", hint: "输入关键词" }],
  });
  Aurora.register(def);
})();
