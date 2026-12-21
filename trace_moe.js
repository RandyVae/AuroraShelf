/* Clean-room AuroraCore reverse-search plugin sample: trace_moe */
(function () {
  const BASE = "https://api.trace.moe";

  Aurora.register({
    key: "trace_moe",
    name: "trace.moe",
    version: "1.0.0",
    minAppVersion: "2.19.0",
    type: "comic",
    category: "other",
    reverseSearchOnly: true,
    reverseSearchCategory: "anime",
    color: "#8B5CF6",
    description: "动画截图定位作品、集数与时间点",
    homepage: BASE,
    domains: ["api.trace.moe", "trace.moe"],
    network: { mode: "native" },
    async reverseSearch(image) {
      if (!image || !image.base64) throw Aurora.error("CONFIG", "请先选择图片");
      const res = await this.http.json(BASE + "/search", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        json: { image: "data:" + (image.mimeType || "image/png") + ";base64," + image.base64 },
      });
      const rows = Array.isArray(res.result) ? res.result : [];
      return rows.map(function (r) {
        return {
          title: String(r.filename || "Unknown"),
          keyword: String(r.filename || "").replace(/\.[^.]+$/, ""),
          episode: r.episode,
          from: r.from,
          to: r.to,
          similarity: typeof r.similarity === "number" ? Math.round(r.similarity * 1000) / 10 : undefined,
          url: r.anilist ? ("https://anilist.co/anime/" + r.anilist) : undefined,
        };
      });
    },
  });
})();
