/* Clean-room AuroraCore plugin: cg51_article (article/feed) */
(function () {
  const BASE = "https://51cg1.com";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const cards = doc.querySelectorAll("article, .post-card, .post-item");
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
      items.push({
        id: m[1],
        title: Aurora.html.text(c.querySelector(".post-card-title, h2, h3")) || m[1],
        cover: img ? (img.getAttribute("data-xkrkllgl") || img.getAttribute("data-src") || img.getAttribute("src") || "") : "",
        mediaKind: "article",
      });
    }
    return { items: items, hasNext: items.length >= 10 };
  }
  const def = {
    key: "cg51_article",
    name: "51吃瓜资讯",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "article",
    category: "feed",
    color: "#F59E0B",
    description: "图文八卦吃瓜快讯与正文提取",
    homepage: BASE,
    domains: ["51cg1.com"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新" }, { key: "hot", label: "热榜" }],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const path = key === "hot" ? "/category/wpzz/" + (page > 1 ? page + "/" : "") : "/page/" + page + "/";
      const parsed = parseCards(await this.http.text(BASE + path));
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
      const title = Aurora.html.text(doc.querySelector("h1.post-title, h1")) || String(id);
      const bodyEl = doc.querySelector(".post-content, article");
      const paragraphs = bodyEl ? Aurora.html.paragraphs(bodyEl.innerHTML || "") : [];
      const imgs = doc.querySelectorAll(".post-content img").map(function (i) { return i.getAttribute("data-src") || i.getAttribute("src") || ""; }).filter(Boolean);
      return { id: String(id), title: title, cover: imgs[0] || "", url: url, description: paragraphs.slice(0, 2).join("\n"), tags: ["吃瓜"], chapters: [{ id: String(id), title: "正文" }], singleChapterId: String(id), mediaKind: "article" };
    },
    async textChapter(id) {
      const url = BASE + "/archives/" + encodeURIComponent(id) + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const bodyEl = doc.querySelector(".post-content, article");
      const text = bodyEl ? Aurora.html.paragraphs(bodyEl.innerHTML || "").join("\n\n") : "";
      const images = doc.querySelectorAll(".post-content img").map(function (i) { return i.getAttribute("data-src") || i.getAttribute("src") || ""; }).filter(Boolean);
      return { title: Aurora.html.text(doc.querySelector("h1.post-title, h1")) || String(id), text: text, images: images };
    },
  };
  Aurora.register(def);
})();
