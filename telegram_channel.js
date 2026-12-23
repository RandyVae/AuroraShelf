/* Clean-room AuroraCore creator plugin: telegram_channel */
(function () {
  const BASE = "https://t.me";

  function extractBgUrl(node) {
    if (!node) return "";
    const style = String(node.getAttribute("style") || "");
    const sm = /background-image:\s*url\(['"]?([^'")]+)['"]?\)/i.exec(style);
    return sm ? sm[1] : "";
  }

  function extractMediaUrls(container) {
    const urls = [];
    const seen = new Set();
    function push(u) {
      const clean = String(u || "").trim();
      if ((clean.startsWith("https://") || clean.startsWith("http://")) && !seen.has(clean)) {
        seen.add(clean);
        urls.push(clean);
      }
    }
    const nodes = container.querySelectorAll(".tgme_widget_message_photo_wrap, .tgme_widget_message_video_thumb");
    for (let i = 0; i < nodes.length; i++) {
      push(extractBgUrl(nodes[i]));
    }
    const videos = container.querySelectorAll("video[poster]");
    for (let i = 0; i < videos.length; i++) {
      push(videos[i].getAttribute("poster"));
    }
    return urls;
  }

  function parseChannelHtml(channel, html) {
    const doc = Aurora.html.parse(html);
    const msgs = doc.querySelectorAll(".tgme_widget_message_wrap");
    const items = [];
    let minId = 0;
    for (let i = 0; i < msgs.length; i++) {
      const m = msgs[i];
      const msgEl = m.querySelector(".tgme_widget_message");
      const postId = msgEl ? String(msgEl.getAttribute("data-post") || "").trim() : "";
      if (!postId) continue;
      const numericPart = Number(postId.split("/")[1] || 0);
      if (numericPart > 0 && (minId === 0 || numericPart < minId)) {
        minId = numericPart;
      }
      const textEl = m.querySelector(".tgme_widget_message_text");
      const mediaUrls = extractMediaUrls(m);
      const cover = mediaUrls[0] || "";
      const timeEl = m.querySelector("time[datetime]");
      const titleText = String(Aurora.html.text(textEl) || "").replace(/\s+/g, " ").trim() || postId;
      items.push({
        id: postId,
        title: titleText.slice(0, 120),
        author: "@" + channel,
        subtitle: "@" + channel,
        cover: cover,
        url: BASE + "/" + postId,
        publishedAt: timeEl ? (timeEl.getAttribute("datetime") || "") : "",
        mediaKind: "article",
      });
    }
    const hasMore = Boolean(doc.querySelector("a.tme_messages_more") && minId > 0);
    return {
      items: items.reverse(),
      cursor: minId > 0 ? String(minId) : "",
      hasNext: hasMore,
    };
  }

  const def = {
    key: "telegram_channel",
    name: "Telegram 公共频道",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "article",
    category: "feed",
    color: "#229ED9",
    description: "Telegram 公开频道订阅流、图文动态与公共相册",
    homepage: BASE,
    domains: ["t.me", "telegram.org", "telegram.me", "telesco.pe"],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "telegram",
    feeds: [{ key: "telegram", label: "官方动态" }],
    async feed(key, opts) {
      const ch = String(key || "telegram").replace(/^@/, "");
      const before = (opts && opts.cursor) || "";
      const html = await this.http.text(BASE + "/s/" + encodeURIComponent(ch), {
        params: before ? { before: before } : undefined,
      });
      return parseChannelHtml(ch, html);
    },
    async search(opts) {
      const ch = String((opts && opts.keyword) || "").trim()
        .replace(/^@/, "")
        .replace(/^https?:\/\/(?:t|telegram)\.me\/(?:s\/)?/i, "")
        .split(/[/?#]/)[0];
      if (!ch) return { items: [], cursor: "", hasNext: false };
      const html = await this.http.text(BASE + "/s/" + encodeURIComponent(ch));
      return parseChannelHtml(ch, html);
    },
    async detail(id) {
      const cleanId = String(id || "").trim();
      const html = await this.http.text(BASE + "/" + cleanId, { params: { embed: 1 } });
      const doc = Aurora.html.parse(html);
      const text = String(Aurora.html.text(doc.querySelector(".tgme_widget_message_text")) || "").trim();
      const images = extractMediaUrls(doc);
      const blocks = [];
      if (text) blocks.push({ type: "text", text: text });
      for (let i = 0; i < images.length; i++) {
        blocks.push({ type: "image", url: images[i] });
      }
      const ch = cleanId.split("/")[0] || "telegram";
      return {
        id: cleanId,
        title: text.replace(/\s+/g, " ").slice(0, 100) || cleanId,
        author: "@" + ch,
        cover: images[0] || "",
        url: BASE + "/" + cleanId,
        text: text,
        images: images,
        blocks: blocks,
        description: text,
        chapters: null,
        singleChapterId: "_",
      };
    },
    subscription: {
      normalize: function (raw) {
        const clean = String(raw || "").trim()
          .replace(/^https?:\/\/(?:t|telegram)\.me\/(?:s\/)?/i, "")
          .replace(/^@/, "")
          .split(/[/?#]/)[0];
        if (!/^[A-Za-z0-9_]{4,40}$/.test(clean)) {
          throw Aurora.error("CONFIG", "请输入 Telegram 公开频道用户名");
        }
        return { id: clean, label: "@" + clean };
      },
      async posts(target, opts) {
        const before = (opts && opts.cursor) || "";
        const html = await this.http.text(BASE + "/s/" + encodeURIComponent(target), {
          params: before ? { before: before } : undefined,
        });
        return parseChannelHtml(target, html);
      },
      async media(target, opts) {
        const res = await this.subscription.posts.call(this, target, opts);
        return {
          items: res.items.filter(function (x) { return Boolean(x.cover); }),
          cursor: res.cursor,
          hasNext: res.hasNext,
        };
      },
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "posts", label: "公开频道名", hint: "例如 @telegram" }],
  });
  Aurora.register(def);
})();
