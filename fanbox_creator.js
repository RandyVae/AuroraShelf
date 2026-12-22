/* Clean-room AuroraCore creator plugin: fanbox_creator */
(function () {
  const API = "https://api.fanbox.cc";
  const BASE = "https://www.fanbox.cc";
  const def = {
    key: "fanbox_creator",
    name: "pixivFANBOX",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "comic",
    category: "feed",
    color: "#EAB308",
    description: "FANBOX 创作者投稿流、相册与更新订阅",
    homepage: BASE,
    domains: ["www.fanbox.cc", "api.fanbox.cc", "downloads.fanbox.cc"],
    imageHeaders: { Referer: BASE + "/" },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新投稿" }],
    async feed() {
      throw Aurora.error("CONFIG", "请在上方站内搜索输入创作者 ID，或点击「去验证/登录」同步账号会话");
    },
    async search(opts) {
      const creatorId = String((opts && opts.keyword) || "").trim().replace(/^@/, "");
      if (!creatorId) return { items: [], hasNext: false };
      const res = await this.subscription.posts.call(this, creatorId);
      return { items: res.items, hasNext: false };
    },
    async detail(id) {
      const data = await this.http.json(API + "/post.info", {
        params: { postId: id },
        headers: { Origin: BASE, Referer: BASE + "/" },
      });
      const b = (data && data.body) || {};
      return {
        id: String(id),
        title: String(b.title || id),
        author: String(b.creatorId || ""),
        cover: b.coverImageUrl || "",
        description: String(b.excerpt || ""),
        url: BASE + "/@" + encodeURIComponent(b.creatorId || "") + "/posts/" + id,
        chapters: null,
        singleChapterId: String(id),
      };
    },
    async chapter(id) {
      const data = await this.http.json(API + "/post.info", {
        params: { postId: id },
        headers: { Origin: BASE, Referer: BASE + "/" },
      });
      const images = (data && data.body && data.body.body && data.body.body.images) || [];
      return images.map(function (img) {
        return { url: img.originalUrl || img.thumbnailUrl || "", headers: { Referer: BASE + "/" } };
      }).filter(function (x) { return Boolean(x.url); });
    },
    subscription: {
      normalize: function (raw) {
        const clean = String(raw || "").trim().replace(/^https?:\/\/(?:www\.)?fanbox\.cc\/@?/i, "").replace(/^@/, "").split(/[/?#]/)[0];
        if (!clean) throw Aurora.error("CONFIG", "请输入 FANBOX 创作者 ID");
        return { id: clean, label: "@" + clean };
      },
      async posts(target) {
        const data = await this.http.json(API + "/post.listCreator", {
          params: { creatorId: target, limit: 20 },
          headers: { Origin: BASE, Referer: BASE + "/" },
        });
        const items = ((data && data.body && data.body.items) || []).map(function (it) {
          return {
            id: String(it.id),
            title: String(it.title || it.id),
            author: String(it.creatorId || target),
            cover: it.coverImageUrl || "",
            mediaKind: "comic",
          };
        });
        return { items: items, hasNext: false, cursor: "" };
      },
      async media(target) {
        const res = await this.subscription.posts.call(this, target);
        return { items: res.items.filter(function (x) { return Boolean(x.cover); }), hasNext: false };
      },
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "posts", label: "创作者 ID", hint: "例如 @creator" }],
  });
  Aurora.register(def);
})();
