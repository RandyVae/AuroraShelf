/* Clean-room AuroraCore gallery plugin: danbooru_donmai */
(function () {
  const BASE = "https://danbooru.donmai.us";
  const IMG_HEADERS = { "User-Agent": "Netgrey/2.22" };
  function mapPosts(rows) {
    return (Array.isArray(rows) ? rows : []).filter(function (p) { return p && (p.large_file_url || p.file_url || p.preview_file_url); }).map(function (p) {
      return {
        id: String(p.id),
        title: String(p.tag_string_character || p.tag_string_copyright || ("Post #" + p.id)),
        author: String(p.tag_string_artist || ""),
        cover: p.preview_file_url || p.large_file_url || p.file_url || "",
        tags: String(p.tag_string || "").split(/\s+/).filter(Boolean).slice(0, 20),
        url: BASE + "/posts/" + p.id,
        mediaKind: "comic",
      };
    });
  }
  const def = {
    key: "danbooru_donmai",
    name: "Danbooru 画廊",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "gallery",
    color: "#3B82F6",
    description: "Danbooru 官方 JSON API 二次元插画与标签聚合",
    homepage: BASE,
    domains: ["danbooru.donmai.us", "cdn.donmai.us"],
    imageHeaders: IMG_HEADERS,
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [
      { key: "latest", label: "最新" },
      { key: "popular", label: "热门" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const tags = key === "popular" ? "order:rank" : "";
      const rows = await this.http.json(BASE + "/posts.json", {
        params: { page: page, limit: 24, tags: tags || undefined },
        headers: IMG_HEADERS,
      });
      return { items: mapPosts(rows), page: page, hasNext: Array.isArray(rows) && rows.length >= 20 };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const rows = await this.http.json(BASE + "/posts.json", {
        params: { page: page, limit: 24, tags: kw },
        headers: IMG_HEADERS,
      });
      return { items: mapPosts(rows), page: page, hasNext: Array.isArray(rows) && rows.length >= 20 };
    },
    async detail(id) {
      const p = await this.http.json(BASE + "/posts/" + encodeURIComponent(id) + ".json", { headers: IMG_HEADERS });
      return {
        id: String(p.id || id),
        title: String(p.tag_string_character || p.tag_string_copyright || ("Post #" + id)),
        author: String(p.tag_string_artist || ""),
        cover: p.large_file_url || p.file_url || "",
        tags: String(p.tag_string || "").split(/\s+/).filter(Boolean),
        url: BASE + "/posts/" + id,
        chapters: null,
        singleChapterId: String(id),
      };
    },
    async chapter(id) {
      const p = await this.http.json(BASE + "/posts/" + encodeURIComponent(id) + ".json", { headers: IMG_HEADERS });
      const u = p.large_file_url || p.file_url || p.preview_file_url;
      return { pages: u ? [{ url: u, headers: IMG_HEADERS }] : [] };
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "search", label: "标签组合", hint: "例如 genshin_impact" },
      { key: "tag", label: "单标签", hint: "例如 artist:name" },
    ],
  });
  Aurora.register(def);
})();
