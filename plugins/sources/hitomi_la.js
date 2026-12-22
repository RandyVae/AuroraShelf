/* Clean-room AuroraCore comic plugin: hitomi_la */
(function () {
  const BASE = "https://hitomi.la";
  const LTN = "https://ltn.hitomi.la";
  const def = {
    key: "hitomi_la",
    name: "Hitomi.la",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "doujin",
    color: "#E11D48",
    description: "Hitomi.la 画廊索引与同人志元数据",
    homepage: BASE,
    domains: ["hitomi.la", "ltn.hitomi.la", "gold-usergeneratedcontent.net"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "index",
    feeds: [{ key: "index", label: "最新画廊" }],
    async feed() {
      const html = await this.http.text(BASE + "/index-chinese.html");
      const doc = Aurora.html.parse(html);
      const items = doc.querySelectorAll("h1.lillie a").slice(0, 24).map(function (a) {
        const href = a.getAttribute("href") || "";
        const m = /-(\d+)\.html/.exec(href);
        return {
          id: m ? m[1] : href,
          title: Aurora.html.text(a),
          url: href.startsWith("http") ? href : BASE + href,
          mediaKind: "comic",
        };
      }).filter(function (x) { return Boolean(x.id); });
      return { items: items, hasNext: false };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      if (!kw) return { items: [], hasNext: false };
      const tagSlug = encodeURIComponent(kw.toLowerCase().replace(/\s+/g, "_"));
      const html = await this.http.text(BASE + "/tag/" + tagSlug + "-chinese.html");
      const doc = Aurora.html.parse(html);
      const items = doc.querySelectorAll("h1.lillie a").slice(0, 24).map(function (a) {
        const href = a.getAttribute("href") || "";
        const m = /-(\d+)\.html/.exec(href);
        return { id: m ? m[1] : href, title: Aurora.html.text(a), url: href.startsWith("http") ? href : BASE + href };
      });
      return { items: items, hasNext: false };
    },
    async detail(id) {
      const raw = await this.http.text(LTN + "/galleries/" + encodeURIComponent(id) + ".js");
      const jsonText = raw.replace(/^var\s+galleryinfo\s*=\s*/, "").replace(/;\s*$/, "");
      const info = JSON.parse(jsonText);
      const tags = Array.isArray(info.tags) ? info.tags.map(function (t) { return t.tag; }).filter(Boolean) : [];
      return {
        id: String(info.id || id),
        title: String(info.title || id),
        tags: tags,
        url: BASE + "/reader/" + id + ".html",
        chapters: null,
        singleChapterId: String(id),
      };
    },
    async chapter(id) {
      const raw = await this.http.text(LTN + "/galleries/" + encodeURIComponent(id) + ".js");
      const info = JSON.parse(raw.replace(/^var\s+galleryinfo\s*=\s*/, "").replace(/;\s*$/, ""));
      const files = Array.isArray(info.files) ? info.files : [];
      return files.map(function (f) { return { url: BASE + "/reader/" + id + ".html#" + (f.name || "") }; });
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "tag", label: "标签", hint: "例如 stockings" }],
  });
  Aurora.register(def);
})();
