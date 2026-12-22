/* Clean-room AuroraCore plugin: koreanbj_vod (video/recording) */
(function () {
  const BASE = "https://koreanbj.club";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const cards = doc.querySelectorAll("article, .video-block, .item");
    const seen = new Set();
    for (let i = 0; i < cards.length; i++) {
      const c = cards[i];
      const a = c.querySelector("a[href]");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      if (!href.startsWith(BASE) && !href.startsWith("/")) continue;
      const id = href.replace(BASE, "").replace(/^\/+|\/+$/g, "");
      if (!id || seen.has(id)) continue;
      seen.add(id);
      const img = c.querySelector("img");
      items.push({ id: id, title: Aurora.html.text(c.querySelector("h2, h3, .title")) || id, cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "", mediaKind: "video" });
    }
    return { items: items, hasNext: items.length >= 12 };
  }
  const def = {
    key: "koreanbj_vod",
    name: "KoreanBJ 录播",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "recording",
    color: "#14B8A6",
    description: "韩语直播回放与录播归档",
    homepage: BASE,
    domains: ["koreanbj.club"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "webview", origin: BASE },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新录播" }],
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
      return { id: String(id), title: String(id), cover: "", url: BASE + "/" + String(id).replace(/^\/+/, "") + "/", tags: ["VOD"], chapters: null, singleChapterId: "_", mediaKind: "video" };
    },
    async webVideo(id) {
      return { url: BASE + "/" + String(id).replace(/^\/+/, "") + "/", headers: { Referer: BASE + "/" } };
    },
  };
  Aurora.enableUpdateSubscriptions(def, { dimensions: [{ key: "search", label: "主播名", hint: "输入韩语 BJ 昵称" }] });
  Aurora.register(def);
})();
