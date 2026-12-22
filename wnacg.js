/* Clean-room AuroraCore plugin: wnacg (comic/doujin with dynamic domain resolver) */
(function () {
  const DEFAULT_ORIGIN = "https://www.wnacg.com";

  const resolver = Aurora.createDomainResolver({
    initialOrigin: DEFAULT_ORIGIN,
    accept: function (origin) {
      return /^https:\/\/(?:www\.)?wnacg[0-9a-z-]*\.(?:com|org|ru|top|cc)$/i.test(origin);
    },
    discover: async function () {
      return [DEFAULT_ORIGIN, "https://www.wnacg01.cc", "https://www.wnacg02.cc"];
    },
    verify: function (html) {
      return typeof html === "string" && /wnacg|紳士漫畫|绅士漫画/i.test(html);
    },
  });

  function parseList(html, origin) {
    const doc = Aurora.html.parse(html);
    const cards = doc.querySelectorAll(".gallary_item");
    const items = [];
    for (let i = 0; i < cards.length; i++) {
      const card = cards[i];
      const link = card.querySelector(".pic_box a");
      const img = card.querySelector(".pic_box img");
      if (!link) continue;
      const href = link.getAttribute("href") || "";
      const idMatch = /aid-(\d+)/.exec(href);
      if (!idMatch) continue;
      let cover = img ? (img.getAttribute("data-original") || img.getAttribute("src") || "") : "";
      if (cover.startsWith("//")) cover = "https:" + cover;
      else if (cover.startsWith("/")) cover = origin + cover;
      const title = Aurora.html.text(card.querySelector(".title a")) || (link.getAttribute("title") || idMatch[1]);
      items.push({
        id: idMatch[1],
        title: title,
        cover: cover,
        mediaKind: "comic",
        subtitle: Aurora.html.text(card.querySelector(".info_col")),
      });
    }
    const hasNext = Boolean(doc.querySelector(".f_left .next a, .paginator .next a"));
    return { items: items, hasNext: hasNext };
  }

  const def = {
    key: "wnacg",
    name: "绅士漫画",
    version: "1.1.0",
    minAppVersion: "2.19.0",
    type: "comic",
    category: "doujin",
    color: "#3F7DE8",
    description: "汉化漫画与同人图集，内置动态域名自愈",
    homepage: DEFAULT_ORIGIN,
    domains: ["wnacg.com", "wnacg01.cc", "wnacg02.cc"],
    linkPatterns: ["wnacg[0-9a-z.-]*/photos-index-aid-(\\d+)"],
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
      const title = Aurora.html.text(doc.querySelector("#bodywrap h2")) || cleanId;
      let cover = "";
      const img = doc.querySelector(".uwthumb img");
      if (img) {
        cover = img.getAttribute("src") || "";
        if (cover.startsWith("//")) cover = "https:" + cover;
      }
      const tags = doc.querySelectorAll(".tagshow").map(function (el) { return Aurora.html.text(el); }).filter(Boolean);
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
      const re = /url\s*:\s*fast_img_host\s*\+\s*["']([^"']+)["']/g;
      let m;
      while ((m = re.exec(out.response.body)) !== null) {
        pages.push({ url: "https:" + (m[1].startsWith("//") ? m[1] : "//" + m[1].replace(/^\/+/, "")), headers: { Referer: out.origin + "/" } });
      }
      if (!pages.length) {
        const doc = Aurora.html.parse(out.response.body);
        doc.querySelectorAll("img").forEach(function (img) {
          let src = img.getAttribute("src") || "";
          if (src.startsWith("//")) src = "https:" + src;
          if (/qy0\.ru|img\.wnacg/i.test(src)) pages.push({ url: src, headers: { Referer: out.origin + "/" } });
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
