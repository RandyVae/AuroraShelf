/* Clean-room AuroraCore plugin: character_tavern (tavern/tavern) */
(function () {
  const BASE = "https://character-tavern.com";
  const def = {
    key: "character_tavern",
    name: "Character Tavern",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "tavern",
    category: "tavern",
    color: "#6D28D9",
    description: "Character Card V2/V3 角色卡检索与导入",
    homepage: BASE,
    domains: ["character-tavern.com"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "popular",
    feeds: [{ key: "popular", label: "热门" }, { key: "new", label: "最新" }],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const sort = key === "new" ? "newest" : "popular";
      const data = await this.http.json(BASE + "/api/search/cards", { params: { page: page, sort: sort, limit: 24 } });
      const rows = Array.isArray(data && data.hits) ? data.hits : (Array.isArray(data && data.cards) ? data.cards : []);
      return {
        items: rows.map(function (c) {
          return {
            id: String(c.path || c.id || ""),
            title: String(c.name || c.title || ""),
            author: String(c.author || ""),
            cover: String(c.avatar || c.image || ""),
            description: String(c.tagline || c.description || ""),
            tags: Array.isArray(c.tags) ? c.tags.slice(0, 8) : [],
            mediaKind: "tavern",
          };
        }).filter(function (x) { return Boolean(x.id); }),
        page: page,
        hasNext: rows.length >= 20,
      };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const data = await this.http.json(BASE + "/api/search/cards", { params: { q: kw, page: page, limit: 24 } });
      const rows = Array.isArray(data && data.hits) ? data.hits : [];
      return {
        items: rows.map(function (c) {
          return { id: String(c.path || c.id || ""), title: String(c.name || ""), author: String(c.author || ""), cover: String(c.avatar || ""), description: String(c.tagline || ""), mediaKind: "tavern" };
        }),
        page: page,
        hasNext: rows.length >= 20,
      };
    },
    async detail(id) {
      return { id: String(id), title: String(id).split("/").pop() || String(id), cover: "", url: BASE + "/character/" + String(id), tags: ["Tavern V2"], chapters: null, mediaKind: "tavern" };
    },
  };
  Aurora.register(def);
})();
