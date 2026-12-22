/* Clean-room AuroraCore comic plugin: ehentai_org */
(function () {
  const BASE = "https://e-hentai.org";
  function parseList(html) {
    const doc = Aurora.html.parse(html);
    const links = doc.querySelectorAll("td.gl3c a, .gl1t a");
    const items = [];
    const seen = new Set();
    for (let i = 0; i < links.length; i++) {
      const a = links[i];
      const href = a.getAttribute("href") || "";
      const m = /\/g\/(\d+)\/([0-9a-f]+)\/?/i.exec(href);
      if (!m) continue;
      const id = m[1] + "/" + m[2];
      if (seen.has(id)) continue;
      seen.add(id);
      const title = Aurora.html.text(a.querySelector(".glink")) || Aurora.html.text(a) || id;
      items.push({ id: id, title: title, url: href, mediaKind: "comic" });
    }
    return { items: items, hasNext: Boolean(doc.querySelector("a#dnext, .ptt td:last-child a")) };
  }
  const def = {
    key: "ehentai_org",
    name: "E-Hentai",
    version: "1.0.0",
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
      return { id: String(id), title: title, url: BASE + "/g/" + id + "/", tags: tags, chapters: null, singleChapterId: String(id) };
    },
    async chapter(id) {
      const html = await this.http.text(BASE + "/g/" + id + "/");
      const doc = Aurora.html.parse(html);
      const imgs = doc.querySelectorAll("#gdt a");
      return imgs.slice(0, 20).map(function (a) { return { url: a.getAttribute("href") || "" }; }).filter(function (x) { return Boolean(x.url); });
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
