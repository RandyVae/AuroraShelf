/* Clean-room AuroraCore reverse-search plugin: yandex_visual_rs */
(function () {
  const BASE = "https://yandex.com";
  Aurora.register({
    key: "yandex_visual_rs",
    name: "Yandex 视觉搜图",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "other",
    reverseSearchOnly: true,
    reverseSearchCategory: "general",
    color: "#EF4444",
    description: "通用图片反查（支持传入图片 URL 或生成 Yandex 检索链接）",
    homepage: BASE,
    domains: ["yandex.com"],
    network: { mode: "auto", vpnHint: true },
    async reverseSearch(image) {
      const imgUrl = (image && image.url) || "";
      if (/^https:\/\//.test(imgUrl)) {
        return [{ title: "在 Yandex 视觉搜索打开", url: BASE + "/images/search?rpt=imageview&url=" + encodeURIComponent(imgUrl) }];
      }
      return [{ title: "请上传至公开 HTTPS 图床或使用浏览器打开 Yandex Images", url: BASE + "/images/search?rpt=imageview" }];
    },
  });
})();
