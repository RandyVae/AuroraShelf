/* Clean-room AuroraCore plugin: asmr_one (voice/asmr) */
(function () {
  const API = "https://api.asmr-200.com/api";
  const BASE = "https://www.asmr.one";
  function mapWork(w) {
    const id = "RJ" + String(w.id || "").replace(/^RJ/i, "");
    return {
      id: id,
      title: String(w.title || id),
      author: (w.circle && w.circle.name) || "",
      cover: String(w.mainCoverUrl || w.thumbnailCoverUrl || ""),
      tags: Array.isArray(w.tags) ? w.tags.map(function (t) { return t.name || t; }).filter(Boolean) : [],
      mediaKind: "voice",
    };
  }
  function flattenTracks(nodes, prefix) {
    const out = [];
    for (let i = 0; i < nodes.length; i++) {
      const n = nodes[i];
      if (!n) continue;
      if (n.type === "folder" && Array.isArray(n.children)) {
        const sub = flattenTracks(n.children, (prefix ? prefix + " / " : "") + n.title);
        for (let j = 0; j < sub.length; j++) out.push(sub[j]);
      } else if (n.type === "audio" || /\.(mp3|wav|flac|m4a|ogg)$/i.test(n.title || "")) {
        out.push({
          id: String(n.hash || n.mediaStreamUrl || n.title),
          title: (prefix ? prefix + " / " : "") + String(n.title || "Track"),
          url: String(n.mediaStreamUrl || n.mediaDownloadUrl || ""),
          duration: n.duration ? Math.round(n.duration) : 0,
        });
      }
    }
    return out;
  }
  const def = {
    key: "asmr_one",
    name: "ASMR.one",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "voice",
    category: "asmr",
    color: "#6366F1",
    description: "同人音声目录树、双声道播放与 LRC/VTT/SRT 字幕同步",
    homepage: BASE,
    domains: ["www.asmr.one", "api.asmr-200.com", "api.asmr.one"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "popular",
    feeds: [
      { key: "popular", label: "热门" },
      { key: "latest", label: "最新" },
      { key: "subtitled", label: "带字幕" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const order = key === "latest" ? "release" : "dl_count";
      const params = { order: order, sort: "desc", page: page };
      if (key === "subtitled") params.subtitle = 1;
      const data = await this.http.json(API + "/works", { params: params });
      const works = Array.isArray(data && data.works) ? data.works : [];
      return { items: works.map(mapWork), page: page, hasNext: works.length >= 20 };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const data = await this.http.json(API + "/search/" + encodeURIComponent(kw), { params: { order: "dl_count", sort: "desc", page: page } });
      const works = Array.isArray(data && data.works) ? data.works : [];
      return { items: works.map(mapWork), page: page, hasNext: works.length >= 20 };
    },
    async detail(id) {
      const numeric = String(id).replace(/^RJ/i, "");
      const w = await this.http.json(API + "/work/" + encodeURIComponent(numeric));
      const tracks = await this.http.json(API + "/tracks/" + encodeURIComponent(numeric));
      const flat = flattenTracks(Array.isArray(tracks) ? tracks : [], "");
      const item = mapWork(w || { id: numeric });
      return Object.assign(item, {
        url: BASE + "/work/RJ" + numeric,
        chapters: flat.map(function (t, idx) { return { id: numeric + ":" + idx, title: t.title, url: t.url, duration: t.duration }; }),
        mediaKind: "voice",
      });
    },
    async videos(id) {
      const parts = String(id).split(":");
      const numeric = parts[0].replace(/^RJ/i, "");
      const idx = parseInt(parts[1] || "0", 10) || 0;
      const tracks = await this.http.json(API + "/tracks/" + encodeURIComponent(numeric));
      const flat = flattenTracks(Array.isArray(tracks) ? tracks : [], "");
      const chosen = flat[idx] || flat[0];
      if (!chosen || !chosen.url) throw Aurora.error("PARSE", "未找到音频流");
      return [{ quality: 320, label: chosen.title, url: chosen.url, format: "mp3", headers: { Referer: BASE + "/" }, preferred: true }];
    },
  };
  Aurora.enableUpdateSubscriptions(def, { dimensions: [{ key: "search", label: "社团/声优/标签", hint: "例如 CV 名或 RJ 号" }] });
  Aurora.register(def);
})();
