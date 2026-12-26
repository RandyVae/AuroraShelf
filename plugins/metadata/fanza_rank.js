/* Clean-room AuroraCore metadata plugin: fanza_rank */
(function () {
  const BASE = "https://www.dmm.co.jp";
  Aurora.register({
    key: "metadata-fanza",
    name: "FANZA 榜单",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "jav",
    metadataOnly: true,
    color: "#E11D48",
    description: "FANZA 映像与同人热销榜（含声明式 18+ 确认）",
    homepage: BASE,
    domains: ["www.dmm.co.jp", "video.dmm.co.jp", "accounts.dmm.co.jp"],
    network: {
      mode: "auto",
      vpnHint: true,
      confirmation: { selector: "a[href*='age_check']", readySelector: "#list, .ranking-list", message: "请在确认页完成 18+ 年龄确认" },
    },
    rankings: [{ key: "daily", label: "映像日榜", category: "jav", section: "market", metric: "销量" }],
    async ranking() {
      const res = await this.http.request({
        url: BASE + "/digital/videoa/-/ranking/=/term=daily/",
        method: "GET",
      });
      if (/age_check/i.test(String(res.url || "")) || /age_check_done|age_check\/=/i.test(String(res.body || ""))) {
        throw Aurora.error("CONFIRM_REQUIRED", "请在确认页完成 FANZA 18+ 年龄确认", { url: res.url });
      }
      if (!res.ok) {
        throw Aurora.error("HTTP", "FANZA 返回 HTTP " + res.status, { status: res.status, url: res.url });
      }
      const doc = Aurora.html.parse(res.body);
      const items = doc.querySelectorAll("#list li, .tmb, [data-cid]").map(function (el) {
        const a = el.querySelector("a[href*='/cid='], a[href*='cid=']");
        if (!a) return null;
        const href = a.getAttribute("href") || "";
        const m = /cid=([^/?&]+)/.exec(href);
        const img = el.querySelector("img");
        return {
          id: m ? m[1] : href,
          workCode: m ? m[1].toUpperCase() : "",
          title: img ? (img.getAttribute("alt") || "") : Aurora.html.text(el),
          cover: img ? (img.getAttribute("src") || "") : "",
          url: href,
        };
      }).filter(Boolean);
      return { items: items, page: 1, hasNext: false };
    },
  });
})();
