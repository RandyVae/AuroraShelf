/* Clean-room AuroraCore creator plugin: telegram_channel */
(function () {
  const BASE = "https://t.me";
  function parseChannelHtml(channel, html) {
    const doc = Aurora.html.parse(html);
    const msgs = doc.querySelectorAll(".tgme_widget_message_wrap");
    const items = [];
    for (let i = 0; i < msgs.length; i++) {
      const m = msgs[i];
      const msgEl = m.querySelector(".tgme_widget_message");
      const postId = msgEl ? (msgEl.getAttribute("data-post") || "") : "";
      const textEl = m.querySelector(".tgme_widget_message_text");
      const photoEl = m.querySelector(".tgme_widget_message_photo_wrap");
      let cover = "";
      if (photoEl) {
        const style = photoEl.getAttribute("style") || "";
        const sm = /background-image:url\('([^']+)'\)/.exec(style);
        if (sm) cover = sm[1];
      }
      const timeEl = m.querySelector("time[datetime]");
      const titleText = Aurora.html.text(textEl) || postId;
      if (!postId) continue;
      items.push({
        id: postId,
        title: titleText.slice(0, 120),
        author: "@" + channel,
        cover: cover,
        url: BASE + "/" + postId,
        publishedAt: timeEl ? (timeEl.getAttribute("datetime") || "") : "",
        mediaKind: cover ? "article" : "article",
      });
    }
    return items.reverse();
  }
  const def = {
    key: "telegram_channel",
    name: "Telegram 公共频道",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "article",
    category: "feed",
    color: "#229ED9",
    description: "Telegram 公开频道订阅流、图文动态与公共相册",
    homepage: BASE,
    domains: ["t.me", "telegram.org"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "telegram",
    feeds: [{ key: "telegram", label: "官方动态" }],
    async feed(key, opts) {
      const ch = String(key || "telegram").replace(/^@/, "");
      const before = (opts && opts.cursor) || "";
      const html = await this.http.text(BASE + "/s/" + encodeURIComponent(ch), {
        params: before ? { before: before } : undefined,
      });
      const items = parseChannelHtml(ch, html);
      return { items: items, hasNext: items.length >= 10, cursor: "" };
    },
    async search(opts) {
      const ch = String((opts && opts.keyword) || "").trim().replace(/^@/, "").replace(/^https?:\/\/t\.me\/(?:s\/)?/i, "").split(/[/?#]/)[0];
      if (!ch) return { items: [], hasNext: false };
      const html = await this.http.text(BASE + "/s/" + encodeURIComponent(ch));
      return { items: parseChannelHtml(ch, html), hasNext: false };
    },
    async detail(id) {
      const html = await this.http.text(BASE + "/" + id, { params: { embed: 1 } });
      const doc = Aurora.html.parse(html);
      const text = Aurora.html.text(doc.querySelector(".tgme_widget_message_text"));
      return {
        id: String(id),
        title: text.slice(0, 80) || String(id),
        url: BASE + "/" + id,
        blocks: [{ type: "text", text: text }],
        chapters: null,
        singleChapterId: "_",
      };
    },
    subscription: {
      normalize: function (raw) {
        const clean = String(raw || "").trim().replace(/^https?:\/\/t\.me\/(?:s\/)?/i, "").replace(/^@/, "").split(/[/?#]/)[0];
        if (!/^[A-Za-z0-9_]{4,40}$/.test(clean)) {
          throw Aurora.error("CONFIG", "请输入 Telegram 公开频道用户名");
        }
        return { id: clean, label: "@" + clean };
      },
      async posts(target) {
        const html = await this.http.text(BASE + "/s/" + encodeURIComponent(target));
        return { items: parseChannelHtml(target, html), hasNext: false, cursor: "" };
      },
      async media(target) {
        const res = await this.subscription.posts.call(this, target);
        return { items: res.items.filter(function (x) { return Boolean(x.cover); }), hasNext: false };
      },
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "posts", label: "公开频道名", hint: "例如 @telegram" }],
  });
  Aurora.register(def);
})();
