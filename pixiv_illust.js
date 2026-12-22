/* Clean-room AuroraCore creator plugin: pixiv_illust */
(function () {
  const BASE = "https://www.pixiv.net";
  const DESKTOP_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
  function apiHeaders(referer) {
    return {
      "User-Agent": DESKTOP_UA,
      "Referer": referer || (BASE + "/"),
      "X-Requested-With": "XMLHttpRequest",
      "Accept-Language": "zh-CN,zh;q=0.9,ja;q=0.8,en;q=0.7",
    };
  }
  function mapIllust(it) {
    const id = String(it.id || it.illustId || "");
    return {
      id: id,
      title: String(it.title || id),
      author: String(it.userName || ""),
      cover: String(it.url || ""),
      tags: Array.isArray(it.tags) ? it.tags : [],
      mediaKind: "comic",
    };
  }
  const def = {
    key: "pixiv_illust",
    name: "Pixiv 插画订阅",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "illustration",
    color: "#0096FA",
    description: "Pixiv 排行榜、画师作品流与公共相册订阅",
    homepage: BASE,
    domains: ["www.pixiv.net", "pixiv.net", "i.pximg.net"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "daily",
    feeds: [
      { key: "daily", label: "日榜" },
      { key: "weekly", label: "周榜" },
      { key: "r18_daily", label: "R-18" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const mode = key === "weekly" ? "weekly" : (key === "r18_daily" ? "daily_r18" : "daily");
      const data = await this.http.json(BASE + "/ranking.php", {
        params: { mode: mode, p: page, format: "json" },
        headers: apiHeaders(BASE + "/ranking.php"),
      });
      const rows = Array.isArray(data.contents) ? data.contents : [];
      return {
        items: rows.map(function (r) {
          return {
            id: String(r.illust_id),
            title: String(r.title || r.illust_id),
            author: String(r.user_name || ""),
            cover: String(r.url || ""),
            tags: Array.isArray(r.tags) ? r.tags : [],
            mediaKind: "comic",
          };
        }),
        page: page,
        hasNext: Boolean(data.next),
      };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const data = await this.http.json(BASE + "/ajax/search/artworks/" + encodeURIComponent(kw), {
        params: { word: kw, p: page, mode: "all" },
        headers: apiHeaders(BASE + "/"),
      });
      const list = (data && data.body && data.body.illustManga && data.body.illustManga.data) || [];
      return { items: list.filter(function (x) { return x && x.id; }).map(mapIllust), page: page, hasNext: list.length >= 20 };
    },
    async detail(id) {
      const data = await this.http.json(BASE + "/ajax/illust/" + encodeURIComponent(id), { headers: apiHeaders(BASE + "/artworks/" + id) });
      const b = (data && data.body) || {};
      const tags = (b.tags && Array.isArray(b.tags.tags)) ? b.tags.tags.map(function (t) { return t.tag; }).filter(Boolean) : [];
      return {
        id: String(id),
        title: String(b.illustTitle || b.title || id),
        author: String(b.userName || ""),
        description: Aurora.html.strip(b.description || ""),
        cover: (b.urls && (b.urls.regular || b.urls.small)) || "",
        url: BASE + "/artworks/" + id,
        tags: tags,
        chapters: null,
        singleChapterId: String(id),
      };
    },
    async chapter(id) {
      const data = await this.http.json(BASE + "/ajax/illust/" + encodeURIComponent(id) + "/pages", { headers: apiHeaders(BASE + "/artworks/" + id) });
      const pages = Array.isArray(data && data.body) ? data.body : [];
      return pages.map(function (p) {
        return { url: (p.urls && (p.urls.regular || p.urls.original)) || "", headers: { Referer: BASE + "/" } };
      }).filter(function (x) { return Boolean(x.url); });
    },
    subscription: {
      normalize: function (raw) {
        const m = /(\d{2,16})/.exec(String(raw || ""));
        if (!m) throw Aurora.error("CONFIG", "请输入 Pixiv 画师 UID");
        return { id: m[1], label: "Pixiv #" + m[1] };
      },
      async posts(target) {
        const data = await this.http.json(BASE + "/ajax/user/" + encodeURIComponent(target) + "/profile/all", {
          headers: apiHeaders(BASE + "/users/" + target),
        });
        const ids = Object.keys((data && data.body && data.body.illusts) || {}).reverse().slice(0, 30);
        return {
          items: ids.map(function (id) { return { id: id, title: "Artwork #" + id, url: BASE + "/artworks/" + id }; }),
          hasNext: false,
          cursor: "",
        };
      },
      async media(target) {
        const res = await this.subscription.posts.call(this, target);
        return { items: res.items, hasNext: false };
      },
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "search", label: "搜索标签", hint: "例如 オリジナル" },
      { key: "posts", label: "画师 UID", hint: "输入画师数字 ID" },
    ],
  });
  Aurora.register(def);
})();
