/* Clean-room AuroraCore plugin: itch_io_games (game/game) */
(function () {
  const BASE = "https://itch.io";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const cells = doc.querySelectorAll(".game_cell");
    for (let i = 0; i < cells.length; i++) {
      const c = cells[i];
      const a = c.querySelector(".game_title a.title");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      const img = c.querySelector(".game_thumb img");
      items.push({
        id: encodeURIComponent(href),
        title: Aurora.html.text(a),
        author: Aurora.html.text(c.querySelector(".game_author a")),
        cover: img ? (img.getAttribute("data-lazy_src") || img.getAttribute("src") || "") : "",
        description: Aurora.html.text(c.querySelector(".game_text")),
        tags: ["Indie"],
        mediaKind: "game",
      });
    }
    return { items: items, hasNext: items.length >= 20 };
  }
  const def = {
    key: "itch_io_games",
    name: "itch.io 独立游戏",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "game",
    category: "game",
    color: "#FA5C5C",
    description: "itch.io 热门 HTML5 与跨平台独立游戏聚合",
    homepage: BASE,
    domains: ["itch.io", "img.itch.zone"],
    network: { mode: "auto", vpnHint: false },
    defaultFeed: "web",
    feeds: [{ key: "web", label: "网页即玩" }, { key: "vn", label: "视觉小说" }],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const path = key === "vn" ? "/games/genre-visual-novel" : "/games/platform-web";
      const parsed = parseCards(await this.http.text(BASE + path, { params: { page: page } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const parsed = parseCards(await this.http.text(BASE + "/search", { params: { q: kw } }));
      return { items: parsed.items, page: 1, hasNext: false };
    },
    async detail(id) {
      const url = decodeURIComponent(String(id));
      return { id: String(id), title: url.split("/").pop() || "itch.io Game", cover: "", url: /^https:\/\//.test(url) ? url : BASE, tags: ["itch.io"], chapters: null, mediaKind: "game" };
    },
    async gameResources(id) {
      const url = decodeURIComponent(String(id));
      return /^https:\/\//.test(url) ? [{ label: "打开 itch.io 页面", url: url, platform: "Web / Desktop" }] : [];
    },
  };
  Aurora.register(def);
})();
