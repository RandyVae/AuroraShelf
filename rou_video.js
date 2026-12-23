/* Clean-room AuroraCore plugin: rou_video (video/adult) */
(function () {
  const BASE = "https://rou.video";
  function parseCards(html) {
    const doc = Aurora.html.parse(html);
    const items = [];
    const links = doc.querySelectorAll("a[href^='/v/']");
    const seen = new Set();
    for (let i = 0; i < links.length; i++) {
      const a = links[i];
      const href = a.getAttribute("href") || "";
      const id = href.replace(/^\/v\//, "").split(/[/?#]/)[0];
      if (!id || seen.has(id)) continue;
      seen.add(id);
      const img = a.querySelector("img");
      items.push({
        id: id,
        title: Aurora.html.text(a) || (img ? img.getAttribute("alt") : "") || id,
        cover: img ? (img.getAttribute("src") || img.getAttribute("data-src") || "") : "",
        mediaKind: "video",
      });
    }
    if (items.length === 0) {
      const re = /id:"([a-z0-9]{10,})"(?:(?!coverImageUrl:).){0,900}name:"((?:\\.|[^"\\])+)"(?:(?!coverImageUrl:).){0,900}coverImageUrl:"(https?:\/\/[^"]+)"/g;
      let m;
      while ((m = re.exec(html)) !== null) {
        const id = m[1];
        if (seen.has(id)) continue;
        seen.add(id);
        let title = m[2];
        try {
          title = JSON.parse('"' + m[2] + '"');
        } catch (e) {}
        items.push({
          id: id,
          title: title || id,
          cover: m[3],
          mediaKind: "video",
        });
      }
    }
    return { items: items, hasNext: items.length >= 16 };
  }
  const def = {
    key: "rou_video",
    name: "Rou.Video",
    version: "1.0.1",
    minAppVersion: "2.20.0",
    type: "video",
    category: "adult",
    color: "#DC2626",
    description: "综合高清成人视频与 HLS 流聚合",
    homepage: BASE,
    domains: ["rou.video"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    media: { mode: "native", origin: BASE },
    defaultFeed: "latest",
    feeds: [
      { key: "latest", label: "最新" },
      { key: "hot", label: "热门" },
    ],
    async feed(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const path = key === "hot" ? "/v?order=viewCount&page=" + page : "/v?order=createdAt&page=" + page;
      const parsed = parseCards(await this.http.text(BASE + path));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const parsed = parseCards(await this.http.text(BASE + "/search", { params: { q: kw, page: page } }));
      return { items: parsed.items, page: page, hasNext: parsed.hasNext };
    },
    async detail(id) {
      const url = BASE + "/v/" + encodeURIComponent(id);
      const html = await this.http.text(url);
      const doc = Aurora.html.parse(html);
      return { id: String(id), title: Aurora.html.text(doc.querySelector("h1")) || String(id), cover: "", url: url, tags: [], chapters: null, singleChapterId: "_", mediaKind: "video" };
    },
    async videos(id) {
      const url = BASE + "/v/" + encodeURIComponent(id);
      const html = await this.http.text(url);
      const m = /(https:\/\/[^'"\s]+\.m3u8[^'"\s]*)/.exec(html);
      if (!m) throw Aurora.error("PARSE", "未找到 Rou.Video HLS 地址");
      return [{ quality: 1080, label: "HLS", url: m[1], format: "hls", headers: { Referer: url }, preferred: true }];
    },
    async webVideo(id) {
      return { url: BASE + "/v/" + encodeURIComponent(id), headers: { Referer: BASE + "/" } };
    },
  };
  Aurora.enableUpdateSubscriptions(def, { dimensions: [{ key: "search", label: "关键词", hint: "输入标题或标签" }] });
  Aurora.register(def);
})();
