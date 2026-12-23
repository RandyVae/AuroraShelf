/* Clean-room AuroraCore creator plugin: reddit_media */
(function () {
  const BASE = "https://www.reddit.com";
  const BROWSER_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.5 Mobile/15E148 Safari/604.1";

  function cleanUrl(u) {
    return Aurora.html.unescape(String(u || "")).trim();
  }

  function extractPostMedia(p) {
    const imgs = [];
    const seen = new Set();
    function pushImg(raw) {
      const u = cleanUrl(raw);
      if ((u.startsWith("https://") || u.startsWith("http://")) && !seen.has(u)) {
        seen.add(u);
        imgs.push(u);
      }
    }
    if (p.gallery_data && Array.isArray(p.gallery_data.items) && p.media_metadata) {
      for (let i = 0; i < p.gallery_data.items.length; i++) {
        const mid = String(p.gallery_data.items[i].media_id || "");
        const meta = p.media_metadata[mid];
        if (meta && meta.status === "valid" && meta.s) {
          pushImg(meta.s.u || meta.s.gif || "");
        }
      }
    }
    if (p.preview && Array.isArray(p.preview.images) && p.preview.images[0] && p.preview.images[0].source) {
      pushImg(p.preview.images[0].source.url);
    }
    const dest = cleanUrl(p.url_overridden_by_dest || p.url || "");
    if (/\.(jpg|jpeg|png|webp|gif)(\?|$)/i.test(dest)) {
      pushImg(dest);
    }
    if (imgs.length === 0 && p.thumbnail && String(p.thumbnail).startsWith("https://")) {
      pushImg(p.thumbnail);
    }
    return imgs;
  }

  function mapChildren(data) {
    const children = (data && data.data && Array.isArray(data.data.children)) ? data.data.children : [];
    const items = [];
    for (let i = 0; i < children.length; i++) {
      const p = children[i] && children[i].data;
      if (!p || !p.id) continue;
      const imgs = extractPostMedia(p);
      items.push({
        id: String(p.id),
        title: String(p.title || p.id),
        author: "u/" + String(p.author || ""),
        subtitle: p.subreddit_name_prefixed || (p.subreddit ? "r/" + p.subreddit : "Reddit"),
        cover: imgs[0] || "",
        url: BASE + (p.permalink || ""),
        mediaKind: p.is_video ? "video" : "article",
        extra: { subreddit: p.subreddit || "", mediaUrl: p.url_overridden_by_dest || "" },
      });
    }
    const after = (data && data.data && data.data.after) ? String(data.data.after) : "";
    return { items: items, cursor: after, hasNext: Boolean(after) };
  }

  function parseShredditHtml(html) {
    const doc = Aurora.html.parse(html);
    const nodes = doc.querySelectorAll("shreddit-post");
    if (!nodes || nodes.length === 0) return null;
    const items = [];
    const seen = new Set();
    for (let i = 0; i < nodes.length; i++) {
      const n = nodes[i];
      const rawId = String(n.getAttribute("id") || "").replace(/^t3_/, "");
      if (!rawId || seen.has(rawId)) continue;
      seen.add(rawId);
      const img = n.querySelector("img[src*='redd.it']");
      const cover = img ? cleanUrl(img.getAttribute("src")) : "";
      const author = String(n.getAttribute("author") || "");
      const sub = String(n.getAttribute("subreddit-name") || "");
      items.push({
        id: rawId,
        title: String(n.getAttribute("post-title") || rawId),
        author: author ? ("u/" + author) : "Reddit",
        subtitle: sub ? ("r/" + sub) : "Reddit",
        cover: cover,
        url: BASE + String(n.getAttribute("permalink") || ""),
        publishedAt: String(n.getAttribute("created-timestamp") || ""),
        mediaKind: "article",
      });
    }
    if (items.length === 0) return null;
    return { items: items, cursor: "", hasNext: false };
  }

  async function fetchRedditJsonOrHtml(http, jsonPath, htmlPath, params) {
    const res = await http.get(BASE + jsonPath, {
      params: params,
      headers: { Accept: "application/json", "User-Agent": BROWSER_UA },
    });
    const raw = String(res.body || "").trim();
    if (res.ok && (raw.startsWith("{") || raw.startsWith("["))) {
      try {
        return { kind: "json", data: JSON.parse(raw) };
      } catch (_) {}
    }
    if (htmlPath) {
      const htmlRes = await http.get(BASE + htmlPath, {
        headers: { Accept: "text/html,application/xhtml+xml", "User-Agent": BROWSER_UA },
      });
      const htmlBody = String(htmlRes.body || "");
      if (htmlRes.ok && htmlBody.indexOf("<shreddit-post") >= 0) {
        const parsed = parseShredditHtml(htmlBody);
        if (parsed) return { kind: "html", page: parsed };
      }
    }
    throw Aurora.error(
      "AUTH_REQUIRED",
      "Reddit 当前网络限制匿名访问，请点击「去验证 / 登录」在内置浏览器登录 Reddit 并同步会话后重试"
    );
  }

  const def = {
    key: "reddit_media",
    name: "Reddit 订阅社区",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "article",
    category: "feed",
    color: "#FF4500",
    description: "Reddit 子版块与用户订阅流、相册聚合（需登录会话）",
    homepage: BASE,
    domains: [
      "www.reddit.com",
      "reddit.com",
      "old.reddit.com",
      "accounts.reddit.com",
      "oauth.reddit.com",
      "i.redd.it",
      "preview.redd.it",
      "v.redd.it",
    ],
    account: {
      type: "cookies",
      title: "登录 Reddit",
      hint: "请在内置浏览器登录 Reddit 后点击「同步会话」",
      required: false,
      loginUrl: BASE + "/login/",
      cookieUrl: BASE + "/",
      requiredCookies: ["reddit_session"],
      loginDomains: [
        "reddit.com",
        "www.reddit.com",
        "old.reddit.com",
        "accounts.reddit.com",
        "oauth.reddit.com",
        "accounts.google.com",
        "appleid.apple.com",
        "account.apple.com",
      ],
    },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "cosplay",
    feeds: [
      { key: "cosplay", label: "Cosplay" },
      { key: "anime", label: "Anime" },
    ],
    async feed(key, opts) {
      const sub = key === "anime" ? "anime" : "cosplay";
      const after = (opts && opts.cursor) || "";
      const out = await fetchRedditJsonOrHtml(
        this.http,
        "/r/" + sub + "/hot.json",
        "/r/" + sub + "/",
        { raw_json: 1, limit: 25, after: after || undefined }
      );
      return out.kind === "html" ? out.page : mapChildren(out.data);
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      if (!kw) return { items: [], cursor: "", hasNext: false };
      const out = await fetchRedditJsonOrHtml(
        this.http,
        "/search.json",
        "",
        { q: kw, raw_json: 1, limit: 25, include_over_18: 1 }
      );
      return mapChildren(out.data);
    },
    async detail(id) {
      const cleanId = String(id || "").trim();
      const out = await fetchRedditJsonOrHtml(
        this.http,
        "/comments/" + encodeURIComponent(cleanId) + ".json",
        "",
        { raw_json: 1 }
      );
      const data = out.data;
      const post = data && data[0] && data[0].data && data[0].data.children && data[0].data.children[0] && data[0].data.children[0].data;
      if (!post) throw Aurora.error("NOT_FOUND", "帖子不存在");
      const images = extractPostMedia(post);
      const blocks = [];
      const text = String(post.selftext || "").trim();
      if (text) blocks.push({ type: "text", text: text });
      for (let i = 0; i < images.length; i++) {
        blocks.push({ type: "image", url: images[i] });
      }
      return {
        id: String(post.id),
        title: String(post.title || post.id),
        author: "u/" + String(post.author || ""),
        cover: images[0] || "",
        url: BASE + (post.permalink || ""),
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
        const clean = String(raw || "").trim().replace(/^https?:\/\/(?:www\.)?reddit\.com\//i, "").replace(/\/+$/, "");
        if (!clean) throw Aurora.error("CONFIG", "请输入 r/版块 或 u/用户");
        const target = /^(r|u|user)\//i.test(clean) ? clean.replace(/^user\//i, "u/") : "r/" + clean;
        return { id: target, label: target };
      },
      async posts(target, opts) {
        const jsonPath = target.startsWith("u/") ? "/user/" + target.slice(2) + "/submitted.json" : "/" + target + "/new.json";
        const htmlPath = target.startsWith("u/") ? "" : "/" + target + "/";
        const out = await fetchRedditJsonOrHtml(
          this.http,
          jsonPath,
          htmlPath,
          { raw_json: 1, limit: 25, after: (opts && opts.cursor) || undefined }
        );
        return out.kind === "html" ? out.page : mapChildren(out.data);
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
