/* Clean-room AuroraCore plugin: heiliao_article (article/feed) */
(function () {
  const BASE = "https://heiliao.com";
  const IMG_ATTRS = ["z-image-loader-url", "data-xkrkllgl", "data-src", "src"];
  const PROMO_RE = /(?:hlwj|heiliao88|立即下载官方|商务合作|email-protection|wtsnnrus)/i;

  function normalizeImg(raw) {
    let s = String(raw || "").trim();
    if (!s || s.startsWith("data:") || s.indexOf("/usr/themes/") >= 0) return "";
    if (s.startsWith("//")) return "https:" + s;
    if (s.startsWith("/")) return BASE + s;
    return s;
  }

  function extractImg(img) {
    if (!img) return "";
    for (let i = 0; i < IMG_ATTRS.length; i++) {
      const val = normalizeImg(img.getAttribute(IMG_ATTRS[i]));
      if (val) return val;
    }
    return "";
  }

  function stripPromoBlocks(html) {
    return String(html || "").replace(/<blockquote\b[^>]*>[\s\S]*?<\/blockquote>/gi, function (block) {
      return PROMO_RE.test(block) ? "" : block;
    });
  }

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
      const title = Aurora.html.text(c.querySelector(".title, .video-item-title, h2, h3")) ||
        (img ? String(img.getAttribute("alt") || "").trim() : "") ||
        m[1];
      items.push({ id: m[1], title: title, cover: extractImg(img), mediaKind: "article" });
    }
    return { items: items, hasNext: items.length >= 10 };
  }

  function extractArticleImages(bodyEl, doc) {
    const source = bodyEl || doc;
    const seen = new Set();
    const images = [];
    source.querySelectorAll("img").forEach(function (img) {
      const url = extractImg(img);
      if (url && !seen.has(url)) {
        seen.add(url);
        images.push(url);
      }
    });
    return images;
  }

  const def = {
    key: "heiliao_article",
    name: "黑料不打烊",
    version: "1.1.0",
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
      const bodyEl = doc.querySelector(".editormd-preview, .post-content, article");
      const cleanHtml = bodyEl ? stripPromoBlocks(bodyEl.innerHTML || "") : "";
      const paragraphs = cleanHtml ? Aurora.html.paragraphs(cleanHtml).filter(function (p) { return p && !PROMO_RE.test(p); }) : [];
      const images = extractArticleImages(bodyEl, doc);
      return {
        id: String(id),
        title: Aurora.html.text(doc.querySelector("h1.post-title, h1")) || String(id),
        cover: images[0] || "",
        url: url,
        description: paragraphs.slice(0, 2).join("\n"),
        tags: ["资讯"],
        chapters: [{ id: String(id), title: "正文" }],
        singleChapterId: String(id),
        mediaKind: "article",
      };
    },
    async textChapter(id) {
      const url = BASE + "/archives/" + encodeURIComponent(id) + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const bodyEl = doc.querySelector(".editormd-preview, .post-content, article");
      const cleanHtml = bodyEl ? stripPromoBlocks(bodyEl.innerHTML || "") : "";
      const text = cleanHtml ? Aurora.html.paragraphs(cleanHtml).filter(function (p) { return p && !PROMO_RE.test(p); }).join("\n\n") : "";
      const images = extractArticleImages(bodyEl, doc);
      return { title: Aurora.html.text(doc.querySelector("h1.post-title, h1")) || String(id), text: text, images: images };
    },
  };
  Aurora.register(def);
})();
