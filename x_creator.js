/* Clean-room AuroraCore creator plugin: x_creator */
(function () {
  const BASE = "https://x.com";
  const FX_API = "https://api.fxtwitter.com";

  function safeSlice(s, n) {
    return Array.from(String(s || "")).slice(0, n).join("");
  }

  function normalizeHandle(raw) {
    return String(raw || "").trim()
      .replace(/^https?:\/\/(?:www\.|mobile\.)?(?:x|twitter)\.com\//i, "")
      .split(/[/?#]/)[0]
      .replace(/^@/, "");
  }

  function mapTweetItem(t, fallbackHandle) {
    if (!t || !t.id) return null;
    const screenName = String((t.author && t.author.screen_name) || fallbackHandle || "").replace(/^@/, "");
    const authorName = String((t.author && t.author.name) || ("@" + screenName));
    const media = t.media || {};
    const photos = Array.isArray(media.photos) ? media.photos : [];
    const videos = Array.isArray(media.videos) ? media.videos : [];
    const cover = (photos[0] && photos[0].url) || (videos[0] && videos[0].thumbnail_url) || "";
    const cleanText = String(t.text || "").replace(/\s+/g, " ").trim();
    const id = (screenName || fallbackHandle || "i") + "/" + String(t.id);
    return {
      id: id,
      title: safeSlice(cleanText, 120) || ("@" + (screenName || fallbackHandle) + " · " + t.id),
      author: "@" + (screenName || fallbackHandle),
      subtitle: authorName,
      cover: cover,
      url: t.url || (BASE + "/" + encodeURIComponent(screenName || fallbackHandle || "i") + "/status/" + encodeURIComponent(String(t.id))),
      publishedAt: t.created_at || "",
      mediaKind: "article",
    };
  }

  async function fetchFxProfileMedia(http, rawHandle, cursor) {
    const handle = normalizeHandle(rawHandle);
    if (!/^[A-Za-z0-9_]{1,30}$/.test(handle)) {
      throw Aurora.error("CONFIG", "请输入有效的 X 用户名，例如 @PlayStation");
    }
    const res = await http.get(FX_API + "/2/profile/" + encodeURIComponent(handle) + "/media", {
      params: cursor ? { cursor: String(cursor) } : undefined,
      headers: { Accept: "application/json", "User-Agent": "Netgrey/2.22" },
    });
    if (!res.ok) {
      throw Aurora.error(
        res.status === 404 ? "NOT_FOUND" : "HTTP",
        "无法加载 @" + handle + " 的公开动态（HTTP " + res.status + "）"
      );
    }
    let data = null;
    try { data = JSON.parse(res.body || "{}"); } catch (_) {
      throw Aurora.error("PARSE", "X 公开动态数据解析失败，请稍后重试");
    }
    const rows = Array.isArray(data && data.results) ? data.results : [];
    const items = [];
    for (let i = 0; i < rows.length; i++) {
      const mapped = mapTweetItem(rows[i], handle);
      if (mapped) items.push(mapped);
    }
    const nextCursor = (data && data.cursor && data.cursor.bottom) ? String(data.cursor.bottom) : "";
    return {
      items: items,
      cursor: nextCursor,
      hasNext: Boolean(nextCursor && items.length > 0),
    };
  }

  const def = {
    key: "x_creator",
    name: "X 创作者订阅",
    version: "1.2.2",
    minAppVersion: "2.20.0",
    type: "article",
    category: "feed",
    color: "#111827",
    description: "X（Twitter）公开博主图文流与订阅更新（可登录同步会话）",
    homepage: BASE,
    domains: ["x.com", "twitter.com", "api.x.com", "api.fxtwitter.com", "pbs.twimg.com", "video.twimg.com"],
    imageHeaders: { Referer: BASE + "/" },
    account: {
      type: "cookies",
      title: "X 登录会话",
      hint: "在内置浏览器完成登录后点击同步会话，仅保存本站 Cookie",
      required: false,
      loginUrl: BASE + "/i/flow/login",
      cookieUrl: BASE,
      requiredCookies: ["auth_token", "ct0"],
      loginDomains: ["x.com", "twitter.com"],
    },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "PlayStation",
    feeds: [
      { key: "PlayStation", label: "PlayStation" },
      { key: "NASA", label: "NASA" },
    ],
    async feed(key, opts) {
      const handle = normalizeHandle(key) || "PlayStation";
      return await fetchFxProfileMedia(this.http, handle, opts && opts.cursor);
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      if (!kw) return { items: [], hasNext: false };
      const handle = normalizeHandle(kw);
      if (!/^[A-Za-z0-9_]{1,30}$/.test(handle)) {
        throw Aurora.error("CONFIG", "请输入有效的 X 博主用户名，例如 @NASA 或链接");
      }
      return await fetchFxProfileMedia(this.http, handle, opts && opts.cursor);
    },
    async detail(id) {
      const raw = String(id || "").trim();
      const parts = raw.split("/").filter(Boolean);
      const handle = parts.length >= 2 ? normalizeHandle(parts[0]) : "i";
      const tweetId = parts.length >= 2 ? parts[1] : (parts[0] || "");
      if (!tweetId) throw Aurora.error("CONFIG", "无效的推文 ID");
      const res = await this.http.get(
        FX_API + "/" + encodeURIComponent(handle) + "/status/" + encodeURIComponent(tweetId),
        { headers: { Accept: "application/json", "User-Agent": "Netgrey/2.22" } }
      );
      if (!res.ok) {
        throw Aurora.error(res.status === 404 ? "NOT_FOUND" : "HTTP", "无法加载推文详情（HTTP " + res.status + "）");
      }
      let data = null;
      try { data = JSON.parse(res.body || "{}"); } catch (_) {
        throw Aurora.error("PARSE", "推文详情解析失败");
      }
      const t = (data && data.tweet) || {};
      const media = t.media || {};
      const photos = Array.isArray(media.photos) ? media.photos : [];
      const videos = Array.isArray(media.videos) ? media.videos : [];
      const images = [];
      const blocks = [];
      const textParts = [];
      if (t.text) {
        const cleanBody = String(t.text).trim();
        textParts.push(cleanBody);
        blocks.push({ type: "text", text: cleanBody });
      }
      for (let i = 0; i < photos.length; i++) {
        const u = photos[i] && photos[i].url;
        if (u) {
          images.push(u);
          blocks.push({ type: "image", url: u });
        }
      }
      for (let i = 0; i < videos.length; i++) {
        const v = videos[i] || {};
        if (v.thumbnail_url) {
          images.push(v.thumbnail_url);
          blocks.push({ type: "image", url: v.thumbnail_url });
        }
        if (v.url) {
          const vNote = "视频链接：" + v.url;
          textParts.push(vNote);
          blocks.push({ type: "text", text: vNote });
        }
      }
      const screenName = String((t.author && t.author.screen_name) || handle);
      const author = "@" + screenName;
      const fullText = textParts.join("\n\n");
      const title = safeSlice(String(t.text || "").replace(/\s+/g, " ").trim(), 100) || (author + " · " + tweetId);
      return {
        id: raw,
        title: title,
        author: author,
        cover: images[0] || "",
        url: t.url || (BASE + "/" + encodeURIComponent(screenName) + "/status/" + encodeURIComponent(tweetId)),
        text: fullText,
        images: images,
        blocks: blocks,
        description: fullText,
        chapters: null,
        singleChapterId: "_",
      };
    },
    subscription: {
      normalize: function (raw) {
        const clean = normalizeHandle(raw);
        if (!/^[A-Za-z0-9_]{1,30}$/.test(clean)) {
          throw Aurora.error("CONFIG", "请输入有效的 X 用户名，例如 @username");
        }
        return { id: clean, label: "@" + clean };
      },
      async posts(target, opts) {
        return await fetchFxProfileMedia(this.http, target, opts && opts.cursor);
      },
      async media(target, opts) {
        return await fetchFxProfileMedia(this.http, target, opts && opts.cursor);
      },
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "posts", label: "博主用户名", hint: "例如 @PlayStation" }],
  });
  Aurora.register(def);
})();
