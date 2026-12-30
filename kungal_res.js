/* Clean-room AuroraCore plugin: kungal_res (game/game) */
(function () {
  const BASE = "https://www.kungal.com";
  const IMG_CDN = "image.kungal.iloveren.link";

  function absUrl(raw) {
    const s = String(raw || "").trim();
    if (!s) return "";
    if (s.startsWith("//")) return "https:" + s;
    if (s.startsWith("/")) return BASE + s;
    return s;
  }

  function parseGalgameCards(html) {
    const doc = Aurora.html.parse(html);
    const anchors = doc.querySelectorAll("a[href^='/galgame/']");
    const seen = new Set();
    const items = [];
    for (let i = 0; i < anchors.length; i++) {
      const a = anchors[i];
      const href = String(a.getAttribute("href") || "");
      const m = /^\/galgame\/(\d+)(?:[/?#]|$)/.exec(href);
      if (!m || seen.has(m[1])) continue;
      const id = m[1];
      seen.add(id);
      const h2 = a.querySelector("h2, h3");
      const img = a.querySelector("img");
      const rawTitle = (h2 ? Aurora.html.text(h2) : "") || (img ? (img.getAttribute("alt") || "") : "") || Aurora.html.text(a);
      const title = String(rawTitle || "").replace(/\s+/g, " ").trim();
      if (!title) continue;
      const rawCover = img ? (img.getAttribute("src") || img.getAttribute("data-src") || "") : "";
      const cover = absUrl(rawCover);
      const makerEl = a.querySelector("span[title]");
      const maker = makerEl ? String(makerEl.getAttribute("title") || Aurora.html.text(makerEl) || "").trim() : "";
      items.push({
        id: id,
        title: title,
        author: maker,
        cover: cover,
        tags: maker ? ["Galgame", maker] : ["Galgame"],
        url: BASE + "/galgame/" + id,
        mediaKind: "game",
      });
    }
    return items;
  }

  const def = {
    key: "kungal_res",
    name: "鲲 Galgame 资源",
    version: "1.2.0",
    minAppVersion: "2.20.0",
    type: "game",
    category: "game",
    color: "#EC4899",
    description: "Galgame 资料索引、汉化补丁与社区资源链接",
    homepage: BASE,
    domains: ["www.kungal.com", "kungal.com", IMG_CDN],
    network: { mode: "auto", vpnHint: true },
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "最新资源" }],
    async feed(_key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const html = await this.http.text(BASE + "/galgame", { params: { page: page } });
      const items = parseGalgameCards(html);
      return {
        items: items,
        page: page,
        hasNext: items.length >= 20,
      };
    },
    async detail(id) {
      const cleanId = String(id).trim();
      const url = BASE + "/galgame/" + encodeURIComponent(cleanId);
      let title = "Galgame #" + cleanId;
      let cover = "";
      let description = "";
      try {
        const html = await this.http.text(url);
        const doc = Aurora.html.parse(html);
        const h1 = doc.querySelector("h1");
        if (h1) {
          const parsedTitle = String(Aurora.html.text(h1) || "").replace(/\s+/g, " ").trim();
          if (parsedTitle) title = parsedTitle;
        }
        const imgs = doc.querySelectorAll("img");
        for (let i = 0; i < imgs.length; i++) {
          const src = absUrl(imgs[i].getAttribute("src") || imgs[i].getAttribute("data-src") || "");
          if (src.includes(IMG_CDN)) { cover = src; break; }
          if (!cover && src && !src.includes("kungalgame.webp") && !src.includes("avatar")) cover = src;
        }
        const metaDesc = doc.querySelector("meta[name='description'], meta[property='og:description']");
        if (metaDesc) description = String(metaDesc.getAttribute("content") || "").trim();
      } catch (_) {
        // 保留基础元信息兜底
      }
      return {
        id: cleanId,
        title: title,
        cover: cover,
        description: description,
        url: url,
        tags: ["Galgame", "资源"],
        chapters: null,
        mediaKind: "game",
      };
    },
    async gameResources(id) {
      const res = await this.http.get(BASE + "/api/galgame/" + encodeURIComponent(id) + "/resource");
      if (res.status === 401 || res.status === 403 || res.status === 404) {
        throw Aurora.error("AUTH_REQUIRED", "请先点击「去验证/登录」登录 KunGal 账号获取资源链接", { status: res.status, url: res.url });
      }
      if (!res.ok) throw Aurora.error("HTTP", "站点返回 HTTP " + res.status, { status: res.status, url: res.url });
      const data = res.json();
      if (data && data.code === 205) {
        throw Aurora.error("AUTH_REQUIRED", "请先点击「去验证/登录」登录 KunGal 账号");
      }
      const rows = Array.isArray(data) ? data : (Array.isArray(data && data.resources) ? data.resources : []);
      return rows.map(function (r) {
        return { label: String(r.type || r.note || "资源"), url: Array.isArray(r.link) ? (r.link[0] || "") : String(r.link || ""), password: String(r.password || ""), platform: String(r.platform || "") };
      }).filter(function (x) { return /^https:\/\//.test(x.url); });
    },
  };
  Aurora.register(def);
})();
