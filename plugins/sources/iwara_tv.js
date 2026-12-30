/* Clean-room AuroraCore plugin: iwara_tv (video/anime) */
(function () {
  const BASE = "https://www.iwara.tv";
  const API = "https://api.iwara.tv";
  function thumbOf(v) {
    if (v && v.file && v.file.id) return "https://i.iwara.tv/image/thumbnail/" + v.file.id + "/thumbnail-00.jpg";
    return "";
  }
  function mapVideo(v) {
    return {
      id: String(v.id || ""),
      title: String(v.title || v.id || ""),
      author: (v.user && (v.user.name || v.user.username)) || "",
      cover: thumbOf(v),
      tags: Array.isArray(v.tags) ? v.tags.map(function (t) { return t.id || t; }).filter(Boolean) : [],
      mediaKind: "video",
    };
  }
  const def = {
    key: "iwara_tv",
    name: "Iwara",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "anime",
    color: "#38BDF8",
    description: "MMD 与 3D 同人动画社区订阅",
    homepage: BASE,
    domains: ["iwara.tv", "www.iwara.tv", "api.iwara.tv", "i.iwara.tv", "files.iwara.tv", "filesq.iwara.tv"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "native", origin: BASE },
    defaultFeed: "trending",
    feeds: [
      { key: "trending", label: "热门" },
      { key: "date", label: "最新" },
      { key: "popularity", label: "人气" },
    ],
    async feed(key, opts) {
      const page = Math.max(0, Number((opts && opts.page) || 1) - 1);
      const sort = key === "date" ? "date" : (key === "popularity" ? "popularity" : "trending");
      const data = await this.http.json(API + "/videos", { params: { sort: sort, page: page, limit: 24, rating: "all" } });
      const rows = Array.isArray(data && data.results) ? data.results : [];
      return { items: rows.map(mapVideo).filter(function (x) { return Boolean(x.id); }), page: page + 1, hasNext: rows.length >= 24 };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(0, Number((opts && opts.page) || 1) - 1);
      if (!kw) return { items: [], page: page + 1, hasNext: false };
      const data = await this.http.json(API + "/search", { params: { type: "video", query: kw, page: page } });
      const rows = Array.isArray(data && data.results) ? data.results : [];
      return { items: rows.map(mapVideo).filter(function (x) { return Boolean(x.id); }), page: page + 1, hasNext: rows.length >= 20 };
    },
    async detail(id) {
      const v = await this.http.json(API + "/video/" + encodeURIComponent(id));
      const item = mapVideo(v || {});
      return Object.assign(item, {
        description: String((v && v.body) || ""),
        url: BASE + "/video/" + encodeURIComponent(id),
        chapters: null,
        singleChapterId: "_",
      });
    },
    async videos(id) {
      const v = await this.http.json(API + "/video/" + encodeURIComponent(id));
      if (!v || !v.fileUrl) throw Aurora.error("PARSE", "未找到 Iwara fileUrl");
      const files = await this.http.json(v.fileUrl);
      const rows = Array.isArray(files) ? files : [];
      const out = rows.map(function (f) {
        const raw = (f.src && (f.src.view || f.src.download)) || "";
        const url = raw.startsWith("//") ? "https:" + raw : raw;
        const q = f.name === "Source" ? 1080 : (f.name === "preview" ? 240 : (parseInt(f.name || "540", 10) || 540));
        return { quality: q, label: String(f.name || q + "p"), url: url, format: "mp4", headers: { Referer: BASE + "/" }, preferred: f.name === "Source" };
      }).filter(function (x) { return /^https:\/\//.test(x.url); });
      if (!out.length) throw Aurora.error("PARSE", "Iwara 未返回可播放视频流");
      out.sort(function (a, b) {
        if (a.preferred !== b.preferred) return a.preferred ? -1 : 1;
        return b.quality - a.quality;
      });
      return out;
    },
    subscription: {
      normalize: function (raw) {
        const s = String(raw || "").trim().replace(/^@/, "");
        const m = /profile\/([^/?#]+)/.exec(s);
        const uid = m ? m[1] : s;
        if (!uid) throw Aurora.error("CONFIG", "请输入 Iwara 作者用户名");
        return { id: uid, label: "@" + uid };
      },
      async posts(target) {
        const data = await this.http.json(API + "/videos", { params: { user: target, sort: "date", limit: 20 } });
        const rows = Array.isArray(data && data.results) ? data.results : [];
        return { items: rows.map(mapVideo), hasNext: false, cursor: "" };
      },
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "posts", label: "作者订阅", hint: "输入用户名或主页链接" },
      { key: "search", label: "关键词", hint: "例如 MMD 角色名" },
    ],
  });
  Aurora.register(def);
})();
