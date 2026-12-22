/* Clean-room AuroraCore metadata plugin: dlsite_rank */
(function () {
  const BASE = "https://www.dlsite.com";
  function parseRows(html) {
    const doc = Aurora.html.parse(html);
    return doc.querySelectorAll(".n_worklist_item, tr.search_result_list_box").map(function (el) {
      const a = el.querySelector("a[href*='/product_id/']");
      if (!a) return null;
      const href = a.getAttribute("href") || "";
      const m = /(RJ\d+|VJ\d+|BJ\d+)/i.exec(href);
      const img = el.querySelector("img");
      return {
        id: m ? m[1].toUpperCase() : href,
        workCode: m ? m[1].toUpperCase() : "",
        title: Aurora.html.text(el.querySelector(".work_name a, a[title]")) || (m ? m[1] : ""),
        author: Aurora.html.text(el.querySelector(".maker_name a")),
        cover: img ? (img.getAttribute("data-src") || img.getAttribute("src") || "") : "",
        url: href,
      };
    }).filter(Boolean);
  }
  Aurora.register({
    key: "metadata-dlsite",
    name: "DLsite 榜单",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "voice",
    category: "asmr",
    metadataOnly: true,
    color: "#2563EB",
    description: "DLsite 同人音声、漫画与游戏官方排行榜",
    homepage: BASE,
    domains: ["www.dlsite.com"],
    network: { mode: "auto", vpnHint: true },
    rankings: [
      { key: "maniax_day", label: "同人日榜", category: "doujin", section: "market", metric: "销量" },
      { key: "voice_week", label: "音声周榜", category: "asmr", section: "market", metric: "销量" },
    ],
    async ranking(key) {
      const path = key === "voice_week" ? "/maniax/ranking/week?category=voice" : "/maniax/ranking/day";
      const items = parseRows(await this.http.text(BASE + path));
      return { items: items, page: 1, hasNext: false };
    },
    async metadataSearch(query) {
      const items = parseRows(await this.http.text(BASE + "/maniax/fsr/=/keyword/" + encodeURIComponent(query) + "/"));
      return { items: items, page: 1, hasNext: false };
    },
  });
})();
