/* Clean-room AuroraCore metadata plugin sample: javdb_meta */
(function () {
  const BASE = "https://javdb.com";

  Aurora.register({
    key: "metadata-javdb",
    name: "JavDB 资料",
    version: "1.0.0",
    minAppVersion: "2.19.0",
    type: "video",
    category: "jav",
    metadataOnly: true,
    color: "#22C55E",
    description: "作品资料、评分与番号检索（资料频道示例）",
    homepage: BASE,
    domains: ["javdb.com"],
    network: { mode: "auto", vpnHint: true },
    rankings: [
      { key: "hot", label: "排行榜", category: "jav", section: "market", metric: "热门榜单" },
    ],
    async metadataSearch(query, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const html = await this.http.text(BASE + "/search", { params: { q: query, f: "all", page: page } });
      const doc = Aurora.html.parse(html);
      const items = doc.querySelectorAll(".movie-list .item").map(function (el) {
        const a = el.querySelector("a.box");
        const img = el.querySelector("img");
        const titleEl = el.querySelector(".video-title");
        const codeEl = el.querySelector(".video-title strong");
        const href = a ? (a.getAttribute("href") || "") : "";
        return {
          id: href.replace(/^\/v\//, ""),
          title: Aurora.html.text(titleEl),
          workCode: Aurora.html.text(codeEl),
          cover: img ? (img.getAttribute("src") || "") : "",
          url: href ? BASE + href : "",
        };
      }).filter(function (x) { return Boolean(x.id); });
      return { items: items, page: page, hasNext: items.length >= 20 };
    },
  });
})();
