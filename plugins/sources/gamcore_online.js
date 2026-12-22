/* Clean-room AuroraCore plugin: gamcore_online (game/onlineGame) */
(function () {
  const BASE = "https://gamcore.com";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const cards = doc.querySelectorAll(".game-item, a[href*='/games/']");
    const seen = new Set();
    for (let i = 0; i < cards.length; i++) {
      const el = cards[i];
      const a = el.tagName === "a" ? el : el.querySelector("a[href]");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      const m = /\/games\/([^/?#]+)/.exec(href);
      if (!m || seen.has(m[1])) continue;
      seen.add(m[1]);
      const img = el.querySelector("img");
      items.push({ id: m[1], title: Aurora.html.text(el) || m[1], cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "", tags: ["HTML5"], mediaKind: "game" });
    }
    return { items: items, hasNext: items.length >= 12 };
  }
  const def = {
    key: "gamcore_online",
    name: "Gamcore 在线游戏",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "game",
    category: "onlineGame",
    color: "#10B981",
    description: "沙箱化 HTML5 网页小游戏目录（隔离 Cookie 与下载）",
    homepage: BASE,
    domains: ["gamcore.com"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "popular",
    feeds: [{ key: "popular", label: "热门" }],
    async feed(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseCards(await this.http.text(BASE + "/games", { params: { page: page } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      return { id: String(id), title: String(id), cover: "", url: BASE + "/games/" + encodeURIComponent(id), tags: ["HTML5"], chapters: null, mediaKind: "game" };
    },
    async onlineGame(id) {
      return { url: BASE + "/games/" + encodeURIComponent(id), sandboxed: true, headers: { Referer: BASE + "/" } };
    },
  };
  Aurora.register(def);
})();
