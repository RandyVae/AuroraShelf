/* Clean-room AuroraCore metadata plugin: vndb_meta */
(function () {
  const API = "https://api.vndb.org/kana";
  Aurora.register({
    key: "metadata-vndb",
    name: "VNDB 资料",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "game",
    category: "game",
    metadataOnly: true,
    color: "#334155",
    description: "Visual Novel Database 官方 Kana API 排行榜与检索",
    homepage: "https://vndb.org",
    domains: ["api.vndb.org", "vndb.org", "t.vndb.org"],
    network: { mode: "native" },
    rankings: [{ key: "rating", label: "高分榜", category: "game", section: "market", metric: "Bayesian 评分" }],
    async ranking(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const res = await this.http.json(API + "/vn", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        json: { filters: ["votecount", ">=", 100], fields: "id,title,alttitle,rating,image.url,released", sort: "rating", reverse: true, results: 20, page: page },
      });
      const rows = Array.isArray(res && res.results) ? res.results : [];
      return {
        items: rows.map(function (v) {
          return { id: String(v.id), title: String(v.alttitle || v.title || v.id), rating: v.rating ? (v.rating / 10).toFixed(2) : "", cover: (v.image && v.image.url) || "", url: "https://vndb.org/" + v.id };
        }),
        page: page,
        hasNext: Boolean(res && res.more),
      };
    },
    async metadataSearch(query, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const res = await this.http.json(API + "/vn", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        json: { filters: ["search", "=", query], fields: "id,title,alttitle,rating,image.url", results: 20, page: page },
      });
      const rows = Array.isArray(res && res.results) ? res.results : [];
      return {
        items: rows.map(function (v) {
          return { id: String(v.id), title: String(v.alttitle || v.title || v.id), rating: v.rating ? (v.rating / 10).toFixed(2) : "", cover: (v.image && v.image.url) || "", url: "https://vndb.org/" + v.id };
        }),
        page: page,
        hasNext: Boolean(res && res.more),
      };
    },
  });
})();
