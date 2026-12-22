/* Clean-room AuroraCore metadata plugin: javbus_meta */
(function () {
  const BASE = "https://www.javbus.com";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = doc.querySelectorAll("#waterfall .item a.movie-box").map(function (a) {
      const href = a.getAttribute("href") || "";
      const img = a.querySelector("img");
      const code = Aurora.html.text(a.querySelector("date"));
      const id = href.split("/").pop() || code;
      return { id: id, title: img ? (img.getAttribute("title") || code) : code, workCode: code, cover: img ? (img.getAttribute("src") || "") : "", url: href };
    }).filter(function (x) { return Boolean(x.id); });
    if (items.length === 0 && /driver-verify|Age Verification/i.test(String(html || ""))) {
      throw Aurora.error("AUTH_REQUIRED", "请点击「去验证/登录」完成 JavBus 18+ 年龄确认");
    }
    return items;
  }
  Aurora.register({
    key: "metadata-javbus",
    name: "JavBus 资料",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "jav",
    metadataOnly: true,
    color: "#16A34A",
    description: "番号元数据、剧照与发行时间检索",
    homepage: BASE,
    domains: ["www.javbus.com", "javbus.com"],
    network: {
      mode: "auto",
      vpnHint: true,
      confirmation: {
        selector: "form[action*='driver-verify'], button.btn-primary, input[type='submit']",
        readySelector: "#waterfall .item",
        requiredCookies: ["age"],
      },
    },
    rankings: [{ key: "latest", label: "最新发行", category: "jav", section: "market", metric: "发行日期" }],
    async ranking(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const items = parseCards(await this.http.text(BASE + (page > 1 ? "/page/" + page : "/")));
      return { items: items, page: page, hasNext: items.length >= 20 };
    },
    async metadataSearch(query, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const items = parseCards(await this.http.text(BASE + "/search/" + encodeURIComponent(query) + "/" + page));
      return { items: items, page: page, hasNext: items.length >= 20 };
    },
    async metadataDetail(id) {
      const url = BASE + "/" + encodeURIComponent(id);
      const html = await this.http.text(url);
      if (/driver-verify|Age Verification/i.test(String(html || "")) && html.indexOf("bigImage") === -1) {
        throw Aurora.error("AUTH_REQUIRED", "请点击「去验证/登录」完成 JavBus 18+ 年龄确认");
      }
      const doc = Aurora.html.parse(html);
      const img = doc.querySelector("a.bigImage img");
      const stars = doc.querySelectorAll(".star-name a").map(function (a) { return Aurora.html.text(a); }).filter(Boolean);
      return { id: String(id), title: Aurora.html.text(doc.querySelector("h3")) || String(id), workCode: String(id), cover: img ? (img.getAttribute("src") || "") : "", actors: stars, url: url };
    },
  });
})();
