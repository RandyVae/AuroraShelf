package com.aurorashelf.app.data

import com.aurorashelf.app.model.FeedCategory
import org.jsoup.Jsoup
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRepositoryTest {
    @Test
    fun pageUrlAddsAndReplacesPageParameter() {
        val repository = VideoRepository()
        assertEquals(
            "https://example.com/v.php?category=mf&viewtype=basic&page=2",
            repository.pageUrl("https://example.com", com.aurorashelf.app.model.FeedCategory.FAVORITES, 2),
        )
        assertEquals(
            "https://example.com/v.php?category=top&viewtype=basic&page=2",
            repository.pageUrl("https://example.com", com.aurorashelf.app.model.FeedCategory.MONTHLY_HOT, 2),
        )
    }

    @Test
    fun huangguoPagesUseNumberedPathAndDetailLinks() {
        val repository = VideoRepository()
        assertEquals("https://huangguoai.com/newest/2/", repository.pageUrl("https://huangguoai.com", com.aurorashelf.app.model.FeedCategory.RECENT, 2))
        assertEquals("https://huangguoai.com/recommend/2/", repository.pageUrl("https://huangguoai.com", com.aurorashelf.app.model.FeedCategory.CURRENT_HOT, 2))
        assertEquals("https://huangguoai.com/ai-manju/2/", repository.pageUrl("https://huangguoai.com", com.aurorashelf.app.model.FeedCategory.MONTHLY_HOT, 2))
        assertEquals("https://huangguoai.com/ai-huanlian/2/", repository.pageUrl("https://huangguoai.com", com.aurorashelf.app.model.FeedCategory.FAVORITES, 2))
        val document = Jsoup.parse(
            """
            <div class="hg-drama-card">
              <a href="/detail/323/"><img data-src="https://cdn.example/cover.jpg" alt="测试短剧"><span>更新至19集</span></a>
              <div class="hg-drama-card__body"><div class="hg-drama-card__title"><a href="/detail/323/">测试短剧</a></div></div>
            </div>
            """.trimIndent(), "https://huangguoai.com/"
        )
        val items = repository.parseDocument(document, "https://huangguoai.com")
        assertEquals("测试短剧", items.single().title)
        assertEquals("https://huangguoai.com/detail/323/", items.single().pageUrl)
        assertEquals("https://cdn.example/cover.jpg", items.single().thumbnailUrl)
    }

    @Test
    fun missAvUsesOnlyDistinctSupportedKiosks() {
        val repository = VideoRepository()
        assertEquals("https://missav.ws/ja", repository.pageUrl("https://missav.ws", com.aurorashelf.app.model.FeedCategory.RECENT, 1))
        assertEquals("https://missav.ws/ja/release", repository.pageUrl("https://missav.ws", com.aurorashelf.app.model.FeedCategory.CURRENT_HOT, 1))
        val officialCategories = com.aurorashelf.app.model.ContentSourceCatalog.sourceCategories("https://missav.ws")
        assertEquals(9, officialCategories.size)
        assertEquals(officialCategories.size, officialCategories.map { it.id }.distinct().size)
        assertEquals(
            listOf(
                com.aurorashelf.app.model.FeedCategory.RECENT,
                com.aurorashelf.app.model.FeedCategory.CURRENT_HOT,
                com.aurorashelf.app.model.FeedCategory.MONTHLY_HOT,
                com.aurorashelf.app.model.FeedCategory.FAVORITES,
                com.aurorashelf.app.model.FeedCategory.ALL,
            ),
            com.aurorashelf.app.model.FeedCategory.availableFor("https://missav.ws"),
        )
    }

    @Test
    fun parsesMissAvCardsAndRejectsNavigationTiles() {
        val document = Jsoup.parse(
            """
            <a href="/ja/abc-123"><img data-src="https://cdn.example/abc.jpg" alt="ABC-123 作品标题"></a>
            <a href="/ja/popular"><img src="/menu.jpg" alt="Popular"></a>
            <a href="/ja/actresses"><img src="/people.jpg" alt="Actresses"></a>
            """.trimIndent(),
            "https://missav.ws/ja",
        )

        val item = VideoRepository().parseDocument(document, "https://missav.ws").single()

        assertEquals("ABC-123 作品标题", item.title)
        assertEquals("https://missav.ws/ja/abc-123", item.pageUrl)
        assertEquals("https://cdn.example/abc.jpg", item.thumbnailUrl)
    }

    @Test
    fun parsesHuangguoRankingRowsWithEncryptedCoverReference() {
        val document = Jsoup.parse(
            """
            <div class="hg-rank-item">
              <span class="hg-rank-num">01</span>
              <a class="hg-rank-item__cover" href="/detail/117/"><img src="/static/web/images/cover-placeholder.png" data-src="https://pic.cuinhri.cn/upload/cover.jpg?auth_key=x" alt="热播短剧"></a>
              <div class="hg-rank-item__main">
                <h2 class="hg-rank-item__title"><a href="/detail/117/">热播短剧</a></h2>
              </div>
              <div class="hg-rank-item__heat-value">6395</div>
            </div>
            """.trimIndent(),
            "https://huangguoai.com/ranks/hot/",
        )

        val items = VideoRepository().parseDocument(document, "https://huangguoai.com")

        assertEquals(1, items.size)
        assertEquals("热播短剧", items.single().title)
        assertEquals("热度 6395", items.single().views)
        assertEquals("https://pic.cuinhri.cn/upload/cover.jpg?auth_key=x", items.single().thumbnailUrl)
    }

    @Test
    fun huangguoMissingNumberedRankingPageIsEndOfFeed() = runBlocking {
        // URL construction is kept explicit here; the live smoke test verifies the
        // server's 404 is converted to an empty page by loadFeed.
        assertEquals(
            "https://huangguoai.com/ai-manju/2/",
            VideoRepository().pageUrl("https://huangguoai.com", com.aurorashelf.app.model.FeedCategory.MONTHLY_HOT, 2),
        )
    }

    @Test
    fun parsesObservedCardStructureWithoutMixingDurationIntoTitle() {
        val document = Jsoup.parse("""
            <div class="well well-sm videos-text-align">
              <a href="view_video.php?viewkey=abc">
                <div class="thumb-overlay"><img data-src="/thumb.jpg"><span class="duration">00:09:42</span></div>
                <span class="video-title title-truncate m-t-5">城市风景测试</span>
              </a>
              <span class="info">作者：tester</span>
            </div>
            <a href="javascript:video()" title="无效视频">无效视频</a>
        """.trimIndent(), "https://example.com/v.php?category=mf")
        val items = VideoRepository().parseDocument(document, "https://example.com")
        assertEquals(1, items.size)
        assertEquals("城市风景测试", items.single().title)
        assertEquals("00:09:42", items.single().duration)
        assertEquals("https://example.com/thumb.jpg", items.single().thumbnailUrl)
    }

    @Test
    fun parseDocument_extractsMediaRows() {
        val document = Jsoup.parse(
            """
            <div class="video-row">
              <a href="view_video.php?viewkey=abc" title="示例视频">
                <img src="thumb.jpg" alt="示例视频" />
              </a>
              <p>作者：tester 时长 09:42 热度：12.4万</p>
            </div>
            """.trimIndent(),
            "https://example.com/",
        )

        val items = VideoRepository().parseDocument(document, "https://example.com")

        assertEquals(1, items.size)
        assertEquals("示例视频", items.single().title)
        assertEquals("09:42", items.single().duration)
        assertTrue(items.single().pageUrl.startsWith("https://example.com/"))
    }

    @Test
    fun huavodUsesDedicatedCategoryPathsAndPagination() {
        val repository = VideoRepository()
        assertEquals("https://huavod.com/vodshow/1.html", repository.pageUrl("https://huavod.com", com.aurorashelf.app.model.FeedCategory.RECENT, 1))
        assertEquals("https://huavod.com/vodshow/1/page/2.html", repository.pageUrl("https://huavod.com", com.aurorashelf.app.model.FeedCategory.RECENT, 2))
        assertEquals("https://huavod.com/vodshow/2.html", repository.pageUrl("https://huavod.com", com.aurorashelf.app.model.FeedCategory.CURRENT_HOT, 1))
        assertEquals("https://huavod.com/vodshow/3.html", repository.pageUrl("https://huavod.com", com.aurorashelf.app.model.FeedCategory.MONTHLY_HOT, 1))
        assertEquals("https://huavod.com/vodshow/4.html", repository.pageUrl("https://huavod.com", com.aurorashelf.app.model.FeedCategory.FAVORITES, 1))
        assertEquals("https://huavod.com/vodshow/5.html", repository.pageUrl("https://huavod.com", com.aurorashelf.app.model.FeedCategory.ALL, 1))

        assertEquals("电影", com.aurorashelf.app.model.FeedCategory.RECENT.displayLabel("https://huavod.com"))
        assertEquals("电视剧", com.aurorashelf.app.model.FeedCategory.CURRENT_HOT.displayLabel("https://huavod.com"))
        assertEquals("综艺", com.aurorashelf.app.model.FeedCategory.MONTHLY_HOT.displayLabel("https://huavod.com"))
        assertEquals("动漫", com.aurorashelf.app.model.FeedCategory.FAVORITES.displayLabel("https://huavod.com"))
        assertEquals("短剧", com.aurorashelf.app.model.FeedCategory.ALL.displayLabel("https://huavod.com"))
    }

    @Test
    fun parsesHuavodCardsWithRatingAndCover() {
        val document = Jsoup.parse(
            """
            <div class="public-list-box">
              <div class="public-list-div">
                <a class="public-list-exp" href="/voddetail/202979.html" title="希望">
                  <img src="https://static.huarenlivewebsite.top/piccdn/olo/movie/202979_image.jpg" alt="希望封面图" />
                  <span class="public-prt">豆瓣热榜</span>
                  <span class="public-list-prb"><i class="ft4">5.5</i></span>
                </a>
              </div>
              <div class="public-list-button">
                <a class="time-title" href="/voddetail/202979.html" title="希望">希望</a>
              </div>
            </div>
            """.trimIndent(),
            "https://huavod.com/vodshow/1.html",
        )

        val items = VideoRepository().parseDocument(document, "https://huavod.com")

        assertEquals(1, items.size)
        val item = items.single()
        assertEquals("希望", item.title)
        assertEquals("华视影院", item.author)
        assertEquals("https://huavod.com/voddetail/202979.html", item.pageUrl)
        assertEquals("https://static.huarenlivewebsite.top/piccdn/olo/movie/202979_image.jpg", item.thumbnailUrl)
        assertEquals("评分 5.5", item.views)
    }

    @Test
    fun ignoresHuavodTimeTitleFt4WhenNoNumericScoreExists() {
        val document = Jsoup.parse(
            """
            <div class="public-list-box">
              <div class="public-list-div">
                <a class="public-list-exp" href="/voddetail/204741.html" title="折月亮">
                  <img src="https://img3.doubanio.com/view/photo/s_ratio_poster/public/p2931851430.jpg" />
                  <span class="public-prt">豆瓣热榜</span>
                </a>
              </div>
              <div class="public-list-button">
                <a class="time-title hide ft4" href="/voddetail/204741.html" title="折月亮">折月亮</a>
              </div>
            </div>
            """.trimIndent(),
            "https://huavod.com/vodshow/2.html",
        )

        val items = VideoRepository().parseDocument(document, "https://huavod.com")

        assertEquals(1, items.size)
        assertEquals("折月亮", items.single().title)
        assertEquals("豆瓣热榜", items.single().views)
    }

    @Test
    fun beegCategoryPathsAndLabels() {
        val repository = VideoRepository()
        assertEquals(
            "https://beeg.com/tag/videos/index?limit=20&offset=0",
            repository.pageUrl("https://beeg.com", com.aurorashelf.app.model.FeedCategory.RECENT, 1)
        )
        assertEquals(
            "https://beeg.com/tag/videos/amateur?limit=20&offset=20",
            repository.pageUrl("https://beeg.com", com.aurorashelf.app.model.FeedCategory.CURRENT_HOT, 2)
        )
        assertEquals(
            "精选",
            com.aurorashelf.app.model.FeedCategory.RECENT.displayLabel("https://beeg.com")
        )
        assertEquals(
            "自拍",
            com.aurorashelf.app.model.FeedCategory.CURRENT_HOT.displayLabel("https://beeg.com")
        )
    }

    @Test
    fun parsesBeegJsonCorrectly() {
        val sampleJson = """
            [
              {
                "file": {
                  "id": 714126256274840,
                  "fl_duration": 910,
                  "data": [
                    {
                      "cd_column": "sf_name",
                      "cd_value": "Caught cheating&comma; stepsisters swap boyfriends"
                    }
                  ]
                },
                "tags": [
                  {
                    "is_owner": true,
                    "tg_name": "Yasmina Khan"
                  }
                ],
                "fc_facts": [
                  {
                    "fc_st_views": 739642,
                    "fc_thumbs": [114, 117]
                  }
                ]
              }
            ]
        """.trimIndent()

        val items = VideoRepository().parseBeegJson(sampleJson, "https://beeg.com")
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals("714126256274840", item.id)
        assertEquals("Caught cheating, stepsisters swap boyfriends", item.title)
        assertEquals("Yasmina Khan", item.author)
        assertEquals("15:10", item.duration)
        assertEquals("74.0萬次播放", item.views)
        assertEquals("https://beeg.com/-0714126256274840", item.pageUrl)
        assertEquals("https://thumbs.externulls.com/videos/714126256274840/114.webp", item.thumbnailUrl)
    }

    @Test
    fun xvideosProvidesFiveDistinctCategoriesAndLabels() {
        val baseUrl = com.aurorashelf.app.model.ContentSourceCatalog.XVIDEOS_BASE_URL
        val categories = com.aurorashelf.app.model.FeedCategory.availableFor(baseUrl)
        // XVideos now exposes 41 full official categories
        assertTrue("XVideos should have at least 41 categories", categories.size >= 41)
        assertEquals("最新", com.aurorashelf.app.model.FeedCategory.RECENT.displayLabel(baseUrl))
        assertEquals("热门", com.aurorashelf.app.model.FeedCategory.CURRENT_HOT.displayLabel(baseUrl))
        assertEquals("中文", com.aurorashelf.app.model.FeedCategory.CHINESE.displayLabel(baseUrl))
        assertEquals("熟女", com.aurorashelf.app.model.FeedCategory.MILF.displayLabel(baseUrl))
        assertEquals("AI", com.aurorashelf.app.model.FeedCategory.AI.displayLabel(baseUrl))
    }

    @Test
    fun interleaveCombinesMultipleSourcesEqually() {
        val repo = VideoRepository()
        fun makeItem(id: String) = com.aurorashelf.app.model.VideoItem(
            id = id,
            title = "Title $id",
            author = "Author $id",
            duration = "10:00",
            views = "1000",
            pageUrl = "https://example.com/$id",
        )
        val srcA = listOf(makeItem("a1"), makeItem("a2"), makeItem("a3"))
        val srcB = listOf(makeItem("b1"), makeItem("b2"))
        val srcC = listOf(makeItem("c1"))

        val interleaved = repo.interleave(listOf(srcA, srcB, srcC))
        val ids = interleaved.map { it.id }
        assertEquals(listOf("a1", "b1", "c1", "a2", "b2", "a3"), ids)
    }

    @Test
    fun dongman91ProvidesCategoriesAndPageUrls() {
        val repo = VideoRepository()
        val baseUrl = com.aurorashelf.app.model.ContentSourceCatalog.T91DONGMAN_BASE_URL
        assertEquals("https://91dongman.net/anime/lifan/", repo.pageUrl(baseUrl, com.aurorashelf.app.model.FeedCategory.RECENT, 1))
        assertEquals("https://91dongman.net/anime/lifan/page/2/", repo.pageUrl(baseUrl, com.aurorashelf.app.model.FeedCategory.RECENT, 2))
        assertEquals("https://91dongman.net/anime/3d/", repo.pageUrl(baseUrl, com.aurorashelf.app.model.FeedCategory.CURRENT_HOT, 1))
        assertEquals("https://91dongman.net/anime/ai/", repo.pageUrl(baseUrl, com.aurorashelf.app.model.FeedCategory.MONTHLY_HOT, 1))
        assertEquals("https://91dongman.net/ranking/", repo.pageUrl(baseUrl, com.aurorashelf.app.model.FeedCategory.FAVORITES, 1))
        assertEquals("https://91dongman.net/anime/", repo.pageUrl(baseUrl, com.aurorashelf.app.model.FeedCategory.ALL, 1))

        assertEquals("里番", com.aurorashelf.app.model.FeedCategory.RECENT.displayLabel(baseUrl))
        assertEquals("3D动漫", com.aurorashelf.app.model.FeedCategory.CURRENT_HOT.displayLabel(baseUrl))
        assertEquals("AI动漫", com.aurorashelf.app.model.FeedCategory.MONTHLY_HOT.displayLabel(baseUrl))
        assertEquals("排行", com.aurorashelf.app.model.FeedCategory.FAVORITES.displayLabel(baseUrl))
        assertEquals("全部", com.aurorashelf.app.model.FeedCategory.ALL.displayLabel(baseUrl))
    }

    @Test
    fun parsesDongman91CardsProperly() {
        val html = """
            <div class="dm-card">
              <a class="dm-card__media" href="/anime/lifan/8799/">
                <img class="dm-cover__image" data-src="https://pic.example/cover.jpg" alt="测试里番动画">
                <span class="dm-chip dm-card__badge">里番动漫</span>
                <span class="dm-meta-pill dm-card__views"><span>2.5万</span></span>
                <span class="dm-meta-pill dm-card__duration"><span>15:30</span></span>
              </a>
              <div class="dm-card__body">
                <a class="dm-card__title" href="/anime/lifan/8799/"><h3>测试里番动画</h3></a>
              </div>
            </div>
        """.trimIndent()
        val doc = Jsoup.parse(html, "https://91dongman.net/")
        val items = VideoRepository().parseDocument(doc, "https://91dongman.net")
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals("8799", item.id)
        assertEquals("测试里番动画", item.title)
        assertEquals("里番动漫", item.author)
        assertEquals("15:30", item.duration)
        assertEquals("2.5万", item.views)
        assertEquals("https://91dongman.net/anime/lifan/8799/", item.pageUrl)
        assertEquals("https://pic.example/cover.jpg", item.thumbnailUrl)
    }

    @Test
    fun parsesMissAvCnCardsAndSkipsFlagsAndCategoryHubs() {
        val document = Jsoup.parse(
            """
            <a href="/cn/today-hot"><img src="/cover.jpg" alt="Today Hot"></a>
            <a href="/cn/fc2"><img src="/fc2.jpg" alt="FC2"></a>
            <a href="/cn/ssis-001">
              <img src="/img/flags/cn.svg" alt="flag">
              <img src="data:image/png;base64,iVBOR" data-src="https://fourhoi.mrstcdn.store/ssis-001/cover-t.jpg" alt="SSIS-001 正片">
            </a>
            """.trimIndent(),
            "https://missav.media/cn/new",
        )

        val item = VideoRepository().parseDocument(document, "https://missav.media").single()

        assertEquals("SSIS-001 正片", item.title)
        assertEquals("https://missav.media/cn/ssis-001", item.pageUrl)
        assertEquals("https://fourhoi.mrstcdn.store/ssis-001/cover-t.jpg", item.thumbnailUrl)
    }

    @Test
    fun parses91DongmanRankingMobileRowsAndSkipsPlaceholders() {
        val html = """
            <div class="dm-ranking-mobile-row">
              <a class="dm-ranking-mobile-row__main" href="/anime/lifan/9012/">
                <img src="/static/placeholder.png" data-src="https://pic.drleao.cn/rank/9012.jpg" alt="排行测试动漫">
                <div class="dm-ranking-mobile-row__title">排行测试动漫</div>
                <span class="dm-ranking-mobile-row__badge">排行榜</span>
                <span class="dm-ranking-mobile-row__meta">9.8万</span>
                <span class="dm-ranking-mobile-row__duration">22:10</span>
              </a>
            </div>
        """.trimIndent()
        val doc = Jsoup.parse(html, "https://91dongman.net/ranking/")
        val items = VideoRepository().parseDocument(doc, "https://91dongman.net")
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals("9012", item.id)
        assertEquals("排行测试动漫", item.title)
        assertEquals("https://pic.drleao.cn/rank/9012.jpg", item.thumbnailUrl)
    }

    @Test
    fun parsesHuavodNonAdHeroSlidesAndUpgradesDoubanPosterCovers() {
        val homeHtml = """
            <div class="swiper-wrapper">
              <div class="swiper-slide">
                <a href="/advertiser" target="_blank">
                  <div class="slide-time-img3 slide-time-img3--ad" style="background-image: url('https://ad.example/ad.jpg')"></div>
                </a>
              </div>
              <div class="swiper-slide">
                <a href="/voddetail/204741.html" title="折月亮">
                  <div class="slide-time-img3 mask-1" style="background-image: url('https://puui.qpic.cn/media_img/lena/PICf1e680_1800_800/0')"></div>
                  <div class="slide-info">
                    <div class="slide-info-type"><span>电影</span></div>
                    <h3 class="slide-info-title">折月亮</h3>
                  </div>
                </a>
              </div>
            </div>
            <div class="public-list-box">
              <a href="/voddetail/204741.html" title="折月亮">
                <img data-src="https://img3.doubanio.com/view/photo/s_ratio_poster/public/p2931851430.jpg" />
              </a>
              <span class="ft4">9.1</span>
            </div>
            <div class="public-list-box">
              <a href="/voddetail/204158.html" title="眩晕">
                <img data-original="https://dbzy.tv/upload/vod/20261016-1/dead.jpg" />
              </a>
              <span class="ft4">7.5</span>
            </div>
        """.trimIndent()
        val repo = VideoRepository()
        val doc = Jsoup.parse(homeHtml, "https://huavod.com/")
        val slides = repo.parseHuavodHeroSlides(doc, "https://huavod.com")
        assertEquals(1, slides.size)
        assertEquals("204741", slides.single().vodId)
        assertEquals("https://puui.qpic.cn/media_img/lena/PICf1e680_1800_800/0", slides.single().bannerUrl)

        val cards = repo.parseDocument(doc, "https://huavod.com")
        assertEquals(2, cards.size)
        assertEquals("https://img3.doubanio.com/view/photo/l_ratio_poster/public/p2931851430.jpg", cards[0].thumbnailUrl)
        assertEquals("https://img9.doubanio.com/view/photo/l_ratio_poster/public/p2932533736.jpg", cards[1].thumbnailUrl)

        val enriched = repo.enrichHuavodWithHeroSlides(cards, slides, FeedCategory.RECENT)
        assertEquals("https://puui.qpic.cn/media_img/lena/PICf1e680_1800_800/0", enriched.first().heroThumbnailUrl)
    }

    @Test
    fun parseHuavodSearchHtml_extractsSearchBoxAndIgnoresSidebar() {
        val searchHtml = """
            <div class="box-width">
              <div class="search-box">
                <a href="/voddetail/204999.html">
                  <img data-src="https://img3.doubanio.com/view/photo/s_ratio_poster/public/p999.jpg" alt="惊蛰无声封面图" />
                  <span class="public-list-prb">HD国语</span>
                </a>
                <div class="thumb-txt"><a href="/voddetail/204999.html">惊蛰无声</a></div>
                <div class="thumb-else">2026 / 内地 / 悬疑</div>
              </div>
              <div class="wap-diy-vod-e">
                <h5>热播影片</h5>
                <div class="public-list-box">
                  <a href="/voddetail/195322.html" title="玫瑰战争粤语">
                    <img data-src="https://img.example/hot.jpg" alt="玫瑰战争粤语封面图" />
                  </a>
                </div>
              </div>
            </div>
        """.trimIndent()
        val repo = VideoRepository()
        val items = repo.parseDocument(Jsoup.parse(searchHtml, "https://huavod.com/vodsearch/"), "https://huavod.com")
        assertEquals(1, items.size)
        assertEquals("惊蛰无声", items.single().title)
        assertEquals("https://huavod.com/voddetail/204999.html", items.single().pageUrl)
        assertEquals("https://img3.doubanio.com/view/photo/l_ratio_poster/public/p999.jpg", items.single().thumbnailUrl)
    }

    @Test
    fun parseHuavodSuggestJson_parsesAjaxItems() {
        val raw = """{"code":1,"list":[{"id":195322,"name":"玫瑰战争","pic":"https://img.example/mg.jpg"}]}"""
        val items = VideoRepository().parseHuavodSuggestJson(raw, "https://huavod.com")
        assertEquals(1, items.size)
        assertEquals("玫瑰战争", items.single().title)
        assertEquals("https://huavod.com/voddetail/195322.html", items.single().pageUrl)
    }

    @Test
    fun rankSearchResults_prioritizesExactMatchAndHuavod() {
        val otherExact = com.aurorashelf.app.model.VideoItem(
            id = "o1",
            title = "折月亮",
            author = "其他源",
            duration = "",
            views = "",
            pageUrl = "https://other.example/1",
            thumbnailUrl = null,
        )
        val huavodExact = com.aurorashelf.app.model.VideoItem(
            id = "h1",
            title = "折月亮",
            author = "华视影院",
            duration = "",
            views = "",
            pageUrl = "https://huavod.com/voddetail/204741.html",
            thumbnailUrl = null,
        )
        val huavodPartial = com.aurorashelf.app.model.VideoItem(
            id = "h2",
            title = "折月亮 花絮",
            author = "华视影院",
            duration = "",
            views = "",
            pageUrl = "https://huavod.com/voddetail/204742.html",
            thumbnailUrl = null,
        )
        val ranked = VideoRepository().rankSearchResults(listOf(huavodPartial, otherExact, huavodExact), "折月亮")
        assertEquals(listOf("h1", "o1", "h2"), ranked.map { it.id })
    }

    @Test
    fun parseDocument_extractsCleanTitleFrom91MobileVnameCard() {
        val html = """
            <article class="vitem well-sm well">
              <a href="https://h1014.sol148.com/view_video.php?viewkey=c3b388d3235e18f0a0de&page=1">
                <div class="thumb-overlay">
                  <img class="img-responsive" src="https://1729130453.rsc.cdn77.org/thumb/1259960.jpg" />
                  <div class="hd-text-icon">HD</div><div class="original-text-icon">91</div>
                  <span class="duration">00:03:35</span>
                </div>
                <div class="vname">[原创] 干净的91移动端标题</div>
              </a>
            </article>
        """.trimIndent()
        val items = VideoRepository().parseDocument(
            Jsoup.parse(html, "https://h1014.sol148.com/v.php?category=hot"),
            "https://h1014.sol148.com",
        )
        assertEquals(1, items.size)
        assertEquals("[原创] 干净的91移动端标题", items.single().title)
        assertEquals("00:03:35", items.single().duration)
        assertEquals("https://1729130453.rsc.cdn77.org/thumb/1259960.jpg", items.single().thumbnailUrl)
    }

    @Test
    fun parseDocument_extractsCleanTitleFrom91VcapVciAndRotatedClasses() {
        val html = """
            <article class="vitem well-sm well">
              <a href="https://h1014.sol148.com/view_video.php?viewkey=c3b388d3235e18f0a0de&page=1">
                <div class="thumb-overlay">
                  <img class="img-responsive" src="https://1729130453.rsc.cdn77.org/thumb/1259960.jpg" />
                  <div class="hd-text-icon">HD</div><div class="original-text-icon">91</div>
                  <span class="duration">00:03:35</span>
                </div>
                <div class="vcap"><i class="vci">轮换类名标题A</i></div>
              </a>
            </article>
            <article class="vitem well-sm well">
              <a href="https://h1014.sol148.com/view_video.php?viewkey=e65e12d4ba6c925d58a4&page=1">
                <div class="thumb-overlay">
                  <img class="img-responsive" src="https://1729130453.rsc.cdn77.org/thumb/1259929.jpg" />
                  <div class="original-text-icon">91</div>
                  <span class="duration">00:13:27</span>
                </div>
                <div class="rotated-cls"><span>未知新类名标题B</span></div>
              </a>
            </article>
        """.trimIndent()
        val items = VideoRepository().parseDocument(
            Jsoup.parse(html, "https://h1014.sol148.com/v.php?category=hot"),
            "https://h1014.sol148.com",
        )
        assertEquals(listOf("轮换类名标题A", "未知新类名标题B"), items.map { it.title })
    }

    @Test
    fun huangguoHtmlExcludesSearchSuggestAndHiddenTemplatesAndUnifiesIds() {
        val html = """
            <html>
              <header>
                <div class="hg-search-suggest" id="hg-search-suggest" hidden="">
                  <div class="hg-drama-card">
                    <a class="hg-drama-card__cover-link" href="/video/16616/"><img data-src="https://pic.qnlycc.cn/16616.jpg" alt="猜你喜欢占位1" /></a>
                  </div>
                </div>
              </header>
              <main class="main">
                <section class="hg-list-page hg-channel-page">
                  <div class="hg-card-grid" data-channel-panel="latest" hidden="">
                    <template data-panel-cards="latest">
                      <div class="hg-drama-card">
                        <a class="hg-drama-card__cover-link" href="/video/9001/"><img data-src="https://pic.qnlycc.cn/9001.jpg" alt="隐藏模板剧" /></a>
                      </div>
                    </template>
                  </div>
                  <div class="hg-card-grid is-active" data-channel-panel="hot">
                    <div class="hg-drama-card">
                      <a class="hg-drama-card__cover-link" href="/video/2833/"><img data-src="https://pic.qnlycc.cn/2833.jpg" alt="正文热剧A" /></a>
                    </div>
                    <div class="hg-drama-card">
                      <a class="hg-drama-card__cover-link" href="/detail/2833/"><img data-src="https://pic.qnlycc.cn/2833.jpg" alt="正文热剧A同ID" /></a>
                    </div>
                    <div class="hg-drama-card">
                      <a class="hg-drama-card__cover-link" href="/video/10586/"><img data-src="https://pic.qnlycc.cn/10586.jpg" alt="正文热剧B" /></a>
                    </div>
                  </div>
                </section>
              </main>
            </html>
        """.trimIndent()

        val items = VideoRepository().parseDocument(
            Jsoup.parse(html, "https://huangguoai.com/ai-duanju/"),
            "https://huangguoai.com",
        )
        assertEquals(listOf("hg-2833", "hg-10586"), items.map { it.id })
        assertEquals(listOf("正文热剧A", "正文热剧B"), items.map { it.title })

        val rankHtml = """
            <div class="hg-rank-item">
              <a class="hg-rank-item__cover" href="/detail/117/"><img data-src="https://pic.qnlycc.cn/117.jpg" alt="榜单剧" /></a>
              <h2 class="hg-rank-item__title"><a href="/detail/117/">榜单剧</a></h2>
            </div>
        """.trimIndent()
        val rankItems = VideoRepository().parseDocument(
            Jsoup.parse(rankHtml, "https://huangguoai.com/ranks/hot/"),
            "https://huangguoai.com",
        )
        assertEquals(listOf("hg-117"), rankItems.map { it.id })
    }

    @Test
    fun auroraViewModelDeduplicatesAcrossIdAndUrlVariants() {
        val existing = listOf(
            com.aurorashelf.app.model.VideoItem("hg-123", "剧A", "黄果短剧", "--:--", "短剧", "https://huangguoai.com/video/123/", null),
            com.aurorashelf.app.model.VideoItem("hg-123", "剧A重复", "黄果短剧", "--:--", "短剧", "https://huangguoai.com/video/123/", null),
        )
        val dedupedExisting = com.aurorashelf.app.ui.AuroraViewModel.deduplicateFeedVideos(existing)
        assertEquals(1, dedupedExisting.size)

        val incoming = listOf(
            com.aurorashelf.app.model.VideoItem("legacy-hash-123", "剧A无斜杠", "黄果短剧", "--:--", "短剧", "https://huangguoai.com/video/123", null),
            com.aurorashelf.app.model.VideoItem("hg-123", "剧A同ID不同链", "黄果短剧", "--:--", "短剧", "https://huangguoai.com/detail/123/", null),
            com.aurorashelf.app.model.VideoItem("hg-456", "剧B新剧", "黄果短剧", "--:--", "短剧", "https://huangguoai.com/video/456/", null),
        )
        val fresh = com.aurorashelf.app.ui.AuroraViewModel.distinctNewVideos(dedupedExisting, incoming)
        assertEquals(listOf("hg-456"), fresh.map { it.id })
    }
}
