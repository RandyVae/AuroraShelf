/* Clean-room AuroraCore plugin: kungal_res (game/game) */
(function () {
  const BASE = "https://www.kungal.com";
  const def = {
    key: "kungal_res",
    name: "鲲 Galgame 资源",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "game",
    category: "game",
    color: "#EC4899",
    description: "Galgame 资料索引、汉化补丁与社区资源链接",
    homepage: BASE,
    domains: ["www.kungal.com", "kungal.com"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新资源" }],
    async feed(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const data = await this.http.json(BASE + "/api/galgame", { params: { page: page, limit: 20, sortField: "time", sortOrder: "desc" } });
      const rows = Array.isArray(data && data.galgames) ? data.galgames : (Array.isArray(data) ? data : []);
      return {
        items: rows.map(function (g) {
          return {
            id: String(g.gid || g.id || ""),
            title: String((g.name && (g.name["zh-cn"] || g.name.ja || g.name["en-us"])) || g.title || g.gid || ""),
            cover: String(g.banner || g.cover || ""),
            tags: ["Galgame"],
            mediaKind: "game",
          };
        }).filter(function (x) { return Boolean(x.id); }),
        page: page,
        hasNext: rows.length >= 20,
      };
    },
    async detail(id) {
      return { id: String(id), title: "Galgame #" + id, cover: "", url: BASE + "/galgame/" + encodeURIComponent(id), tags: ["Galgame", "资源"], chapters: null, mediaKind: "game" };
    },
    async gameResources(id) {
      const data = await this.http.json(BASE + "/api/galgame/" + encodeURIComponent(id) + "/resource");
      const rows = Array.isArray(data) ? data : (Array.isArray(data && data.resources) ? data.resources : []);
      return rows.map(function (r) {
        return { label: String(r.type || r.note || "资源"), url: Array.isArray(r.link) ? (r.link[0] || "") : String(r.link || ""), password: String(r.password || ""), platform: String(r.platform || "") };
      }).filter(function (x) { return /^https:\/\//.test(x.url); });
    },
  };
  Aurora.register(def);
})();
