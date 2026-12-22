/* Clean-room AuroraCore plugin: tikporn_short (video/shortvideo) */
(function () {
  const BASE = "https://tik.porn";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const links = doc.querySelectorAll("a[href*='/video/']");
    const seen = new Set();
    for (let i = 0; i < links.length; i++) {
      const a = links[i];
      const href = a.getAttribute("href") || "";
      const m = /\/video\/([^/?#]+)/.exec(href);
      if (!m || seen.has(m[1])) continue;
      seen.add(m[1]);
      const img = a.querySelector("img");
      items.push({ id: m[1], title: Aurora.html.text(a) || (img ? img.getAttribute("alt") : "") || m[1], cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "", mediaKind: "video" });
    }
    return { items: items, hasNext: items.length >= 12 };
  }
  const def = {
    key: "tikporn_short",
    name: "TikPorn 竖屏",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "shortvideo",
    color: "#F43F5E",
    description: "竖屏短视频信息流",
    homepage: BASE,
    domains: ["tik.porn"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "webview", origin: BASE },
    defaultFeed: "trending",
    feeds: [{ key: "trending", label: "推荐" }, { key: "latest", label: "最新" }],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const path = key === "latest" ? "/latest?page=" + page : "/?page=" + page;
      const parsed = parseCards(await this.http.text(BASE + path));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseCards(await this.http.text(BASE + "/search", { params: { q: kw, page: page } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      return { id: String(id), title: String(id), cover: "", url: BASE + "/video/" + encodeURIComponent(id), tags: [], chapters: null, singleChapterId: "_", mediaKind: "video" };
    },
    async webVideo(id) {
      return { url: BASE + "/video/" + encodeURIComponent(id), headers: { Referer: BASE + "/" } };
    },
  };
  Aurora.register(def);
})();
