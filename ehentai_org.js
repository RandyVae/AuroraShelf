/* Clean-room AuroraCore comic plugin: ehentai_org */
(function () {
  const BASE = "https://e-hentai.org";

  function parseList(html) {
    const doc = Aurora.html.parse(html);
    const rows = doc.querySelectorAll("table.itg tr, .gl1t");
    const items = [];
    const seen = new Set();
    for (let i = 0; i < rows.length; i++) {
      const row = rows[i];
      const a = row.querySelector("td.gl3c a, a[href*='/g/']");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      const m = /\/g\/(\d+)\/([0-9a-f]+)\/?/i.exec(href);
      if (!m) continue;
      const id = m[1] + "/" + m[2];
      if (seen.has(id)) continue;
      seen.add(id);
      const title = Aurora.html.text(a.querySelector(".glink") || row.querySelector(".glink")) || Aurora.html.text(a) || id;
      const img = row.querySelector(".glthumb img, img");
      const rawCover = img ? String(img.getAttribute("data-src") || img.getAttribute("src") || "").trim() : "";
      const cover = rawCover.startsWith("https://") ? rawCover : (rawCover.startsWith("//") ? "https:" + rawCover : "");
      items.push({ id: id, title: title, cover: cover, url: href, mediaKind: "comic" });
    }
    return { items: items, hasNext: Boolean(doc.querySelector("a#dnext, .ptt td:last-child a")) };
  }

  const def = {
    key: "ehentai_org",
    name: "E-Hentai",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "doujin",
    color: "#8F5A4E",
    description: "E-Hentai 同人志检索与画廊更新追踪",
    homepage: BASE,
    domains: ["e-hentai.org", "ehgt.org", "api.e-hentai.org"],
    linkPatterns: ["e-hentai\\.org/g/(\\d+/[0-9a-f]+)"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "popular",
    feeds: [
      { key: "popular", label: "热门" },
      { key: "latest", label: "最新" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const url = key === "popular" ? BASE + "/popular" : (BASE + "/?page=" + (page - 1));
      const html = await this.http.text(url);
      const parsed = parseList(html);
      return { items: parsed.items, page: page, hasNext: key !== "popular" && parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const html = await this.http.text(BASE + "/", { params: { f_search: kw, page: page - 1 } });
      const parsed = parseList(html);
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const html = await this.http.text(BASE + "/g/" + id + "/");
      const doc = Aurora.html.parse(html);
      const title = Aurora.html.text(doc.querySelector("#gn")) || id;
      const tags = doc.querySelectorAll("#taglist a").map(function (a) { return Aurora.html.text(a); }).filter(Boolean);
      let cover = "";
      const gd1Div = doc.querySelector("#gd1 div");
      if (gd1Div) {
        const bgM = /url\((https?:\/\/[^)\s"']+)\)/i.exec(gd1Div.getAttribute("style") || "");
        if (bgM) cover = bgM[1];
      }
      if (!cover) {
        const gd1Img = doc.querySelector("#gd1 img");
        if (gd1Img) cover = gd1Img.getAttribute("src") || "";
      }
      return { id: String(id), title: title, cover: cover, url: BASE + "/g/" + id + "/", tags: tags, chapters: null, singleChapterId: String(id) };
    },
    async chapter(id) {
      const html = await this.http.text(BASE + "/g/" + id + "/");
      const doc = Aurora.html.parse(html);
      const viewerUrls = doc.querySelectorAll("#gdt a")
        .map(function (a) { return String(a.getAttribute("href") || "").trim(); })
        .filter(function (u) { return u.indexOf("/s/") >= 0; })
        .slice(0, 20);
      const http = this.http;
      const pages = await Aurora.utils.mapLimit(viewerUrls, 4, async function (viewerUrl) {
        try {
          const vHtml = await http.text(viewerUrl, { headers: { Referer: BASE + "/g/" + id + "/" } });
          const vDoc = Aurora.html.parse(vHtml);
          const img = vDoc.querySelector("img#img");
          const src = img ? String(img.getAttribute("src") || "").trim() : "";
          if (!src || src.indexOf("509.gif") >= 0) return null;
          return { url: src, headers: { Referer: viewerUrl } };
        } catch (_) {
          return null;
        }
      });
      return { pages: pages.filter(Boolean) };
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "search", label: "搜索词/标签", hint: "例如 chinese stockings" },
      { key: "tag", label: "标签", hint: "例如 female:stockings" },
    ],
  });
  Aurora.register(def);
})();
