/* Clean-room AuroraCore plugin: character_tavern (tavern/tavern) */
(function () {
  const BASE = "https://character-tavern.com";
  const DESKTOP_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
  function absUrl(raw) {
    const s = String(raw || "").trim();
    if (!s) return "";
    if (s.startsWith("//")) return "https:" + s;
    if (s.startsWith("/")) return BASE + s;
    return s;
  }
  function parseCatalogHtml(html) {
    const doc = Aurora.html.parse(html);
    const links = doc.querySelectorAll("a[href*='character/']");
    const items = [];
    const seen = new Set();
    for (let i = 0; i < links.length; i++) {
      const a = links[i];
      const href = a.getAttribute("href") || "";
      const norm = href.replace(/^https?:\/\/[^/]+/i, "").replace(/^\.+/, "");
      const m = /^\/character\/([^/?#]+)\/([^/?#]+)/.exec(norm);
      if (!m) continue;
      const author = m[1];
      const slug = m[2];
      if (author === "catalog" || author === "search") continue;
      const id = author + "/" + slug;
      if (seen.has(id)) continue;
      seen.add(id);
      const img = a.querySelector("img");
      const rawTitle = Aurora.html.text(a.querySelector("h2, h3, h4, .title")) || (img ? img.getAttribute("alt") : "") || slug.replace(/_/g, " ");
      items.push({
        id: id,
        title: String(rawTitle).trim(),
        author: author,
        cover: img ? absUrl(img.getAttribute("src") || img.getAttribute("data-src") || "") : "",
        description: Aurora.html.text(a.querySelector("p")).slice(0, 140),
        tags: ["Tavern V2"],
        mediaKind: "tavern",
      });
    }
    return { items: items, hasNext: items.length >= 16 };
  }
  const def = {
    key: "character_tavern",
    name: "Character Tavern",
    version: "1.2.0",
    minAppVersion: "2.20.0",
    type: "tavern",
    category: "tavern",
    color: "#6D28D9",
    description: "Character Card V2/V3 角色卡检索与导入",
    homepage: BASE,
    domains: ["character-tavern.com", "cards.character-tavern.com"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "popular",
    feeds: [{ key: "popular", label: "热门" }, { key: "new", label: "最新" }],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const path = key === "new" ? "/character/catalog?sort=newest&page=" + page : (page > 1 ? "/character/catalog?page=" + page : "/");
      const html = await this.http.text(BASE + path, { headers: { "User-Agent": DESKTOP_UA } });
      let parsed = parseCatalogHtml(html);
      if (parsed.items.length === 0 && path !== "/") {
        parsed = parseCatalogHtml(await this.http.text(BASE + "/", { headers: { "User-Agent": DESKTOP_UA } }));
      }
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim().toLowerCase();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const html = await this.http.text(BASE + "/character/catalog", {
        params: { query: kw, page: page },
        headers: { "User-Agent": DESKTOP_UA },
      });
      let parsed = parseCatalogHtml(html);
      if (parsed.items.length === 0) {
        const homeParsed = parseCatalogHtml(await this.http.text(BASE + "/", { headers: { "User-Agent": DESKTOP_UA } }));
        parsed = {
          items: kw ? homeParsed.items.filter(function (it) {
            return it.title.toLowerCase().includes(kw) || it.author.toLowerCase().includes(kw) || it.id.toLowerCase().includes(kw);
          }) : homeParsed.items,
          hasNext: false,
        };
      }
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const cleanId = String(id).replace(/^\/+/, "");
      const url = BASE + "/character/" + cleanId;
      const html = await this.http.text(url, { headers: { "User-Agent": DESKTOP_UA } });
      const doc = Aurora.html.parse(html);
      const ogTitle = doc.querySelector("meta[property='og:title']");
      const ogDesc = doc.querySelector("meta[property='og:description']");
      const ogImg = doc.querySelector("meta[property='og:image']");
      const title = (ogTitle && ogTitle.getAttribute("content")) || Aurora.html.text(doc.querySelector("h1")) || cleanId.split("/").pop() || cleanId;
      const description = (ogDesc && ogDesc.getAttribute("content")) || "";
      const cover = ogImg ? absUrl(ogImg.getAttribute("content") || "") : "";
      const author = cleanId.split("/")[0] || "";
      return {
        id: cleanId,
        title: title,
        author: author,
        description: description,
        cover: cover,
        url: url,
        tags: ["Tavern V2"],
        chapters: null,
        mediaKind: "tavern",
      };
    },
  };
  Aurora.register(def);
})();
