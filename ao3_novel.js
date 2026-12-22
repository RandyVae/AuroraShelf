/* Clean-room AuroraCore plugin: ao3_novel (novel/novel) */
(function () {
  const BASE = "https://archiveofourown.org";
  function parseWorks(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const rows = doc.querySelectorAll("li.work.blurb");
    for (let i = 0; i < rows.length; i++) {
      const r = rows[i];
      const a = r.querySelector("h4.heading a[href*='/works/']");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      const m = /\/works\/(\d+)/.exec(href);
      if (!m) continue;
      const authorEl = r.querySelector("a[rel='author']");
      const tags = r.querySelectorAll(".tags li a.tag").slice(0, 8).map(function (t) { return Aurora.html.text(t); }).filter(Boolean);
      items.push({
        id: m[1],
        title: Aurora.html.text(a) || m[1],
        author: Aurora.html.text(authorEl),
        description: Aurora.html.text(r.querySelector("blockquote.summary")),
        tags: tags,
        mediaKind: "novel",
      });
    }
    return { items: items, hasNext: items.length >= 18 };
  }
  const def = {
    key: "ao3_novel",
    name: "AO3 小说",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "novel",
    category: "novel",
    color: "#990000",
    description: "Archive of Our Own 同人小说多章阅读与书签同步",
    homepage: BASE,
    domains: ["archiveofourown.org"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "updated",
    feeds: [{ key: "updated", label: "最新更新" }, { key: "kudos", label: "热度榜" }],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const sort = key === "kudos" ? "kudos_count" : "revised_at";
      const parsed = parseWorks(await this.http.text(BASE + "/works", { params: { "work_search[sort_column]": sort, page: page } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseWorks(await this.http.text(BASE + "/works/search", { params: { "work_search[query]": kw, page: page } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const url = BASE + "/works/" + encodeURIComponent(id) + "?view_adult=true";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const title = Aurora.html.text(doc.querySelector("h2.title.heading, h2.title")) || String(id);
      const author = Aurora.html.text(doc.querySelector("h3.byline a[rel='author']"));
      const tags = doc.querySelectorAll("dd.freeform a.tag").slice(0, 12).map(function (a) { return Aurora.html.text(a); }).filter(Boolean);
      const opts = doc.querySelectorAll("#selected_id option");
      const chapters = opts.length
        ? opts.map(function (o, i) { return { id: String(id) + ":" + (o.getAttribute("value") || i), title: Aurora.html.text(o) || ("Chapter " + (i + 1)) }; })
        : [{ id: String(id), title: "Full Work" }];
      return { id: String(id), title: title, author: author, description: Aurora.html.text(doc.querySelector(".summary blockquote")), cover: "", url: url, tags: tags, chapters: chapters, mediaKind: "novel" };
    },
    async textChapter(chapterId) {
      const parts = String(chapterId).split(":");
      const url = parts.length > 1
        ? BASE + "/works/" + encodeURIComponent(parts[0]) + "/chapters/" + encodeURIComponent(parts[1]) + "?view_adult=true"
        : BASE + "/works/" + encodeURIComponent(parts[0]) + "?view_adult=true&view_full_work=true";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const body = doc.querySelector("#chapters .userstuff, .chapter .userstuff");
      const paras = body ? Aurora.html.paragraphs(body.innerHTML || "") : [];
      return { title: Aurora.html.text(doc.querySelector("h3.title, h2.title")) || String(chapterId), text: paras.join("\n\n"), images: [] };
    },
  };
  Aurora.enableUpdateSubscriptions(def, { dimensions: [{ key: "work", label: "追更作品", hint: "输入 AO3 作品 ID 或链接" }, { key: "search", label: "标签搜索", hint: "输入 CP 或原作标签" }] });
  Aurora.register(def);
})();
