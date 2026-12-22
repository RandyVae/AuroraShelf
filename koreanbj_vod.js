/* Clean-room AuroraCore plugin: koreanbj_vod (video/recording) */
(function () {
  const BASE = "https://koreanbj.club";
  const DESKTOP_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const cards = doc.querySelectorAll("article.loop-video, article, .video-block, .item");
    const seen = new Set();
    for (let i = 0; i < cards.length; i++) {
      const c = cards[i];
      const a = c.querySelector("a[href*='/video/'], a[href]");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      if (!/^https:\/\/(?:[a-z0-9-]+\.)?koreanbj\.club\//i.test(href) && !href.startsWith("/")) continue;
      const normalized = href.replace(/^https:\/\/(?:[a-z0-9-]+\.)?koreanbj\.club/i, "");
      if (/^\/(?:login|registration|categories|tags|models)\/?/i.test(normalized)) continue;
      const id = normalized.replace(/^\/+|\/+$/g, "");
      if (!id || seen.has(id)) continue;
      seen.add(id);
      const img = c.querySelector("img");
      items.push({
        id: id,
        title: Aurora.html.text(c.querySelector("header .entry-title, h2, h3, .title")) || (a.getAttribute("title") || id),
        cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "",
        mediaKind: "video",
      });
    }
    return { items: items, hasNext: items.length >= 12 };
  }
  const def = {
    key: "koreanbj_vod",
    name: "KoreanBJ 录播",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "recording",
    color: "#14B8A6",
    description: "韩语直播回放与录播归档",
    homepage: BASE,
    domains: ["koreanbj.club", "ww1.koreanbj.club"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "webview", origin: BASE },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新录播" }],
    async feed(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const path = page > 1 ? ("/page/" + page + "/") : "/";
      const parsed = parseCards(await this.http.text(BASE + path, { headers: { "User-Agent": DESKTOP_UA } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseCards(await this.http.text(BASE + "/page/" + page + "/", { params: { s: kw }, headers: { "User-Agent": DESKTOP_UA } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const clean = String(id).replace(/^\/+/, "");
      return { id: String(id), title: decodeURIComponent(clean.split("/").pop() || clean), cover: "", url: BASE + "/" + clean + "/", tags: ["VOD"], chapters: null, singleChapterId: "_", mediaKind: "video" };
    },
    async webVideo(id) {
      const clean = String(id).replace(/^\/+/, "");
      return { url: BASE + "/" + clean + "/", headers: { Referer: BASE + "/" } };
    },
  };
  Aurora.enableUpdateSubscriptions(def, { dimensions: [{ key: "search", label: "主播名", hint: "输入韩语 BJ 昵称" }] });
  Aurora.register(def);
})();
