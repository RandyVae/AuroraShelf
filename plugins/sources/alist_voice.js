/* Clean-room AuroraCore plugin: alist_voice (voice/asmr, user-configured HTTPS Alist server) */
(function () {
  const def = {
    key: "alist_voice",
    name: "Alist 私有音声",
    version: "1.1.0",
    minAppVersion: "2.20.0",
    type: "voice",
    category: "asmr",
    color: "#0EA5E9",
    description: "连接自建 HTTPS Alist 音声库（支持目录树与字幕配对）",
    homepage: "https://alist.nn.ci",
    domains: ["alist.nn.ci"],
    network: { mode: "native" },
    settings: [
      { key: "serverUrl", label: "Alist HTTPS 地址", type: "text", default: "" },
      { key: "rootPath", label: "起始目录", type: "text", default: "/" },
    ],
    defaultFeed: "root",
    feeds: [{ key: "root", label: "根目录" }],
    async feed(_key, opts) {
      const server = String((this.config && this.config.serverUrl) || "").trim().replace(/\/+$/, "");
      if (!/^https:\/\//.test(server)) {
        throw Aurora.error("CONFIG", "请先在「站点设置」填写您的 Alist HTTPS 服务器地址");
      }
      const rootPath = String((this.config && this.config.rootPath) || "/");
      const data = await this.http.json(server + "/api/fs/list", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        json: { path: rootPath, page: Math.max(1, Number((opts && opts.page) || 1)), per_page: 50 },
      });
      const rows = (data && data.data && Array.isArray(data.data.content)) ? data.data.content : [];
      return {
        items: rows.map(function (r) {
          const full = rootPath.replace(/\/+$/, "") + "/" + r.name;
          return { id: full, title: String(r.name), mediaKind: "voice", tags: r.is_dir ? ["目录"] : ["音频"] };
        }),
        page: 1,
        hasNext: false,
      };
    },
    async detail(id) {
      return { id: String(id), title: String(id).split("/").pop() || String(id), cover: "", tags: ["Alist"], chapters: [{ id: String(id), title: String(id) }], mediaKind: "voice" };
    },
  };
  Aurora.register(def);
})();
