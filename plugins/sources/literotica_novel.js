/* Clean-room AuroraCore plugin: literotica_novel (novel/novel) */
(function () {
  const BASE = "https://www.literotica.com";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const links = doc.querySelectorAll("a[href*='/s/']");
    const seen = new Set();
    for (let i = 0; i < links.length; i++) {
      const a = links[i];
      const href = a.getAttribute("href") || "";
      const m = /\/s\/([^/?#]+)/.exec(href);
      if (!m || seen.has(m[1])) continue;
      seen.add(m[1]);
      items.push({ id: m[1], title: Aurora.html.text(a) || m[1], mediaKind: "novel" });
    }
    return { items: items, hasNext: items.length >= 12 };
  }
  const def = {
    key: "literotica_novel",
    name: "Literotica",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "novel",
    category: "novel",
    color: "#B91C1C",
    description: "英文短篇与连载文学纯净阅读",
    homepage: BASE,
    domains: ["www.literotica.com", "literotica.com"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "new",
    feeds: [{ key: "new", label: "最新" }],
    async feed(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseCards(await this.http.text(BASE + "/stories/new_submissions.php", { params: { page: page } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseCards(await this.http.text(BASE + "/search", { params: { q: kw, page: page } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const url = BASE + "/s/" + encodeURIComponent(id);
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      return { id: String(id), title: Aurora.html.text(doc.querySelector("h1")) || String(id), cover: "", url: url, tags: [], chapters: [{ id: String(id), title: "正文" }], singleChapterId: String(id), mediaKind: "novel" };
    },
    async textChapter(id) {
      const url = BASE + "/s/" + encodeURIComponent(id);
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const body = doc.querySelector(".aa_ht, .b-story-body-x, article");
      return { title: Aurora.html.text(doc.querySelector("h1")) || String(id), text: body ? Aurora.html.paragraphs(body.innerHTML || "").join("\n\n") : "", images: [] };
    },
  };
  Aurora.register(def);
})();
