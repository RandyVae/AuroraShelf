/* Clean-room AuroraCore plugin: wnacg (comic/doujin with desktop+mobile parser & domain resolver) */
(function () {
  const DEFAULT_ORIGIN = "https://www.wnacg.com";

  const resolver = Aurora.createDomainResolver({
    initialOrigin: DEFAULT_ORIGIN,
    accept: function (origin) {
      return /^https:\/\/(?:www\.)?wn(?:acg)?[0-9a-z-]*\.(?:com|org|ru|top|cc)$/i.test(origin);
    },
    discover: async function () {
      return [
        DEFAULT_ORIGIN,
        "https://www.wn01.cc",
        "https://www.wn02.cc",
        "https://www.wnacg01.cc",
        "https://www.wnacg02.cc",
      ];
    },
    verify: function (html) {
      return typeof html === "string" && /wnacg|紳士漫畫|绅士漫画|classify_container/i.test(html);
    },
  });

  function normalizeImgUrl(raw, origin) {
    const s = String(raw || "").trim().replace(/\\\//g, "/");
    if (!s) return "";
    if (/^https?:\/\//i.test(s)) return s;
    if (s.startsWith("//")) return "https://" + s.replace(/^\/+/, "");
    if (s.startsWith("/")) return origin + s;
    return "https://" + s.replace(/^\/+/, "");
  }

  function parseList(html, origin) {
    const doc = Aurora.html.parse(html);
    const desktopCards = doc.querySelectorAll(".gallary_item");
    const cards = desktopCards.length > 0 ? desktopCards : doc.querySelectorAll("#classify_container li, ul.col_2 li");
    const items = [];
    const seen = new Set();
    for (let i = 0; i < cards.length; i++) {
      const card = cards[i];
      const link = card.querySelector("a.ImgA, .pic_box a, a[href*='photos-index-aid-']");
      if (!link) continue;
      const href = link.getAttribute("href") || "";
      if (href.indexOf("/link-index-aid-") >= 0) continue;
      const idMatch = /aid-(\d+)/.exec(href);
      if (!idMatch || seen.has(idMatch[1])) continue;
      seen.add(idMatch[1]);
      const img = card.querySelector(".pic_box img, a.ImgA img, img");
      const rawCover = img ? (img.getAttribute("data-original") || img.getAttribute("data-src") || img.getAttribute("src") || "") : "";
      const titleEl = card.querySelector(".title a, .txtA, .txtA a");
      const title = Aurora.html.text(titleEl) || (link.getAttribute("title") || "") || (img ? (img.getAttribute("alt") || "") : "") || idMatch[1];
      items.push({
        id: idMatch[1],
        title: title,
        cover: normalizeImgUrl(rawCover, origin),
        mediaKind: "comic",
        subtitle: Aurora.html.text(card.querySelector(".info_col, .info")),
      });
    }
    const hasNext = Boolean(doc.querySelector(".f_left .next a, .paginator .next a, span.next a, .next a"));
    return { items: items, hasNext: hasNext };
  }

  const def = {
    key: "wnacg",
    name: "绅士漫画",
    version: "1.2.0",
    minAppVersion: "2.19.0",
    type: "comic",
    category: "doujin",
    color: "#3F7DE8",
    description: "汉化漫画与同人图集，内置双端解析与动态域名自愈",
    homepage: DEFAULT_ORIGIN,
    domains: ["wnacg.com", "wnacg01.cc", "wnacg02.cc", "wn01.cc", "wn02.cc", "qy0.ru"],
    linkPatterns: ["wn(?:acg)?[0-9a-z.-]*/photos-index-aid-(\\d+)"],
    idPattern: "^(\\d{4,8})$",
    imageHeaders: { Referer: DEFAULT_ORIGIN + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [
      { key: "latest", label: "最新" },
      { key: "doujin_cn", label: "汉化同人" },
      { key: "tankoubon", label: "单行本" },
    ],

    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      let path = "/albums-index-page-" + page + ".html";
      if (key === "doujin_cn") path = "/albums-index-page-" + page + "-cate-1.html";
      else if (key === "tankoubon") path = "/albums-index-page-" + page + "-cate-9.html";
      const out = await resolver.request(this, path, { method: "GET" });
      if (!out.response.ok) throw Aurora.error("HTTP", "站点返回 HTTP " + out.response.status, { status: out.response.status, params: { status: out.response.status } });
      const parsed = parseList(out.response.body, out.origin);
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },

    async search(opts) {
      const keyword = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      if (!keyword) return { items: [], page: page, hasNext: false };
      const path = "/search/?q=" + encodeURIComponent(keyword) + "&p=" + page;
      const out = await resolver.request(this, path, { method: "GET" });
      if (!out.response.ok) throw Aurora.error("HTTP", "站点返回 HTTP " + out.response.status, { status: out.response.status, params: { status: out.response.status } });
      const parsed = parseList(out.response.body, out.origin);
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },

    async detail(id) {
      const cleanId = String(id).trim();
      const out = await resolver.request(this, "/photos-index-aid-" + cleanId + ".html", { method: "GET" });
      if (!out.response.ok) throw Aurora.error("NOT_FOUND", "作品不存在");
      const doc = Aurora.html.parse(out.response.body);
      const title = Aurora.html.text(doc.querySelector("#comicName, #bodywrap h2")) || cleanId;
      const img = doc.querySelector("#Cover img, .uwthumb img");
      const cover = img ? normalizeImgUrl(img.getAttribute("src") || img.getAttribute("data-original") || "", out.origin) : "";
      const tags = doc.querySelectorAll("#mo-tags-wrap a, .tagshow").map(function (el) { return Aurora.html.text(el); }).filter(Boolean);
      return {
        id: cleanId,
        title: title,
        cover: cover,
        url: out.origin + "/photos-index-aid-" + cleanId + ".html",
        tags: tags,
        chapters: null,
        singleChapterId: "1",
        mediaKind: "comic",
      };
    },

    async chapter(id) {
      const cleanId = String(id).trim();
      const out = await resolver.request(this, "/photos-gallery-aid-" + cleanId + ".html", { method: "GET" });
      if (!out.response.ok) throw Aurora.error("HTTP", "章节加载失败", { status: out.response.status });
      const pages = [];
      const seen = new Set();
      const pushPage = function (raw) {
        const u = normalizeImgUrl(raw, out.origin);
        if (!u || seen.has(u)) return;
        seen.add(u);
        pages.push({ url: u, headers: { Referer: out.origin + "/" } });
      };
      const re = /url\s*:\s*fast_img_host\s*\+\s*\\?["']([^"'\\]+)\\?["']/g;
      let m;
      while ((m = re.exec(out.response.body)) !== null) {
        pushPage(m[1]);
      }
      if (!pages.length) {
        const doc = Aurora.html.parse(out.response.body);
        doc.querySelectorAll("img").forEach(function (img) {
          const src = normalizeImgUrl(img.getAttribute("src") || "", out.origin);
          if (/qy0\.ru|img\.wnacg/i.test(src)) pushPage(src);
        });
      }
      return { pages: pages };
    },
  };

  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "search", label: "搜索关键词", hint: "输入作品名、社团或标签" },
    ],
  });

  Aurora.register(def);
})();
