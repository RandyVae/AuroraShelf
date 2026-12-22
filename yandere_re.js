/* Clean-room AuroraCore gallery plugin: yandere_re */
(function () {
  const BASE = "https://yande.re";
  function mapPosts(rows) {
    return (Array.isArray(rows) ? rows : []).map(function (p) {
      return {
        id: String(p.id),
        title: String(p.tags || ("#" + p.id)).split(/\s+/).slice(0, 5).join(" "),
        author: String(p.author || ""),
        cover: p.preview_url || p.sample_url || p.file_url || "",
        tags: String(p.tags || "").split(/\s+/).filter(Boolean).slice(0, 20),
        url: BASE + "/post/show/" + p.id,
        mediaKind: "comic",
      };
    });
  }
  const def = {
    key: "yandere_re",
    name: "yande.re 美图",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "gallery",
    color: "#F43F5E",
    description: "yande.re 高清原画与壁纸画廊",
    homepage: BASE,
    domains: ["yande.re", "files.yande.re", "assets.yande.re"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [
      { key: "latest", label: "最新" },
      { key: "popular", label: "日榜" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const rows = key === "popular"
        ? await this.http.json(BASE + "/post/popular_recent.json")
        : await this.http.json(BASE + "/post.json", { params: { page: page, limit: 24 } });
      return { items: mapPosts(rows), page: page, hasNext: key !== "popular" && Array.isArray(rows) && rows.length >= 20 };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const rows = await this.http.json(BASE + "/post.json", { params: { page: page, limit: 24, tags: kw } });
      return { items: mapPosts(rows), page: page, hasNext: Array.isArray(rows) && rows.length >= 20 };
    },
    async detail(id) {
      const rows = await this.http.json(BASE + "/post.json", { params: { tags: "id:" + id } });
      const p = (Array.isArray(rows) && rows[0]) || { id: id };
      return {
        id: String(p.id || id),
        title: "yande.re #" + id,
        cover: p.sample_url || p.file_url || "",
        tags: String(p.tags || "").split(/\s+/).filter(Boolean),
        url: BASE + "/post/show/" + id,
        chapters: null,
        singleChapterId: String(id),
      };
    },
    async chapter(id) {
      const rows = await this.http.json(BASE + "/post.json", { params: { tags: "id:" + id } });
      const p = (Array.isArray(rows) && rows[0]) || {};
      const u = p.sample_url || p.file_url || p.jpeg_url;
      return u ? [{ url: u }] : [];
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "search", label: "标签", hint: "例如 thighhighs" }],
  });
  Aurora.register(def);
})();
