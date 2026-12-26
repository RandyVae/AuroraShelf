/* Clean-room AuroraCore gallery plugin: cosplaytele_com */
(function () {
  const BASE = "https://cosplaytele.com";
  const BAD_IMG_RE = /(?:logo|avatar|icon|emoji|wp-content\/themes)/i;

  function pickImg(img) {
    if (!img) return "";
    const raw = String(img.getAttribute("data-src") || img.getAttribute("data-lazy-src") || img.getAttribute("src") || "").trim();
    if (!raw || raw.startsWith("data:") || BAD_IMG_RE.test(raw)) return "";
    if (raw.startsWith("//")) return "https:" + raw;
    if (raw.startsWith("/")) return BASE + raw;
    return raw;
  }

  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const seen = new Set();
    const items = [];
    const cards = doc.querySelectorAll(".col.post-item, .box-blog-post, article");
    for (let i = 0; i < cards.length && items.length < 24; i++) {
      const el = cards[i];
      const a = el.querySelector(".box-image a[href], .post-title a[href], a[href]");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      if (!href.startsWith(BASE) && !href.startsWith("/")) continue;
      const slug = href.replace(/^https?:\/\/[^/]+\//, "").replace(/^\/+/, "").replace(/\/+$/, "");
      if (!slug || seen.has(slug) || /^(?:page|category|tag|author)\//i.test(slug)) continue;
      seen.add(slug);
      const img = el.querySelector(".box-image img, img");
      const title = Aurora.html.text(el.querySelector(".post-title, h2, h3, .box-text a")) ||
        String(a.getAttribute("aria-label") || "").trim() ||
        slug;
      items.push({
        id: slug,
        title: title,
        cover: pickImg(img),
        url: href.startsWith("http") ? href : (BASE + "/" + slug + "/"),
        mediaKind: "comic",
      });
    }
    return { items: items, hasNext: Boolean(doc.querySelector(".next.page-numbers, a.next")) };
  }

  const def = {
    key: "cosplaytele_com",
    name: "CosplayTele 写真",
    version: "1.1.0",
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
      const firstImg = doc.querySelector(".gallery-item img, .gallery-icon img, .gallery img");
      return {
        id: String(id),
        title: Aurora.html.text(doc.querySelector("h1.entry-title, h1")) || id,
        cover: pickImg(firstImg),
        url: url,
        chapters: null,
        singleChapterId: String(id),
      };
    },
    async chapter(id) {
      const url = BASE + "/" + String(id).replace(/^\/+/, "") + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      let imgs = doc.querySelectorAll(".gallery-item img, .gallery-icon img, .gallery img");
      if (!imgs.length) imgs = doc.querySelectorAll(".entry-content img");
      const seen = new Set();
      const pages = [];
      for (let i = 0; i < imgs.length; i++) {
        const u = pickImg(imgs[i]);
        if (!u || !u.startsWith("https://") || seen.has(u)) continue;
        seen.add(u);
        pages.push({ url: u, headers: { Referer: url } });
      }
      return { pages: pages };
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "search", label: "关键词", hint: "输入角色或模特名" }],
  });
  Aurora.register(def);
})();
