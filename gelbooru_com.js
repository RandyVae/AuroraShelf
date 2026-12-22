/* Clean-room AuroraCore gallery plugin: gelbooru_com */
(function () {
  const BASE = "https://gelbooru.com";
  const DESKTOP_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
  function parseListHtml(html) {
    const doc = Aurora.html.parse(html);
    const links = doc.querySelectorAll("a[href*='s=view'][href*='id=']");
    const items = [];
    const seen = new Set();
    for (let i = 0; i < links.length; i++) {
      const a = links[i];
      const href = a.getAttribute("href") || "";
      const m = /[?&]id=(\d+)/.exec(href);
      if (!m || seen.has(m[1])) continue;
      seen.add(m[1]);
      const img = a.querySelector("img");
      const rawTags = img ? (img.getAttribute("title") || "") : "";
      const tags = rawTags.split(/\s+/).filter(Boolean).slice(0, 12);
      const cover = img ? (img.getAttribute("src") || "") : "";
      items.push({
        id: m[1],
        title: tags.slice(0, 4).join(" ") || ("Gelbooru #" + m[1]),
        cover: cover.startsWith("//") ? "https:" + cover : cover,
        tags: tags,
        url: BASE + "/index.php?page=post&s=view&id=" + m[1],
        mediaKind: "comic",
      });
    }
    return items;
  }
  const def = {
    key: "gelbooru_com",
    name: "Gelbooru 图库",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "gallery",
    color: "#0EA5E9",
    description: "Gelbooru 公共图库浏览与标签订阅",
    homepage: BASE,
    domains: ["gelbooru.com", "img3.gelbooru.com", "img4.gelbooru.com"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新" }],
    async feed(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const pid = (page - 1) * 42;
      const html = await this.http.text(BASE + "/index.php", {
        params: { page: "post", s: "list", tags: "all", pid: pid },
        headers: { "User-Agent": DESKTOP_UA },
      });
      const items = parseListHtml(html);
      return { items: items, page: page, hasNext: items.length >= 20 };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const pid = (page - 1) * 42;
      const html = await this.http.text(BASE + "/index.php", {
        params: { page: "post", s: "list", tags: kw, pid: pid },
        headers: { "User-Agent": DESKTOP_UA },
      });
      const items = parseListHtml(html);
      return { items: items, page: page, hasNext: items.length >= 20 };
    },
    async detail(id) {
      const url = BASE + "/index.php?page=post&s=view&id=" + encodeURIComponent(id);
      const html = await this.http.text(url, { headers: { "User-Agent": DESKTOP_UA } });
      const doc = Aurora.html.parse(html);
      const img = doc.querySelector("#image");
      const rawSrc = img ? (img.getAttribute("src") || "") : "";
      const cover = rawSrc.startsWith("//") ? "https:" + rawSrc : rawSrc;
      const tags = doc.querySelectorAll("#tag-list li a").map(function (a) { return Aurora.html.text(a); }).filter(Boolean).slice(0, 20);
      return {
        id: String(id),
        title: tags.slice(0, 4).join(" ") || ("Gelbooru #" + id),
        cover: cover,
        tags: tags,
        url: url,
        chapters: null,
        singleChapterId: String(id),
        mediaKind: "comic",
      };
    },
    async chapter(id) {
      const url = BASE + "/index.php?page=post&s=view&id=" + encodeURIComponent(id);
      const html = await this.http.text(url, { headers: { "User-Agent": DESKTOP_UA } });
      const doc = Aurora.html.parse(html);
      const origLink = doc.querySelector("a[href*='/images/']");
      const img = doc.querySelector("#image");
      let target = (origLink && origLink.getAttribute("href")) || (img && img.getAttribute("src")) || "";
      if (target.startsWith("//")) target = "https:" + target;
      return target ? [{ url: target, headers: { Referer: BASE + "/" } }] : [];
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "search", label: "标签", hint: "例如 stockings" }],
  });
  Aurora.register(def);
})();
