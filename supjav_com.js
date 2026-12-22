/* Clean-room AuroraCore plugin: supjav_com (video/jav) */
(function () {
  const BASE = "https://supjav.com";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const posts = doc.querySelectorAll(".posts .post, article.post");
    for (let i = 0; i < posts.length; i++) {
      const p = posts[i];
      const a = p.querySelector("a[href]");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      const m = /\/(\d+)\.html/.exec(href);
      if (!m) continue;
      const img = p.querySelector("img");
      const title = Aurora.html.text(p.querySelector("h3 a, .title")) || (img ? img.getAttribute("alt") : "") || m[1];
      const codeMatch = /\b([A-Za-z]{2,8}-\d{2,6})\b/.exec(title);
      items.push({
        id: m[1],
        title: title,
        cover: img ? (img.getAttribute("data-original") || img.getAttribute("src") || "") : "",
        workCode: codeMatch ? codeMatch[1].toUpperCase() : undefined,
        mediaKind: "video",
      });
    }
    return { items: items, hasNext: items.length >= 16 };
  }
  const def = {
    key: "supjav_com",
    name: "Supjav",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "jav",
    color: "#F97316",
    description: "JAV 高清番号聚合检索",
    homepage: BASE,
    domains: ["supjav.com"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "webview", origin: BASE },
    defaultFeed: "latest",
    feeds: [
      { key: "latest", label: "最新" },
      { key: "popular", label: "热门" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const path = key === "popular" ? "/zh/popular/page/" + page : "/zh/page/" + page;
      const parsed = parseCards(await this.http.text(BASE + path));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const parsed = parseCards(await this.http.text(BASE + "/zh/page/" + page, { params: { s: kw } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const url = BASE + "/zh/" + encodeURIComponent(id) + ".html";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const tags = doc.querySelectorAll(".cats a, .tags a").map(function (a) { return Aurora.html.text(a); }).filter(Boolean);
      return { id: String(id), title: Aurora.html.text(doc.querySelector("h1.post-title, h1")) || String(id), cover: "", url: url, tags: tags, chapters: null, singleChapterId: "_", mediaKind: "video" };
    },
    async webVideo(id) {
      return { url: BASE + "/zh/" + encodeURIComponent(id) + ".html", headers: { Referer: BASE + "/" } };
    },
  };
  Aurora.enableUpdateSubscriptions(def, { dimensions: [{ key: "code", label: "完整番号", hint: "例如 SSIS-001" }, { key: "search", label: "关键词", hint: "输入演员或厂牌" }] });
  Aurora.register(def);
})();
