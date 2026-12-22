/* Clean-room AuroraCore creator plugin: x_creator */
(function () {
  const BASE = "https://x.com";
  const def = {
    key: "x_creator",
    name: "X 创作者订阅",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "article",
    category: "feed",
    color: "#111827",
    description: "X（Twitter）博主订阅流与公共相册（需登录会话 Cookie）",
    homepage: BASE,
    domains: ["x.com", "twitter.com", "api.x.com", "pbs.twimg.com", "video.twimg.com"],
    account: {
      type: "cookies",
      title: "X 登录会话",
      hint: "在内置浏览器完成登录后点击同步会话，仅保存本站 Cookie",
      required: true,
      loginUrl: BASE + "/i/flow/login",
      cookieUrl: BASE,
      requiredCookies: ["auth_token", "ct0"],
      loginDomains: ["x.com", "twitter.com"],
    },
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "following",
    feeds: [{ key: "following", label: "关注动态" }],
    async feed() {
      const ck = this.cookies.get(BASE);
      if (!ck || !ck.ct0) {
        throw Aurora.error("AUTH_REQUIRED", "请先点击「去验证/登录」完成 X 站内登录并同步会话");
      }
      throw Aurora.error("CONFIG", "请在上方站内搜索输入博主 @username，或前往「订阅与追更」关注博主");
    },
    async search(opts) {
      const kw = String((opts && opts.keyword) || "").trim();
      if (!kw) return { items: [], hasNext: false };
      return {
        items: [{ id: kw.replace(/^@/, ""), title: "@" + kw.replace(/^@/, ""), url: BASE + "/" + encodeURIComponent(kw.replace(/^@/, "")), mediaKind: "article" }],
        hasNext: false,
      };
    },
    async detail(id) {
      const handle = String(id || "").replace(/^@/, "");
      return {
        id: handle,
        title: "@" + handle,
        url: BASE + "/" + encodeURIComponent(handle),
        description: "打开 X 博主主页查看最新图文与视频动态。",
        blocks: [{ type: "text", text: "请在授权会话中查看 @" + handle + " 的最新动态。" }],
        chapters: null,
        singleChapterId: "_",
      };
    },
    subscription: {
      normalize: function (raw) {
        const clean = String(raw || "").trim()
          .replace(/^https?:\/\/(?:www\.|mobile\.)?(?:x|twitter)\.com\//i, "")
          .split(/[/?#]/)[0].replace(/^@/, "");
        if (!/^[A-Za-z0-9_]{1,30}$/.test(clean)) {
          throw Aurora.error("CONFIG", "请输入有效的 X 用户名，例如 @username");
        }
        return { id: clean, label: "@" + clean };
      },
      async posts(target) {
        const html = await this.http.text(BASE + "/" + encodeURIComponent(target));
        const doc = Aurora.html.parse(html);
        const desc = doc.querySelector("meta[property='og:description']");
        const title = doc.querySelector("meta[property='og:title']");
        const items = title ? [{
          id: target + "_profile",
          title: title.getAttribute("content") || ("@" + target),
          description: desc ? (desc.getAttribute("content") || "") : "",
          url: BASE + "/" + encodeURIComponent(target),
        }] : [];
        return { items: items, hasNext: false, cursor: "" };
      },
      async media(target) {
        const res = await this.subscription.posts.call(this, target);
        return { items: res.items, hasNext: false };
      },
    },
  };
  Aurora.enableUpdateSubscriptions(def, {
    dimensions: [{ key: "posts", label: "博主用户名", hint: "例如 @username" }],
  });
  Aurora.register(def);
})();
