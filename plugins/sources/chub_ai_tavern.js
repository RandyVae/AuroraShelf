/* Clean-room AuroraCore plugin: chub_ai_tavern (tavern/tavern) */
(function () {
  const BASE = "https://chub.ai";
  const API = "https://gateway.chub.ai";
  function mapNode(n) {
    const full = String(n.fullPath || n.id || "");
    return {
      id: encodeURIComponent(full),
      title: String(n.name || full),
      author: full.split("/")[0] || "",
      cover: n.max_res_url || n.avatar_url || "",
      description: String(n.tagline || n.description || ""),
      tags: Array.isArray(n.topics) ? n.topics.slice(0, 8) : [],
      mediaKind: "tavern",
    };
  }
  const def = {
    key: "chub_ai_tavern",
    name: "Chub.ai 角色卡",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "tavern",
    category: "tavern",
    color: "#7C3AED",
    description: "AI 酒馆 V2/PNG 角色卡市场与世界书下载导入",
    homepage: BASE,
    domains: ["chub.ai", "gateway.chub.ai", "avatars.charhub.io"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "trending",
    feeds: [{ key: "trending", label: "热门" }, { key: "latest", label: "最新" }],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const sort = key === "latest" ? "created_at" : "download_count";
      const data = await this.http.json(API + "/search", { params: { search: "", first: 20, page: page, namespace: "characters", sort: sort, asc: "false" } });
      const nodes = (data && data.data && Array.isArray(data.data.nodes)) ? data.data.nodes : [];
      return { items: nodes.map(mapNode), page: page, hasNext: nodes.length >= 20 };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const data = await this.http.json(API + "/search", { params: { search: kw, first: 20, page: page, namespace: "characters", sort: "download_count", asc: "false" } });
      const nodes = (data && data.data && Array.isArray(data.data.nodes)) ? data.data.nodes : [];
      return { items: nodes.map(mapNode), page: page, hasNext: nodes.length >= 20 };
    },
    async detail(id) {
      const full = decodeURIComponent(String(id));
      const data = await this.http.json(API + "/api/characters/" + full, { params: { full: "true" } });
      const node = (data && data.node) || {};
      const item = mapNode(node);
      return Object.assign(item, { url: BASE + "/characters/" + full, chapters: null, mediaKind: "tavern" });
    },
  };
  Aurora.register(def);
})();
