/* Clean-room AuroraCore plugin: redgifs_short (video/shortvideo) */
(function () {
  const API = "https://api.redgifs.com/v2";
  const BASE = "https://www.redgifs.com";
  let cachedToken = "";
  async function ensureToken(http) {
    if (cachedToken) return cachedToken;
    const res = await http.json(API + "/auth/temporary");
    if (res && res.token) cachedToken = String(res.token);
    return cachedToken;
  }
  function mapGif(g) {
    return {
      id: String(g.id || ""),
      title: String(g.userName ? ("@" + g.userName + " · " + (g.tags || []).slice(0, 3).join(" ")) : (g.id || "")),
      author: String(g.userName || ""),
      cover: (g.urls && (g.urls.poster || g.urls.thumbnail)) || "",
      tags: Array.isArray(g.tags) ? g.tags : [],
      duration: g.duration ? (Math.round(g.duration) + "s") : "",
      mediaKind: "video",
    };
  }
  const def = {
    key: "redgifs_short",
    name: "RedGifs 短视频",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "shortvideo",
    color: "#EC4899",
    description: "竖屏高清循环短视频（官方临时只读令牌 API）",
    homepage: BASE,
    domains: ["www.redgifs.com", "api.redgifs.com", "media.redgifs.com", "thumbs44.redgifs.com"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "native", origin: BASE },
    defaultFeed: "trending",
    feeds: [
      { key: "trending", label: "热门" },
      { key: "latest", label: "最新" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const token = await ensureToken(this.http);
      const order = key === "latest" ? "latest" : "trending";
      const data = await this.http.json(API + "/gifs/search", {
        params: { order: order, count: 24, page: page },
        headers: { Authorization: "Bearer " + token },
      });
      const gifs = Array.isArray(data && data.gifs) ? data.gifs : [];
      return { items: gifs.map(mapGif).filter(function (x) { return Boolean(x.id); }), page: page, hasNext: gifs.length >= 20 };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const token = await ensureToken(this.http);
      const data = await this.http.json(API + "/gifs/search", {
        params: { search_text: kw, order: "trending", count: 24, page: page },
        headers: { Authorization: "Bearer " + token },
      });
      const gifs = Array.isArray(data && data.gifs) ? data.gifs : [];
      return { items: gifs.map(mapGif), page: page, hasNext: gifs.length >= 20 };
    },
    async detail(id) {
      const token = await ensureToken(this.http);
      const data = await this.http.json(API + "/gifs/" + encodeURIComponent(id), { headers: { Authorization: "Bearer " + token } });
      const g = (data && data.gif) || {};
      return Object.assign(mapGif(g), { url: BASE + "/watch/" + encodeURIComponent(id), chapters: null, singleChapterId: "_" });
    },
    async videos(id) {
      const token = await ensureToken(this.http);
      const data = await this.http.json(API + "/gifs/" + encodeURIComponent(id), { headers: { Authorization: "Bearer " + token } });
      const urls = (data && data.gif && data.gif.urls) || {};
      const out = [];
      if (urls.hd) out.push({ quality: 1080, label: "HD", url: urls.hd, format: "mp4", headers: { Referer: BASE + "/" }, preferred: true });
      if (urls.sd) out.push({ quality: 480, label: "SD", url: urls.sd, format: "mp4", headers: { Referer: BASE + "/" }, preferred: !urls.hd });
      if (!out.length) throw Aurora.error("PARSE", "未找到 RedGifs 视频直链");
      return out;
    },
  };
  Aurora.enableUpdateSubscriptions(def, { dimensions: [{ key: "search", label: "标签", hint: "例如 cosplay" }] });
  Aurora.register(def);
})();
