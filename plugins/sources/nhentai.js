/* Clean-room AuroraCore plugin: nhentai (comic/doujin, API v2 + v1 fallback) */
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

  function joinCdn(cdn, rawPath) {
    const clean = String(rawPath || "").replace(/^\/+/, "");
    return clean ? (cdn + "/" + clean) : "";
  }

  function mapGallery(g) {
    const id = String(g.id || "");
    const mediaId = String(g.media_id || "");
    const titleObj = g.title || {};
    const title = titleObj.pretty || titleObj.english || titleObj.japanese ||
      g.english_title || g.japanese_title || id;
    let cover = "";
    if (typeof g.thumbnail === "string" && g.thumbnail) {
      cover = joinCdn(THUMB_CDN, g.thumbnail);
    } else if (g.thumbnail && typeof g.thumbnail.path === "string" && g.thumbnail.path) {
      cover = joinCdn(THUMB_CDN, g.thumbnail.path);
    } else if (g.cover && typeof g.cover.path === "string" && g.cover.path) {
      cover = joinCdn(THUMB_CDN, g.cover.path);
    } else if (mediaId) {
      const thumbType = g.images && g.images.thumbnail ? g.images.thumbnail.t : "j";
      cover = THUMB_CDN + "/galleries/" + mediaId + "/thumb." + extFor(thumbType);
    }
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

  async function fetchGalleryDetail(http, cleanId) {
    try {
      return await http.json(BASE + "/api/v2/galleries/" + cleanId);
    } catch (err) {
      if (err && (err.code === "CLOUDFLARE" || err.code === "NOT_FOUND")) throw err;
      return http.json(BASE + "/api/gallery/" + cleanId);
    }
  }

  const def = {
    key: "nhentai",
    name: "nhentai",
    version: "1.1.0",
    minAppVersion: "2.19.0",
    type: "comic",
    category: "doujin",
    color: "#ED2553",
    description: "海量同人志与漫画，官方 JSON API v2 驱动",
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
      try {
        if (key === "popular" && page === 1) {
          const [pop, all] = await Promise.all([
            this.http.json(BASE + "/api/v2/galleries/popular").catch(function () { return []; }),
            this.http.json(BASE + "/api/v2/galleries", { params: { page: 1 } }),
          ]);
          const seen = new Set();
          const merged = [];
          const pushRow = function (row) {
            const rid = String((row && row.id) || "");
            if (!rid || seen.has(rid)) return;
            seen.add(rid);
            merged.push(mapGallery(row));
          };
          (Array.isArray(pop) ? pop : (pop && Array.isArray(pop.result) ? pop.result : [])).forEach(pushRow);
          (all && Array.isArray(all.result) ? all.result : []).forEach(pushRow);
          const totalPages = Number((all && all.num_pages) || 1);
          return { items: merged, page: 1, totalPages: totalPages, hasNext: page < totalPages };
        }
        const data = await this.http.json(BASE + "/api/v2/galleries", { params: { page: page } });
        const list = Array.isArray(data.result) ? data.result.map(mapGallery) : [];
        const totalPages = Number(data.num_pages || 1);
        return { items: list, page: page, totalPages: totalPages, hasNext: page < totalPages };
      } catch (err) {
        if (err && err.code === "CLOUDFLARE") throw err;
        const sort = key === "latest" ? "date" : "popular";
        const data = await this.http.json(BASE + "/api/galleries/all", { params: { page: page, sort: sort } });
        const list = Array.isArray(data.result) ? data.result.map(mapGallery) : [];
        const totalPages = Number(data.num_pages || 1);
        return { items: list, page: page, totalPages: totalPages, hasNext: page < totalPages };
      }
    },

    async search(opts) {
      const keyword = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!keyword) return { items: [], page: page, hasNext: false };
      try {
        const data = await this.http.json(BASE + "/api/v2/search", {
          params: { query: keyword, page: page },
        });
        const list = Array.isArray(data.result) ? data.result.map(mapGallery) : [];
        const totalPages = Number(data.num_pages || 1);
        return { items: list, page: page, totalPages: totalPages, hasNext: page < totalPages };
      } catch (err) {
        if (err && err.code === "CLOUDFLARE") throw err;
        const sort = (opts && opts.filters && opts.filters.sort) || "popular";
        const data = await this.http.json(BASE + "/api/galleries/search", {
          params: { query: keyword, page: page, sort: sort },
        });
        const list = Array.isArray(data.result) ? data.result.map(mapGallery) : [];
        const totalPages = Number(data.num_pages || 1);
        return { items: list, page: page, totalPages: totalPages, hasNext: page < totalPages };
      }
    },

    async detail(id) {
      const cleanId = String(id).trim();
      if (!/^\d+$/.test(cleanId)) throw Aurora.error("CONFIG", "无效的画廊编号");
      const g = await fetchGalleryDetail(this.http, cleanId);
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
      const g = await fetchGalleryDetail(this.http, cleanId);
      let pages;
      if (Array.isArray(g.pages) && g.pages.length > 0) {
        pages = g.pages.map(function (p) {
          return {
            url: joinCdn(IMG_CDN, p.path),
            width: Number(p.width || p.w || 0),
            height: Number(p.height || p.h || 0),
            headers: { Referer: BASE + "/" },
          };
        }).filter(function (p) { return Boolean(p.url); });
      } else {
        const mediaId = String(g.media_id || "");
        const pagesRaw = g.images && Array.isArray(g.images.pages) ? g.images.pages : [];
        pages = pagesRaw.map(function (p, idx) {
          return {
            url: IMG_CDN + "/galleries/" + mediaId + "/" + (idx + 1) + "." + extFor(p.t),
            width: Number(p.w || 0),
            height: Number(p.h || 0),
            headers: { Referer: BASE + "/" },
          };
        });
      }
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
