/* Clean-room AuroraCore plugin: syosetu_novel (novel/novel) */
(function () {
  const BASE = "https://ncode.syosetu.com";
  const API = "https://api.syosetu.com/novelapi/api/";
  const def = {
    key: "syosetu_novel",
    name: "成为小说家吧",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "novel",
    category: "novel",
    color: "#059669",
    description: "Syosetu 日语轻小说官方 JSON API 与章节连载阅读",
    homepage: BASE,
    domains: ["ncode.syosetu.com", "api.syosetu.com"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "rank",
    feeds: [{ key: "rank", label: "人气榜" }, { key: "latest", label: "最新更新" }],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const order = key === "latest" ? "new" : "hyoka";
      const data = await this.http.json(API, { params: { out: "json", of: "n-t-w-s", order: order, lim: 20, st: (page - 1) * 20 + 1 } });
      const rows = Array.isArray(data) ? data.slice(1) : [];
      return {
        items: rows.map(function (r) {
          return { id: String(r.ncode || "").toLowerCase(), title: String(r.title || ""), author: String(r.writer || ""), description: String(r.story || ""), mediaKind: "novel" };
        }).filter(function (x) { return Boolean(x.id); }),
        page: page,
        hasNext: rows.length >= 20,
      };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const data = await this.http.json(API, { params: { out: "json", of: "n-t-w-s", word: kw, lim: 20, st: (page - 1) * 20 + 1 } });
      const rows = Array.isArray(data) ? data.slice(1) : [];
      return {
        items: rows.map(function (r) {
          return { id: String(r.ncode || "").toLowerCase(), title: String(r.title || ""), author: String(r.writer || ""), description: String(r.story || ""), mediaKind: "novel" };
        }),
        page: page,
        hasNext: rows.length >= 20,
      };
    },
    async detail(id) {
      const url = BASE + "/" + encodeURIComponent(id) + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const eps = doc.querySelectorAll(".p-eplist__subtitle, .subtitle a").map(function (a, i) {
        const href = a.getAttribute("href") || "";
        const num = href.replace(/\/+$/, "").split("/").pop() || String(i + 1);
        return { id: String(id) + ":" + num, title: Aurora.html.text(a) || ("第" + (i + 1) + "话") };
      });
      return {
        id: String(id),
        title: Aurora.html.text(doc.querySelector(".p-novel__title, .novel_title")) || String(id),
        author: Aurora.html.text(doc.querySelector(".p-novel__author a, .novel_writername a")),
        cover: "",
        url: url,
        tags: ["轻小说"],
        chapters: eps.length ? eps : [{ id: String(id) + ":1", title: "第1话" }],
        mediaKind: "novel",
      };
    },
    async textChapter(chapterId) {
      const parts = String(chapterId).split(":");
      const url = BASE + "/" + encodeURIComponent(parts[0]) + "/" + encodeURIComponent(parts[1] || "1") + "/";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      const body = doc.querySelector(".p-novel__body, #novel_honbun");
      return { title: Aurora.html.text(doc.querySelector(".p-novel__title, .novel_subtitle")) || chapterId, text: body ? Aurora.html.paragraphs(body.innerHTML || "").join("\n\n") : "", images: [] };
    },
  };
  Aurora.enableUpdateSubscriptions(def, { dimensions: [{ key: "work", label: "追更 Ncode", hint: "例如 n1234ab" }] });
  Aurora.register(def);
})();
