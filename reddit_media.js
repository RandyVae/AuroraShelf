/* Clean-room AuroraCore creator plugin: reddit_media */
(function () {
  const BASE = "https://www.reddit.com";
  function mapChildren(data) {
    const children = (data && data.data && Array.isArray(data.data.children)) ? data.data.children : [];
    const items = [];
    for (let i = 0; i < children.length; i++) {
      const p = children[i].data;
      if (!p || !p.id) continue;
      const thumb = (p.preview && p.preview.images && p.preview.images[0] && p.preview.images[0].source && p.preview.images[0].source.url)
        ? Aurora.html.unescape(p.preview.images[0].source.url)
        : (p.thumbnail && p.thumbnail.startsWith("https://") ? p.thumbnail : "");
      items.push({
        id: String(p.id),
        title: String(p.title || p.id),
        author: "u/" + String(p.author || ""),
        cover: thumb,
        url: BASE + (p.permalink || ""),
        mediaKind: p.is_video ? "video" : "article",
        extra: { subreddit: p.subreddit || "", mediaUrl: p.url_overridden_by_dest || "" },
      });
    }
    return { items: items, after: (data && data.data && data.data.after) || "" };
  }
  const def = {
    key: "reddit_media",
    name: "Reddit 订阅社区",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "article",
    category: "feed",
    color: "#FF4500",
    description: "Reddit 子版块与用户订阅流、相册聚合",
    homepage: BASE,
    domains: ["www.reddit.com", "reddit.com", "old.reddit.com", "i.redd.it"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "cosplay",
    feeds: [
      { key: "cosplay", label: "Cosplay" },
      { key: "anime", label: "Anime" },
    ],
    async feed(key, opts) {
      const sub = key === "anime" ? "anime" : "cosplay";
      const after = (opts && opts.cursor) || "";
      const data = await this.http.json(BASE + "/r/" + sub + "/hot.json", {
        params: { raw_json: 1, limit: 25, after: after || undefined },
        headers: { "User-Agent": "Netgrey/2.21" },
      });
      const mapped = mapChildren(data);
      return { items: mapped.items, cursor: mapped.after, hasNext: Boolean(mapped.after) };
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      if (!kw) return { items: [], hasNext: false };
      const data = await this.http.json(BASE + "/search.json", {
        params: { q: kw, raw_json: 1, limit: 25, include_over_18: 1 },
        headers: { "User-Agent": "Netgrey/2.21" },
      });
      const mapped = mapChildren(data);
      return { items: mapped.items, cursor: mapped.after, hasNext: Boolean(mapped.after) };
    },
    async detail(id) {
      const data = await this.http.json(BASE + "/comments/" + encodeURIComponent(id) + ".json", {
        params: { raw_json: 1 },
        headers: { "User-Agent": "Netgrey/2.21" },
      });
      const post = data && data[0] && data[0].data && data[0].data.children && data[0].data.children[0] && data[0].data.children[0].data;
      if (!post) throw Aurora.error("NOT_FOUND", "帖子不存在");
      const mediaUrl = post.url_overridden_by_dest || "";
      const blocks = [];
      if (post.selftext) blocks.push({ type: "text", text: post.selftext });
      if (/\.(jpg|jpeg|png|webp|gif)(\?|$)/i.test(mediaUrl)) blocks.push({ type: "image", url: mediaUrl });
      return {
        id: String(post.id),
        title: String(post.title || post.id),
        author: "u/" + String(post.author || ""),
        cover: blocks.find(function (b) { return b.type === "image"; }) ? mediaUrl : "",
        url: BASE + (post.permalink || ""),
        blocks: blocks,
        chapters: null,
        singleChapterId: "_",
      };
    },
    subscription: {
      normalize: function (raw) {
        const clean = String(raw || "").trim().replace(/^https?:\/\/(?:www\.)?reddit\.com\//i, "").replace(/\/+$/, "");
        if (!clean) throw Aurora.error("CONFIG", "请输入 r/版块 或 u/用户");
        const target = /^(r|u|user)\//i.test(clean) ? clean.replace(/^user\//i, "u/") : "r/" + clean;
        return { id: target, label: target };
      },
      async posts(target, opts) {
        const path = target.startsWith("u/") ? "/user/" + target.slice(2) + "/submitted.json" : "/" + target + "/new.json";
        const data = await this.http.json(BASE + path, {
          params: { raw_json: 1, limit: 25, after: (opts && opts.cursor) || undefined },
          headers: { "User-Agent": "Netgrey/2.21" },
        });
        const mapped = mapChildren(data);
        return { items: mapped.items, cursor: mapped.after, hasNext: Boolean(mapped.after) };
      },
      async media(target, opts) {
        const res = await this.subscription.posts.call(this, target, opts);
        return {
          items: res.items.filter(function (it) { return Boolean(it.cover); }),
          cursor: res.cursor,
          hasNext: res.hasNext,
        };
      },
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [
      { key: "search", label: "搜索关键词", hint: "输入关键词" },
      { key: "posts", label: "子版块或用户", hint: "例如 r/cosplay 或 u/name" },
    ],
  });
  Aurora.register(def);
})();
