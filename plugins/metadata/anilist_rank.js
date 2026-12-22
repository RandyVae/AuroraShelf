/* Clean-room AuroraCore metadata plugin: anilist_rank */
(function () {
  const API = "https://graphql.anilist.co";
  async function gql(http, query, variables) {
    return http.json(API, { method: "POST", headers: { "Content-Type": "application/json" }, json: { query: query, variables: variables } });
  }
  const QUERY = "query($page:Int,$sort:[MediaSort],$search:String){Page(page:$page,perPage:20){media(type:ANIME,sort:$sort,search:$search){id title{native romaji english} averageScore coverImage{large} siteUrl genres}}}";
  function mapMedia(m) {
    return {
      id: String(m.id),
      title: (m.title && (m.title.native || m.title.english || m.title.romaji)) || String(m.id),
      rating: m.averageScore ? (m.averageScore / 10).toFixed(1) : "",
      cover: (m.coverImage && m.coverImage.large) || "",
      tags: Array.isArray(m.genres) ? m.genres : [],
      url: m.siteUrl || "",
    };
  }
  Aurora.register({
    key: "metadata-anilist",
    name: "AniList 榜单",
    version: "1.0.0",
    minAppVersion: "2.20.0",
    type: "video",
    category: "anime",
    metadataOnly: true,
    color: "#02A9FF",
    description: "AniList 公开 GraphQL 动画排行榜与评分元数据",
    homepage: "https://anilist.co",
    domains: ["graphql.anilist.co", "anilist.co", "s4.anilist.co"],
    network: { mode: "native" },
    rankings: [
      { key: "trending", label: "趋势榜", category: "anime", section: "market", metric: "热度" },
      { key: "score", label: "高分榜", category: "anime", section: "market", metric: "评分" },
    ],
    async ranking(key, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const sort = key === "score" ? ["SCORE_DESC"] : ["TRENDING_DESC"];
      const res = await gql(this.http, QUERY, { page: page, sort: sort });
      const rows = (res && res.data && res.data.Page && res.data.Page.media) || [];
      return { items: rows.map(mapMedia), page: page, hasNext: rows.length >= 20 };
    },
    async metadataSearch(query, opts) {
      const page = Math.max(1, Number((opts && opts.page) || 1));
      const res = await gql(this.http, QUERY, { page: page, sort: ["POPULARITY_DESC"], search: query });
      const rows = (res && res.data && res.data.Page && res.data.Page.media) || [];
      return { items: rows.map(mapMedia), page: page, hasNext: rows.length >= 20 };
    },
  });
})();
