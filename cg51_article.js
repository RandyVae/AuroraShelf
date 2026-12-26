/* Clean-room AuroraCore plugin: cg51_article (article/feed) */
(function () {
  const BASE = "https://51cg1.com";
  const IMG_ATTRS = ["z-image-loader-url", "data-xkrkllgl", "data-src", "src"];
  const AD_RE = /(空降约炮|PG游戏|开元棋牌|澳门永利|官方博彩|3元\s*VPN)/i;

  function normalizeImg(raw) {
    const s = String(raw || "").trim();
    if (!s || s.startsWith("data:") || s.indexOf("/usr/themes/") >= 0) return "";
    if (s.startsWith("//")) return "https:" + s;
    if (s.startsWith("/")) return BASE + s;
    return s;
  }

  function extractImg(img) {
    if (!img) return "";
    for (let j = 0; j < IMG_ATTRS.length; j++) {
      const val = normalizeImg(img.getAttribute(IMG_ATTRS[j]));
      if (val) return val;
    }
    return "";
  }

  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const cards = doc.querySelectorAll("article, .post-card, .post-item");
    const seen = new Set();
    for (let i = 0; i < cards.length; i++) {
      const c = cards[i];
      const cls = String(c.getAttribute("class") || "");
      if (cls.indexOf("ad-item") >= 0) continue;
      const a = c.querySelector("a[href*='/archives/']");
      if (!a) continue;
      if (String(a.getAttribute("rel") || "").indexOf("sponsored") >= 0) continue;
      const href = a.getAttribute("href") || "";
      const m = /\/archives\/(\d+)/.exec(href);
      if (!m || seen.has(m[1])) continue;
      seen.add(m[1]);
      const bg = c.querySelector(".blog-background");
      let cover = bg ? normalizeImg(bg.getAttribute("x-bg-loader-url") || bg.getAttribute("z-image-loader-url") || bg.getAttribute("data-src") || "") : "";
      if (!cover) cover = extractImg(c.querySelector("img"));
      items.push({
        id: m[1],
        title: Aurora.html.text(c.querySelector(".post-card-title, h2, h3")) || m[1],
        cover: cover,
        mediaKind: "article",
      });
    }
    return { items: items, hasNext: items.length >= 10 };
  }

  function extractBodyImages(doc) {
    const seen = new Set();
    const out = [];
    doc.querySelectorAll(".post-content img, .editormd-preview img").forEach(function (img) {
      const u = extractImg(img);
      if (u && !seen.has(u)) {
        seen.add(u);
        out.push(u);
      }
    });
    return out;
  }

  const def = {
    key: "cg51_article",
    name: "51吃瓜资讯",
    version: "1.0.2",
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
      const bodyEl = doc.querySelector(".post-content, .editormd-preview, article");
      const paragraphs = (bodyEl ? Aurora.html.paragraphs(bodyEl.innerHTML || "") : []).filter(function (p) { return p && !AD_RE.test(p); });
      const imgs = extractBodyImages(doc);
      return { id: String(id), title: title, cover: imgs[0] || "", url: url, description: paragraphs.slice(0, 2).join("\n"), tags: ["吃瓜"], chapters: [{ id: String(id), title: "正文" }], singleChapterId: String(id), mediaKind: "article" };
    },
    async textChapter(id) {
      const url = BASE + "/archives/" + encodeURIComponent(id) + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const bodyEl = doc.querySelector(".post-content, .editormd-preview, article");
      const text = (bodyEl ? Aurora.html.paragraphs(bodyEl.innerHTML || "") : []).filter(function (p) { return p && !AD_RE.test(p); }).join("\n\n");
      const images = extractBodyImages(doc);
      return { title: Aurora.html.text(doc.querySelector("h1.post-title, h1")) || String(id), text: text, images: images };
    },
  };
  Aurora.register(def);
})();
