/* Clean-room AuroraCore metadata plugin: dlsite_rank */
(function () {
  const BASE = "https://www.dlsite.com";
  const DESKTOP_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
  function absUrl(raw) {
    const s = String(raw || "").trim();
    if (!s) return "";
    if (s.startsWith("//")) return "https:" + s;
    if (s.startsWith("/")) return BASE + s;
    return s;
  }
  function parseRows(html) {
    const doc = Aurora.html.parse(html);
    const out = [];
    const seen = new Set();
    const nodes = doc.querySelectorAll(".ranking_worklist li, .n_worklist_item, tr.search_result_list_box, li");
    for (let i = 0; i < nodes.length; i++) {
      const el = nodes[i];
      const a = el.querySelector("a[href*='/product_id/']");
      if (!a) continue;
      const href = a.getAttribute("href") || "";
      const m = /(RJ\d+|VJ\d+|BJ\d+)/i.exec(href);
      if (!m) continue;
      const code = m[1].toUpperCase();
      if (seen.has(code)) continue;
      const titleEl = el.querySelector(".work_name a, a[title], a[href*='/product_id/']");
      const title = Aurora.html.text(titleEl) || (titleEl && titleEl.getAttribute("title")) || "";
      if (!title) continue;
      seen.add(code);
      const img = el.querySelector("img");
      const rawCover = img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "";
      out.push({
        id: code,
        workCode: code,
        title: title,
        author: Aurora.html.text(el.querySelector(".maker_name a")),
        cover: absUrl(rawCover),
        url: absUrl(href),
      });
    }
    return out;
  }
  Aurora.register({
    key: "metadata-dlsite",
    name: "DLsite 榜单",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "voice",
    category: "asmr",
    metadataOnly: true,
    color: "#2563EB",
    description: "DLsite 同人音声、漫画与游戏官方排行榜",
    homepage: BASE,
    domains: ["www.dlsite.com", "img.dlsite.jp"],
    network: { mode: "auto", vpnHint: true },
    rankings: [
      { key: "maniax_day", label: "同人日榜", category: "doujin", section: "market", metric: "销量" },
      { key: "voice_week", label: "音声周榜", category: "asmr", section: "market", metric: "销量" },
    ],
    async ranking(key) {
      const path = key === "voice_week" ? "/maniax/ranking/week?category=voice" : "/maniax/ranking/day";
      const items = parseRows(await this.http.text(BASE + path, { headers: { "User-Agent": DESKTOP_UA } }));
      return { items: items, page: 1, hasNext: false };
    },
    async metadataSearch(query) {
      const items = parseRows(await this.http.text(BASE + "/maniax/fsr/=/keyword/" + encodeURIComponent(query) + "/", { headers: { "User-Agent": DESKTOP_UA } }));
      return { items: items, page: 1, hasNext: false };
    },
  });
})();
