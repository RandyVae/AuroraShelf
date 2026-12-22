/* Clean-room AuroraCore plugin: fyptt_short (video/shortvideo) */
(function () {
  const BASE = "https://fyptt.to";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const cards = doc.querySelectorAll("a[href*='/']");
    const seen = new Set();
    for (let i = 0; i < cards.length; i++) {
      const a = cards[i];
      const href = a.getAttribute("href") || "";
      const m = /fyptt\.to\/(\d+)\//.exec(href);
      if (!m || seen.has(m[1])) continue;
      seen.add(m[1]);
      const img = a.querySelector("img");
      items.push({ id: m[1], title: Aurora.html.text(a) || (img ? img.getAttribute("alt") : "") || m[1], cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "", mediaKind: "video" });
    }
    return { items: items, hasNext: items.length >= 12 };
  }
  const def = {
    key: "fyptt_short",
    name: "FYPTT 短视频",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "shortvideo",
    color: "#A855F7",
    description: "垂直瀑布流短视频聚合",
    homepage: BASE,
    domains: ["fyptt.to"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "webview", origin: BASE },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新" }],
    async feed(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseCards(await this.http.text(BASE + "/page/" + page + "/"));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseCards(await this.http.text(BASE + "/page/" + page + "/", { params: { s: kw } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      return { id: String(id), title: String(id), cover: "", url: BASE + "/" + encodeURIComponent(id) + "/", tags: [], chapters: null, singleChapterId: "_", mediaKind: "video" };
    },
    async webVideo(id) {
      return { url: BASE + "/" + encodeURIComponent(id) + "/", headers: { Referer: BASE + "/" } };
    },
  };
  Aurora.register(def);
})();
