/* Clean-room AuroraCore reverse-search plugin: animetrace_rs */
(function () {
  const API = "https://api.animetrace.com/v1/search";
  Aurora.register({
    key: "animetrace_rs",
    name: "AnimeTrace 识角色",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "anime",
    reverseSearchOnly: true,
    reverseSearchCategory: "anime",
    color: "#3B82F6",
    description: "识别动漫与 Galgame 截图中的角色与出处作品",
    homepage: "https://www.animetrace.com",
    domains: ["api.animetrace.com", "www.animetrace.com"],
    network: { mode: "native" },
    async reverseSearch(image) {
      if (!image || !image.base64) throw Aurora.error("CONFIG", "请先选择图片");
      const res = await this.http.json(API, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        json: { base64: image.base64, is_multi: 1, model: "anime_model_lovelive" },
      });
      const rows = Array.isArray(res && res.data) ? res.data : [];
      const out = [];
      for (let i = 0; i < rows.length; i++) {
        const chars = Array.isArray(rows[i].character) ? rows[i].character : [];
        for (let j = 0; j < chars.length; j++) {
          out.push({ title: String(chars[j].character || "Unknown") + " · " + String(chars[j].work || ""), keyword: String(chars[j].work || chars[j].character || ""), url: "https://www.animetrace.com" });
        }
      }
      return out;
    },
  });
})();
