/* Clean-room AuroraCore reverse-search plugin: ehentai_sha1_rs */
(function () {
  const BASE = "https://e-hentai.org";
  Aurora.register({
    key: "ehentai_sha1_rs",
    name: "E-Hentai SHA1 搜图",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "doujin",
    reverseSearchOnly: true,
    reverseSearchCategory: "gallery",
    color: "#8B4513",
    description: "通过图片 SHA-1 哈希快速定位 E-Hentai 同人本出处",
    homepage: BASE,
    domains: ["e-hentai.org"],
    network: { mode: "auto", vpnHint: true },
    async reverseSearch(image) {
      const sha1 = (image && image.sha1) || (image && image.base64 ? Aurora.crypto.sha1Hex(image.base64) : "");
      if (!sha1) throw Aurora.error("CONFIG", "缺少图片 SHA-1 哈希");
      const url = BASE + "/?f_shash=" + encodeURIComponent(sha1) + "&fs_similar=1&fs_covers=1";
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      return doc.querySelectorAll("table.itg tr").map(function (tr) {
        const a = tr.querySelector("td.glname a, td.gl3c a");
        if (!a) return null;
        return { title: Aurora.html.text(a.querySelector(".glink")) || Aurora.html.text(a), url: a.getAttribute("href") || url };
      }).filter(Boolean).slice(0, 12);
    },
  });
})();
