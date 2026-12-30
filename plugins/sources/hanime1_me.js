/* Clean-room AuroraCore plugin: hanime1_me (video/anime) */
(function () {
  const BASE = "https://hanime1.me";
  function parseItems(html) {
    const doc = Aurora.html.parse(html);
    const anchors = doc.querySelectorAll("a[href*='/watch?v=']");
    const seen = new Set();
    const items = [];
    for (let i = 0; i < anchors.length; i++) {
      const a = anchors[i];
      const href = a.getAttribute("href") || "";
      const m = /[?&]v=(\d+)/.exec(href);
      if (!m || seen.has(m[1])) continue;
      seen.add(m[1]);
      const img = a.querySelector("img");
      const titleEl = a.querySelector(".card-mobile-title, .home-rows-videos-title, h4");
      const title = Aurora.html.text(titleEl) || (img ? (img.getAttribute("alt") || "") : "") || ("#" + m[1]);
      items.push({
        id: m[1],
        title: title,
        cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "",
        duration: Aurora.html.text(a.querySelector(".card-mobile-duration")),
        mediaKind: "video",
      });
    }
    return { items: items, hasNext: items.length >= 12 };
  }
  const def = {
    key: "hanime1_me",
    name: "Hanime1",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "anime",
    color: "#E11D48",
    description: "里番、3D 动画与中文字幕视频流（纯解析）",
    homepage: BASE,
    domains: ["hanime1.me", "vdownload.hembed.com"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "native", origin: BASE },
    defaultFeed: "latest",
    feeds: [
      { key: "latest", label: "最新" },
      { key: "monthly", label: "本月热门" },
      { key: "cn", label: "中文字幕" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const params = { page: page };
      if (key === "monthly") params.sort = "本月排行";
      if (key === "cn") params.genre = "裏番";
      const html = await this.http.text(BASE + "/search", { params: params });
      const parsed = parseItems(html);
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const html = await this.http.text(BASE + "/search", { params: { query: kw, page: page } });
      const parsed = parseItems(html);
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const vid = String(id).trim();
      const url = BASE + "/watch?v=" + encodeURIComponent(vid);
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const title = Aurora.html.text(doc.querySelector("#shareBtn-title, h3")) || vid;
      const tags = doc.querySelectorAll(".single-video-tag a").map(function (a) { return Aurora.html.text(a); }).filter(Boolean);
      const poster = doc.querySelector("video#player");
      return {
        id: vid,
        title: title,
        cover: poster ? (poster.getAttribute("poster") || "") : "",
        url: url,
        tags: tags,
        chapters: null,
        singleChapterId: "_",
        mediaKind: "video",
      };
    },
    async videos(id) {
      const url = BASE + "/watch?v=" + encodeURIComponent(String(id).trim());
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const sources = doc.querySelectorAll("video#player source, video source").map(function (s) {
        const src = s.getAttribute("src") || s.getAttribute("data-src") || "";
        const size = parseInt(s.getAttribute("size") || "720", 10) || 720;
        return { quality: size, label: size + "p", url: src, format: src.includes(".m3u8") ? "hls" : "mp4", headers: { Referer: url }, preferred: false };
      }).filter(function (x) { return /^https:\/\//.test(x.url); });
      if (!sources.length) throw Aurora.error("PARSE", "未找到 Hanime1 视频直链");
      sources.sort(function (a, b) { return b.quality - a.quality; });
      sources[0].preferred = true;
      return sources;
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "search", label: "搜索关键词", hint: "例如 番剧名或标签" },
    ],
  });
  Aurora.register(def);
})();
