/* Clean-room AuroraCore gallery plugin: gelbooru_com */
(function () {
  const BASE = "https://gelbooru.com";
  function mapPosts(data) {
    const rows = Array.isArray(data && data.post) ? data.post : (Array.isArray(data) ? data : []);
    return rows.map(function (p) {
      return {
        id: String(p.id),
        title: String(p.title || ("Gelbooru #" + p.id)),
        cover: p.preview_url || p.sample_url || p.file_url || "",
        tags: String(p.tags || "").split(/\s+/).filter(Boolean).slice(0, 20),
        url: BASE + "/index.php?page=post&s=view&id=" + p.id,
        mediaKind: "comic",
      };
    });
  }
  const def = {
    key: "gelbooru_com",
    name: "Gelbooru 图库",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "gallery",
    color: "#0EA5E9",
    description: "Gelbooru JSON API 图库与标签订阅",
    homepage: BASE,
    domains: ["gelbooru.com", "img3.gelbooru.com", "img4.gelbooru.com"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新" }],
    async feed(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const data = await this.http.json(BASE + "/index.php", {
        params: { page: "dapi", s: "post", q: "index", json: 1, limit: 24, pid: page - 1 },
      });
      const items = mapPosts(data);
      return { items: items, page: page, hasNext: items.length >= 20 };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const data = await this.http.json(BASE + "/index.php", {
        params: { page: "dapi", s: "post", q: "index", json: 1, limit: 24, pid: page - 1, tags: kw },
      });
      const items = mapPosts(data);
      return { items: items, page: page, hasNext: items.length >= 20 };
    },
    async detail(id) {
      const data = await this.http.json(BASE + "/index.php", {
        params: { page: "dapi", s: "post", q: "index", json: 1, id: id },
      });
      const list = mapPosts(data);
      const p = list[0] || { id: id, title: "Gelbooru #" + id, url: BASE };
      return Object.assign(p, { chapters: null, singleChapterId: String(id) });
    },
    async chapter(id) {
      const data = await this.http.json(BASE + "/index.php", {
        params: { page: "dapi", s: "post", q: "index", json: 1, id: id },
      });
      const rows = Array.isArray(data && data.post) ? data.post : [];
      const u = rows[0] && (rows[0].sample_url || rows[0].file_url);
      return u ? [{ url: u }] : [];
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "search", label: "标签", hint: "例如 stockings" }],
  });
  Aurora.register(def);
})();
