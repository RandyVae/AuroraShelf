/* Clean-room AuroraCore metadata plugin: javdb_meta v1.1.0 */
(function () {
  const BASE = "https://javdb.com";

  function parseList(html) {
    const doc = Aurora.html.parse(html);
    return doc.querySelectorAll(".movie-list .item").map(function (el) {
      const a = el.querySelector("a.box");
      const img = el.querySelector("img");
      const titleEl = el.querySelector(".video-title");
      const codeEl = el.querySelector(".video-title strong");
      const scoreEl = el.querySelector(".score .value");
      const href = a ? (a.getAttribute("href") || "") : "";
      return {
        id: href.replace(/^\/v\//, ""),
        title: Aurora.html.text(titleEl),
        workCode: Aurora.html.text(codeEl),
        rating: Aurora.html.text(scoreEl),
        cover: img ? (img.getAttribute("src") || "") : "",
        url: href ? BASE + href : "",
      };
    }).filter(function (x) { return Boolean(x.id); });
  }

  Aurora.register({
    key: "metadata-javdb",
    name: "JavDB 资料",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "jav",
    metadataOnly: true,
    color: "#22C55E",
    description: "作品资料、评分、排行榜、演员信息与磁力索引",
    homepage: BASE,
    domains: ["javdb.com"],
    network: { mode: "auto", vpnHint: true },
    rankings: [
      { key: "hot", label: "热门榜", category: "jav", section: "market", metric: "综合热度" },
      { key: "daily", label: "日榜", category: "jav", section: "market", metric: "24h" },
      { key: "weekly", label: "周榜", category: "jav", section: "market", metric: "7d" },
      { key: "monthly", label: "月榜", category: "jav", section: "market", metric: "30d" },
    ],
    async ranking(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const p = key === "daily" ? "daily" : (key === "weekly" ? "weekly" : (key === "monthly" ? "monthly" : ""));
      const url = p ? (BASE + "/rankings/movies?p=" + p + "&t=censored&page=" + page) : (BASE + "/?page=" + page);
      const items = parseList(await this.http.text(url));
      return { items: items, page: page, hasNext: items.length >= 20 };
    },
    async metadataSearch(query, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const html = await this.http.text(BASE + "/search", { params: { q: query, f: "all", page: page } });
      const items = parseList(html);
      return { items: items, page: page, hasNext: items.length >= 20 };
    },
    async metadataDetail(id) {
      const url = BASE + "/v/" + encodeURIComponent(id);
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const title = Aurora.html.text(doc.querySelector("h2.title strong.current-title, h2.title")) || String(id);
      const code = Aurora.html.text(doc.querySelector(".panel-block .value"));
      const cover = doc.querySelector(".video-cover");
      const actors = doc.querySelectorAll(".panel-block a[href*='/actors/']").map(function (a) { return Aurora.html.text(a); }).filter(Boolean);
      const tags = doc.querySelectorAll(".panel-block a[href*='/tags?']").map(function (a) { return Aurora.html.text(a); }).filter(Boolean);
      return { id: String(id), title: title, workCode: code, cover: cover ? (cover.getAttribute("src") || "") : "", actors: actors, tags: tags, url: url };
    },
    async metadataMagnets(id) {
      const html = await this.http.text(BASE + "/v/" + encodeURIComponent(id));
      const doc = Aurora.html.parse(html);
      return doc.querySelectorAll("#magnets-content .item").map(function (el) {
        const a = el.querySelector("a[href^='magnet:']");
        const name = Aurora.html.text(el.querySelector(".name"));
        const meta = Aurora.html.text(el.querySelector(".meta"));
        return { name: name, size: meta, url: a ? (a.getAttribute("href") || "") : "" };
      }).filter(function (x) { return Boolean(x.url); });
    },
  });
})();
