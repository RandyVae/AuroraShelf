/* Clean-room AuroraCore reverse-search plugin: google_lens_rs */
(function () {
  const BASE = "https://lens.google.com";
  Aurora.register({
    key: "google_lens_rs",
    name: "Google Lens",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "other",
    reverseSearchOnly: true,
    reverseSearchCategory: "general",
    color: "#4285F4",
    description: "Google Lens 通用视觉搜索跳转（支持 HTTPS 图片直链）",
    homepage: BASE,
    domains: ["lens.google.com"],
    network: { mode: "auto", vpnHint: true },
    async reverseSearch(image) {
      const imgUrl = (image && image.url) || "";
      if (/^https:\/\//.test(imgUrl)) {
        return [{ title: "在 Google Lens 中反查此图", url: BASE + "/uploadbyurl?url=" + encodeURIComponent(imgUrl) }];
      }
      return [{ title: "打开 Google Lens 上传检索", url: BASE + "/" }];
    },
  });
})();
