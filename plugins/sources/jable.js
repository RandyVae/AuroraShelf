/* Clean-room AuroraCore plugin: jable (video/jav with declarative 18+ age confirmation) */
(function () {
  const BASE = "https://jable.tv";

  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const cards = doc.querySelectorAll(".video-img-box");
    const items = [];
    for (let i = 0; i < cards.length; i++) {
      const card = cards[i];
      const link = card.querySelector(".title a, .img-box a");
      if (!link) continue;
      const href = link.getAttribute("href") || "";
      const m = /\/videos\/([^/]+)\/?/.exec(href);
      if (!m) continue;
      const img = card.querySelector("img");
      const cover = img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "";
      const title = Aurora.html.text(card.querySelector(".title a")) || m[1];
      const duration = Aurora.html.text(card.querySelector(".label"));
      const codeMatch = /\b([A-Za-z]{2,8}-\d{2,6})\b/.exec(title);
      items.push({
        id: m[1],
        title: title,
        cover: cover,
        duration: duration,
        workCode: codeMatch ? codeMatch[1].toUpperCase() : undefined,
        mediaKind: "video",
      });
    }
    const hasNext = Boolean(doc.querySelector(".pagination .page-item a[data-parameters]"));
    return { items: items, hasNext: hasNext };
  }

  const def = {
    key: "jable",
    name: "JableTV",
    version: "1.0.0",
    minAppVersion: "2.19.0",
    type: "video",
    category: "jav",
    color: "#FF6B35",
    description: "JAV 高清影片，支持声明式 18+ 确认与 HLS 播放",
    homepage: BASE,
    domains: ["jable.tv"],
    linkPatterns: ["jable\\.tv/videos/([^/?#]+)"],
    idPattern: "^([a-z0-9-]+-\\d+)$",
    imageHeaders: { Referer: BASE + "/" },
    network: {
      mode: "auto",
      vpnHint: true,
      confirmation: {
        selector: "button[data-action='confirm-age'], .age-gate-confirm",
        readySelector: ".video-img-box, #site-content",
        requiredCookies: [],
        message: "请在确认页完成 18+ 年龄确认后继续浏览 JableTV",
      },
    },
    media: { mode: "native", origin: BASE },
    defaultFeed: "hot",
    feeds: [
      { key: "hot", label: "热门" },
      { key: "latest", label: "最新" },
    ],

    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const path = key === "latest"
        ? "/latest-updates/" + (page > 1 ? page + "/" : "")
        : "/hot/" + (page > 1 ? page + "/" : "");
      const html = await this.http.text(BASE + path);
      const parsed = parseCards(html);
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },

    async search(opts) {
      const keyword = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!keyword) return { items: [], page: page, hasNext: false };
      const url = BASE + "/search/" + encodeURIComponent(keyword) + "/" + (page > 1 ? page + "/" : "");
      const html = await this.http.text(url);
      const parsed = parseCards(html);
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },

    async detail(id) {
      const slug = String(id).trim();
      const pageUrl = BASE + "/videos/" + slug + "/";
      const html = await this.http.text(pageUrl);
      const doc = Aurora.html.parse(html);
      const title = Aurora.html.text(doc.querySelector(".header-left h4")) || slug;
      const tags = doc.querySelectorAll(".tags a").map(function (a) { return Aurora.html.text(a); }).filter(Boolean);
      const posterMatch = /poster\s*:\s*["']([^"']+)["']/.exec(html);
      return {
        id: slug,
        title: title,
        cover: posterMatch ? posterMatch[1] : "",
        url: pageUrl,
        tags: tags,
        chapters: null,
        singleChapterId: "_",
        mediaKind: "video",
      };
    },

    async videos(id) {
      const slug = String(id).trim();
      const pageUrl = BASE + "/videos/" + slug + "/";
      const html = await this.http.text(pageUrl);
      const hlsMatch = /var\s+hlsUrl\s*=\s*['"]([^'"]+\.m3u8[^'"]*)['"]/.exec(html);
      if (!hlsMatch) throw Aurora.error("PARSE", "未找到视频播放地址");
      return [
        {
          quality: 1080,
          label: "HLS 自适应",
          url: hlsMatch[1],
          format: "hls",
          headers: { Referer: pageUrl, Origin: BASE },
          preferred: true,
        },
      ];
    },
  };

  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "search", label: "搜索关键词", hint: "输入关键词或演员名" },
      { key: "code", label: "完整番号", hint: "例如 ABP-123" },
    ],
  });

  Aurora.register(def);
})();
