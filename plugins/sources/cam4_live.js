/* Clean-room AuroraCore plugin: cam4_live (video/live) */
(function () {
  const BASE = "https://www.cam4.com";
  const REQ_HEADERS = {
    "User-Agent": "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
    "Accept": "application/json",
    "Referer": BASE + "/",
  };
  function mapRoom(r) {
    const name = String(r.username || r.nickname || "");
    return {
      id: name,
      title: String(r.statusMessage || name),
      author: name,
      cover: String(r.snapshotImageLink || r.profileImageLink || r.thumb || r.preview || ""),
      tags: Array.isArray(r.languages) ? r.languages : [],
      mediaKind: "video",
    };
  }
  const def = {
    key: "cam4_live",
    name: "Cam4 直播",
    version: "1.2.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "live",
    color: "#FB923C",
    description: "全球直播间目录与 HLS 实时流/分段录制",
    homepage: BASE,
    domains: ["www.cam4.com", "snapshots.cam4.com", "snapshots.xcdnpro.com", "stackvaults-media.xcdnpro.com"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "native", origin: BASE },
    defaultFeed: "featured",
    feeds: [
      { key: "featured", label: "精选" },
      { key: "female", label: "女生" },
      { key: "couples", label: "情侣" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const gender = key === "couples" ? "couples" : "female";
      const data = await this.http.json(BASE + "/directoryCams", {
        params: { directoryJson: "true", online: "true", gender: gender, page: page, resultsPerPage: 24 },
        headers: REQ_HEADERS,
      });
      const rows = Array.isArray(data) ? data : (Array.isArray(data && data.users) ? data.users : []);
      return { items: rows.map(mapRoom).filter(function (x) { return Boolean(x.id); }), page: page, hasNext: rows.length >= 24 };
    },
    async detail(id) {
      const data = await this.http.json(BASE + "/rest/v1.0/profile/" + encodeURIComponent(id) + "/streamInfo", { headers: REQ_HEADERS });
      return {
        id: String(id),
        title: String(id) + " 直播间",
        author: String(id),
        cover: "",
        url: BASE + "/" + encodeURIComponent(id),
        tags: data && data.canUseCDN ? ["HLS", "LIVE"] : ["LIVE"],
        chapters: null,
        singleChapterId: "_",
        mediaKind: "video",
      };
    },
    async videos(id) {
      const data = await this.http.json(BASE + "/rest/v1.0/profile/" + encodeURIComponent(id) + "/streamInfo", { headers: REQ_HEADERS });
      const hls = (data && data.cdnURL) || "";
      if (!/^https:\/\//.test(hls)) throw Aurora.error("PARSE", "主播当前未开播或无公开 HLS 流");
      return [{ quality: 720, label: "LIVE HLS", url: hls, format: "hls", headers: { Referer: BASE + "/" }, preferred: true }];
    },
  };
  Aurora.register(def);
})();
