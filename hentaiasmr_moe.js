/* Clean-room AuroraCore plugin: hentaiasmr_moe (voice/asmr) */
(function () {
  const BASE = "https://hentaiasmr.moe";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const cards = doc.querySelectorAll("article.post, .post-item");
    for (let i = 0; i < cards.length; i++) {
      const c = cards[i];
      const a = c.querySelector("h2 a, h3 a, a[href]");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      const id = href.replace(BASE, "").replace(/^\/+|\/+$/g, "");
      if (!id) continue;
      const img = c.querySelector("img");
      items.push({ id: id, title: Aurora.html.text(a) || id, cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "", mediaKind: "voice" });
    }
    return { items: items, hasNext: items.length >= 12 };
  }
  const def = {
    key: "hentaiasmr_moe",
    name: "HentaiASMR",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "voice",
    category: "asmr",
    color: "#8B5CF6",
    description: "日语与中文音声在线试听聚合",
    homepage: BASE,
    domains: ["hentaiasmr.moe"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新" }],
    async feed(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseCards(await this.http.text(BASE + "/page/" + page + "/"));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseCards(await this.http.text(BASE + "/page/" + page + "/", { params: { s: kw } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const url = BASE + "/" + String(id).replace(/^\/+/, "") + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const audioUrls = doc.querySelectorAll("audio source, a[href$='.mp3']").map(function (el) { return el.getAttribute("src") || el.getAttribute("href") || ""; }).filter(Boolean);
      return {
        id: String(id),
        title: Aurora.html.text(doc.querySelector("h1.entry-title, h1")) || String(id),
        cover: "",
        url: url,
        tags: ["ASMR"],
        chapters: audioUrls.map(function (u, i) { return { id: String(id) + ":" + i, title: "音轨 " + (i + 1), url: u }; }),
        mediaKind: "voice",
      };
    },
  };
  Aurora.register(def);
})();
