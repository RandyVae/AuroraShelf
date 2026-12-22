/* Clean-room AuroraCore gallery plugin: cosplaytele_com */
(function () {
  const BASE = "https://cosplaytele.com";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = doc.querySelectorAll("article, .box-text").slice(0, 24).map(function (el) {
      const a = el.querySelector("a[href]");
      const img = el.querySelector("img");
      if (!a) return null;
      const href = a.getAttribute("href") || "";
      const slug = href.replace(/^https?:\/\/[^/]+\//, "").replace(/\/+$/, "");
      if (!slug) return null;
      return {
        id: slug,
        title: Aurora.html.text(el.querySelector(".post-title, h2, h3, a")) || slug,
        cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "",
        url: href,
        mediaKind: "comic",
      };
    }).filter(Boolean);
    return { items: items, hasNext: Boolean(doc.querySelector(".next.page-numbers, a.next")) };
  }
  const def = {
    key: "cosplaytele_com",
    name: "CosplayTele 写真",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "gallery",
    color: "#D946EF",
    description: "CosplayTele 高清写真套图画廊",
    homepage: BASE,
    domains: ["cosplaytele.com"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新套图" }],
    async feed(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const html = await this.http.text(page > 1 ? (BASE + "/page/" + page + "/") : BASE + "/");
      const parsed = parseCards(html);
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const html = await this.http.text(BASE + "/", { params: { s: kw, paged: page } });
      const parsed = parseCards(html);
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const url = BASE + "/" + String(id).replace(/^\/+/, "") + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      return {
        id: String(id),
        title: Aurora.html.text(doc.querySelector("h1.entry-title, h1")) || id,
        url: url,
        chapters: null,
        singleChapterId: String(id),
      };
    },
    async chapter(id) {
      const url = BASE + "/" + String(id).replace(/^\/+/, "") + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      return doc.querySelectorAll(".entry-content img, .gallery img").map(function (img) {
        return { url: img.getAttribute("data-src") || img.getAttribute("src") || "", headers: { Referer: url } };
      }).filter(function (x) { return x.url.startsWith("https://"); });
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "search", label: "关键词", hint: "输入角色或模特名" }],
  });
  Aurora.register(def);
})();
