/* Clean-room AuroraCore creator plugin: myfans_creator */
(function () {
  const BASE = "https://myfans.jp";
  const API = "https://api.myfans.jp";
  const def = {
    key: "myfans_creator",
    name: "myfans 创作者",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "feed",
    color: "#EC4899",
    description: "myfans 博主动态与订阅更新追踪",
    homepage: BASE,
    domains: ["myfans.jp", "api.myfans.jp"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "ranking",
    feeds: [{ key: "ranking", label: "人气博主" }],
    async feed() {
      const data = await this.http.json(API + "/api/v2/posts/discover", {
        params: { page: 1 },
        headers: { Referer: BASE + "/", Origin: BASE },
      });
      const rows = Array.isArray(data && data.data) ? data.data : [];
      return {
        items: rows.map(function (r) {
          return {
            id: String(r.id),
            title: String(r.body || r.id).slice(0, 80),
            cover: r.thumbnail_url || "",
            mediaKind: r.kind === "video" ? "video" : "article",
          };
        }),
        hasNext: rows.length >= 10,
      };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      if (!kw) return { items: [], hasNext: false };
      const data = await this.http.json(API + "/api/v2/posts/search", {
        params: { q: kw, page: Number((opts && opts.page) || 1) },
        headers: { Referer: BASE + "/" },
      });
      const rows = Array.isArray(data && data.data) ? data.data : [];
      return {
        items: rows.map(function (r) {
          return { id: String(r.id), title: String(r.body || r.id).slice(0, 80), cover: r.thumbnail_url || "" };
        }),
        hasNext: rows.length >= 10,
      };
    },
    async detail(id) {
      return {
        id: String(id),
        title: "myfans #" + id,
        url: BASE + "/posts/" + id,
        chapters: null,
        singleChapterId: "_",
      };
    },
    subscription: {
      normalize: function (raw) {
        const clean = String(raw || "").trim().replace(/^https?:\/\/myfans\.jp\//i, "").replace(/^@/, "").split(/[/?#]/)[0];
        if (!clean) throw Aurora.error("CONFIG", "请输入 myfans 博主用户名");
        return { id: clean, label: "@" + clean };
      },
      async posts(target) {
        const data = await this.http.json(API + "/api/v2/users/" + encodeURIComponent(target) + "/posts", {
          headers: { Referer: BASE + "/" },
        });
        const rows = Array.isArray(data && data.data) ? data.data : [];
        return {
          items: rows.map(function (r) { return { id: String(r.id), title: String(r.body || r.id).slice(0, 80), cover: r.thumbnail_url || "" }; }),
          hasNext: false,
          cursor: "",
        };
      },
      async media(target) {
        const res = await this.subscription.posts.call(this, target);
        return { items: res.items.filter(function (x) { return Boolean(x.cover); }), hasNext: false };
      },
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "search", label: "搜索关键词", hint: "输入关键词" },
      { key: "posts", label: "博主用户名", hint: "例如 @creator" },
    ],
  });
  Aurora.register(def);
})();
