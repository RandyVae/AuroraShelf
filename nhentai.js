/* Clean-room AuroraCore plugin: nhentai (comic/doujin) */
(function () {
  const BASE = "https://nhentai.net";
  const IMG_CDN = "https://i.nhentai.net";
  const THUMB_CDN = "https://t.nhentai.net";

  function extFor(code) {
    if (code === "p") return "png";
    if (code === "g") return "gif";
    if (code === "w") return "webp";
    return "jpg";
  }

  function mapGallery(g) {
    const id = String(g.id || "");
    const mediaId = String(g.media_id || "");
    const titleObj = g.title || {};
    const title = titleObj.pretty || titleObj.english || titleObj.japanese || id;
    const thumbType = g.images && g.images.thumbnail ? g.images.thumbnail.t : "j";
    const cover = mediaId ? (THUMB_CDN + "/galleries/" + mediaId + "/thumb." + extFor(thumbType)) : "";
    const tags = Array.isArray(g.tags) ? g.tags.map(function (t) { return (t.type ? t.type + ":" : "") + (t.name || ""); }) : [];
    const authors = Array.isArray(g.tags) ? g.tags.filter(function (t) { return t.type === "artist"; }).map(function (t) { return t.name; }) : [];
    return {
      id: id,
      title: title,
      cover: cover,
      mediaKind: "comic",
      pages: Number(g.num_pages || 0),
      tags: tags,
      authors: authors,
      subtitle: authors.join(", "),
    };
  }

  const def = {
    key: "nhentai",
    name: "nhentai",
    version: "1.0.0",
    minAppVersion: "2.19.0",
    type: "comic",
    category: "doujin",
    color: "#ED2553",
    description: "海量同人志与漫画，官方 JSON API 驱动",
    homepage: BASE,
    domains: ["nhentai.net", "i.nhentai.net", "t.nhentai.net"],
    linkPatterns: ["nhentai\\.net/g/(\\d+)"],
    idPattern: "^(\\d{3,7})$",
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "popular",
    feeds: [
      { key: "popular", label: "热门" },
      { key: "latest", label: "最新" },
    ],

    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const sort = key === "latest" ? "date" : "popular";
      const data = await this.http.json(BASE + "/api/galleries/all", { params: { page: page, sort: sort } });
      const list = Array.isArray(data.result) ? data.result.map(mapGallery) : [];
      const totalPages = Number(data.num_pages || 1);
      return { items: list, page: page, totalPages: totalPages, hasNext: page < totalPages };
    },

    async search(opts) {
      const keyword = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!keyword) return { items: [], page: page, hasNext: false };
      const sort = (opts && opts.filters && opts.filters.sort) || "popular";
      const data = await this.http.json(BASE + "/api/galleries/search", {
        params: { query: keyword, page: page, sort: sort },
      });
      const list = Array.isArray(data.result) ? data.result.map(mapGallery) : [];
      const totalPages = Number(data.num_pages || 1);
      return { items: list, page: page, totalPages: totalPages, hasNext: page < totalPages };
    },

    async detail(id) {
      const cleanId = String(id).trim();
      if (!/^\d+$/.test(cleanId)) throw Aurora.error("CONFIG", "无效的画廊编号");
      const g = await this.http.json(BASE + "/api/gallery/" + cleanId);
      const base = mapGallery(g);
      return Object.assign(base, {
        url: BASE + "/g/" + cleanId + "/",
        description: "",
        chapters: null,
        singleChapterId: "1",
      });
    },

    async chapter(id) {
      const cleanId = String(id).trim();
      if (!/^\d+$/.test(cleanId)) throw Aurora.error("CONFIG", "无效的画廊编号");
      const g = await this.http.json(BASE + "/api/gallery/" + cleanId);
      const mediaId = String(g.media_id || "");
      const pagesRaw = g.images && Array.isArray(g.images.pages) ? g.images.pages : [];
      const pages = pagesRaw.map(function (p, idx) {
        return {
          url: IMG_CDN + "/galleries/" + mediaId + "/" + (idx + 1) + "." + extFor(p.t),
          width: Number(p.w || 0),
          height: Number(p.h || 0),
          headers: { Referer: BASE + "/" },
        };
      });
      return { pages: pages };
    },
  };

  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "search", label: "搜索关键词", hint: "输入标签、作者或作品名" },
      { key: "filter", label: "标签筛选", hint: "从详情页标签添加" },
    ],
    searchFilters: { sort: "date" },
  });

  Aurora.register(def);
})();
