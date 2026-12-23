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
      let cover = bg ? String(bg.getAttribute("x-bg-loader-url") || bg.getAttribute("data-src") || "").trim() : "";
      if (!cover || cover.startsWith("data:")) {
        const img = c.querySelector("img");
        if (img) {
          const attrs = ["data-xkrkllgl", "data-src", "src"];
          for (let j = 0; j < attrs.length; j++) {
            const val = String(img.getAttribute(attrs[j]) || "").trim();
            if (val && !val.startsWith("data:") && val.indexOf("/usr/themes/") < 0) {
              cover = val;
              break;
            }
          }
        }
      }
      if (cover.startsWith("//")) cover = "https:" + cover;
      else if (cover.startsWith("/")) cover = BASE + cover;
      items.push({
        id: m[1],
        title: Aurora.html.text(c.querySelector(".post-card-title, h2, h3")) || m[1],
        cover: cover,
        mediaKind: "article",
      });
    }
    return { items: items, hasNext: items.length >= 10 };
  }
  const def = {
    key: "cg51_article",
    name: "51吃瓜资讯",
    version: "1.0.1",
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
      const adRe = /(空降约炮|PG游戏|开元棋牌|澳门永利|官方博彩|3元\s*VPN)/i;
      const paragraphs = (bodyEl ? Aurora.html.paragraphs(bodyEl.innerHTML || "") : []).filter(function (p) { return p && !adRe.test(p); });
      const imgs = doc.querySelectorAll(".post-content img").map(function (i) {
        return String(i.getAttribute("data-xkrkllgl") || i.getAttribute("data-src") || i.getAttribute("src") || "").trim();
      }).filter(function (u) { return u && !u.startsWith("data:") && u.indexOf("/usr/themes/") < 0; });
      return { id: String(id), title: title, cover: imgs[0] || "", url: url, description: paragraphs.slice(0, 2).join("\n"), tags: ["吃瓜"], chapters: [{ id: String(id), title: "正文" }], singleChapterId: String(id), mediaKind: "article" };
    },
    async textChapter(id) {
      const url = BASE + "/archives/" + encodeURIComponent(id) + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const bodyEl = doc.querySelector(".post-content, article");
      const adRe = /(空降约炮|PG游戏|开元棋牌|澳门永利|官方博彩|3元\s*VPN)/i;
      const text = (bodyEl ? Aurora.html.paragraphs(bodyEl.innerHTML || "") : []).filter(function (p) { return p && !adRe.test(p); }).join("\n\n");
      const images = doc.querySelectorAll(".post-content img").map(function (i) {
        return String(i.getAttribute("data-xkrkllgl") || i.getAttribute("data-src") || i.getAttribute("src") || "").trim();
      }).filter(function (u) { return u && !u.startsWith("data:") && u.indexOf("/usr/themes/") < 0; });
      return { title: Aurora.html.text(doc.querySelector("h1.post-title, h1")) || String(id), text: text, images: images };
    },
  };
  Aurora.register(def);
})();
