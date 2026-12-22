/* Clean-room AuroraCore reverse-search plugin: iqdb_rs (uses Aurora.http.multipart) */
(function () {
  const BASE = "https://iqdb.org";
  Aurora.register({
    key: "iqdb_rs",
    name: "IQDB 以图搜图",
    version: "1.0.0",
    minAppVersion: "2.21.0",
    type: "comic",
    category: "illustration",
    reverseSearchOnly: true,
    reverseSearchCategory: "gallery",
    color: "#0EA5E9",
    description: "二次元插画多图站联合反查（multipart 上传）",
    homepage: BASE,
    domains: ["iqdb.org"],
    network: { mode: "auto", vpnHint: true },
    async reverseSearch(image) {
      if (!image || !image.base64) throw Aurora.error("CONFIG", "请先选择图片");
      const res = await this.http.multipart(BASE + "/", [
        { name: "file", filename: image.filename || "query.jpg", contentType: image.mimeType || "image/jpeg", base64: image.base64 },
      ]);
      const doc = Aurora.html.parse((res && res.body) || "");
      return doc.querySelectorAll("#pages div table").map(function (t) {
        const a = t.querySelector("td.image a");
        const href = a ? (a.getAttribute("href") || "") : "";
        const url = href.startsWith("//") ? "https:" + href : href;
        const text = Aurora.html.text(t);
        const sim = /(\d{1,3})%\s*similarity/i.exec(text);
        return { title: text.slice(0, 80), similarity: sim ? parseInt(sim[1], 10) : undefined, url: url };
      }).filter(function (x) { return /^https:\/\//.test(x.url); });
    },
  });
})();
