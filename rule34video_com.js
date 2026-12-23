/* Clean-room AuroraCore plugin: rule34video_com (video/anime) */
(function () {
  const BASE = "https://rule34video.com";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const cards = doc.querySelectorAll(".item.thumb, .list-videos .item");
    for (let i = 0; i < cards.length; i++) {
      const c = cards[i];
      const a = c.querySelector("a[href*='/video/']");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      const m = /\/video\/(\d+\/[^/?#]+)/.exec(href) || /\/video\/(\d+)\//.exec(href);
      if (!m) continue;
      const img = c.querySelector("img");
      let cover = "";
      if (img) {
        const attrs = ["data-rd-src", "data-rd-jpg", "data-original", "data-src", "src"];
        for (let j = 0; j < attrs.length; j++) {
          const val = String(img.getAttribute(attrs[j]) || "").trim();
          if (val && !val.startsWith("data:")) {
            cover = val;
            break;
          }
        }
      }
      items.push({
        id: m[1],
        title: Aurora.html.text(c.querySelector(".title")) || (img ? img.getAttribute("alt") : "") || m[1],
        cover: cover,
        duration: Aurora.html.text(c.querySelector(".time")),
        mediaKind: "video",
      });
    }
    return { items: items, hasNext: items.length >= 20 };
  }
  const def = {
    key: "rule34video_com",
    name: "Rule34Video",
    version: "1.0.2",
    minAppVersion: "2.20.0",
    type: "video",
    category: "anime",
    color: "#84CC16",
    description: "3D 同人与动漫短视频聚合",
    homepage: BASE,
    domains: ["rule34video.com"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "webview", origin: BASE },
    defaultFeed: "latest",
    feeds: [
      { key: "latest", label: "最新" },
      { key: "top", label: "热门" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const path = key === "top" ? "/top-rated/" + page + "/" : "/latest-updates/" + page + "/";
      const parsed = parseCards(await this.http.text(BASE + path));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!kw) return { items: [], page: page, hasNext: false };
      const parsed = parseCards(await this.http.text(BASE + "/search/" + encodeURIComponent(kw) + "/" + page + "/"));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const url = BASE + "/video/" + String(id).replace(/^\/+|\/+$/g, "") + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const tags = doc.querySelectorAll(".tags a").map(function (a) { return Aurora.html.text(a); }).filter(Boolean);
      return { id: String(id), title: Aurora.html.text(doc.querySelector("h1.title_video, h1")) || String(id), cover: "", url: url, tags: tags, chapters: null, singleChapterId: "_", mediaKind: "video" };
    },
    async webVideo(id) {
      const url = BASE + "/video/" + String(id).replace(/^\/+|\/+$/g, "") + "/";
      return { url: url, headers: { Referer: BASE + "/" } };
    },
  };
  Aurora.enableUpdateSubscriptions(def, { dimensions: [{ key: "search", label: "标签搜索", hint: "输入角色或标签" }] });
  Aurora.register(def);
})();
