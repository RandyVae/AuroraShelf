/* Clean-room AuroraCore plugin: heiliao_article (article/feed) */
(function () {
  const BASE = "https://heiliao.com";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const cards = doc.querySelectorAll(".video-item, article, .post-card");
    const seen = new Set();
    for (let i = 0; i < cards.length; i++) {
      const c = cards[i];
      const a = c.querySelector("a[href*='/archives/']");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      const m = /\/archives\/(\d+)/.exec(href);
      if (!m || seen.has(m[1])) continue;
      seen.add(m[1]);
      const img = c.querySelector("img");
      items.push({ id: m[1], title: Aurora.html.text(c.querySelector(".title, h2, h3")) || m[1], cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "", mediaKind: "article" });
    }
    return { items: items, hasNext: items.length >= 10 };
  }
  const def = {
    key: "heiliao_article",
    name: "黑料不打烊",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "article",
    category: "feed",
    color: "#334155",
    description: "图文资讯专栏与纯净阅读模式",
    homepage: BASE,
    domains: ["heiliao.com"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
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
      const parsed = parseCards(await this.http.text(BASE + "/search/" + encodeURIComponent(kw) + "/" + page + "/"));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const url = BASE + "/archives/" + encodeURIComponent(id) + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const bodyEl = doc.querySelector(".post-content, article");
      return { id: String(id), title: Aurora.html.text(doc.querySelector("h1")) || String(id), cover: "", url: url, description: bodyEl ? Aurora.html.paragraphs(bodyEl.innerHTML || "").slice(0, 2).join("\n") : "", tags: ["资讯"], chapters: [{ id: String(id), title: "正文" }], singleChapterId: String(id), mediaKind: "article" };
    },
    async textChapter(id) {
      const url = BASE + "/archives/" + encodeURIComponent(id) + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const bodyEl = doc.querySelector(".post-content, article");
      const text = bodyEl ? Aurora.html.paragraphs(bodyEl.innerHTML || "").join("\n\n") : "";
      const images = doc.querySelectorAll(".post-content img").map(function (i) { return i.getAttribute("data-src") || i.getAttribute("src") || ""; }).filter(Boolean);
      return { title: Aurora.html.text(doc.querySelector("h1")) || String(id), text: text, images: images };
    },
  };
  Aurora.register(def);
})();
