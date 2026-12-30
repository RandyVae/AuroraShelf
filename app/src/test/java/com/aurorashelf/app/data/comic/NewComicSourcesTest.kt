package com.aurorashelf.app.data.comic

import com.aurorashelf.app.model.ComicSummary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewComicSourcesTest {
    @Test
    fun eightMusesExposesCategoriesAndMetadata() {
        val source = EightMusesComicSource()
        assertEquals("8muses", source.info.id)
        assertEquals("8Muses", source.info.name)
        val categories = source.info.categories.map { it.id }
        assertEquals(listOf("popular", "new", "top", "browse"), categories)
    }

    @Test
    fun eightMusesGeneratesCorrectChapterPages() = runBlocking {
        val source = EightMusesComicSource()
        val comic = ComicSummary(
            sourceId = "8muses",
            id = "27375",
            title = "Superman's Fantasy",
        )
        val pages = source.chapter(comic, "5")
        assertEquals(5, pages.size)
        assertEquals("https://8muses.io/api/legacy-media/27375/1", pages[0].imageUrl)
        assertEquals("https://8muses.io/g/27375", pages[0].referer)
        assertEquals("https://8muses.io/api/legacy-media/27375/5", pages[4].imageUrl)
    }

    @Test
    fun gedeComixExposesCategoriesAndMetadata() {
        val source = GedeComixComicSource()
        assertEquals("gedecomix", source.info.id)
        assertEquals("GEDE Comix", source.info.name)
        val categories = source.info.categories.map { it.id }
        assertEquals(listOf("latest", "views", "trending", "rating"), categories)
    }

    @Test
    fun gedeComixParsesMcThemeListingDetailsAndReaderPages() {
        val source = GedeComixComicSource()
        val listHtml = """
            <div class="mc-grid">
              <article class="mc-card" data-comic="https://gedecomix.com/porncomic/sample-book/">
                <a class="mc-card__cover" href="https://gedecomix.com/porncomic/sample-book/">
                  <img class="mc-card__img" src="https://gedecomix.com/static/2026/10/cover.webp" alt="Sample Book">
                </a>
                <div class="mc-card__body">
                  <h2 class="mc-card__title"><a href="https://gedecomix.com/porncomic/sample-book/">Sample Book</a></h2>
                </div>
              </article>
            </div>
        """.trimIndent()
        val list = source.parseListHtml(listHtml)
        assertEquals(1, list.size)
        assertEquals("sample-book", list[0].id)
        assertEquals("Sample Book", list[0].title)
        assertEquals("https://gedecomix.com/static/2026/10/cover.webp", list[0].coverUrl)

        val detailHtml = """
            <h1 class="mc-hero__title">Sample Book</h1>
            <div class="mc-summary__text"><p>Summary text</p></div>
            <a class="mc-btn mc-btn--primary mc-actions__first" href="https://gedecomix.com/porncomic/sample-book/ch-1/">Start Reading</a>
            <ul>
              <li class="mc-chapter">
                <a class="mc-chapter__link" href="https://gedecomix.com/porncomic/sample-book/ch-2/">
                  <span class="mc-chapter__pages">45 pages</span>
                  <span class="mc-chapter__name">Chapter 2</span>
                </a>
              </li>
              <li class="mc-chapter">
                <a class="mc-chapter__link" href="https://gedecomix.com/porncomic/sample-book/ch-1/">
                  <span class="mc-chapter__pages">30 pages</span>
                  <span class="mc-chapter__name">Chapter 1</span>
                </a>
              </li>
            </ul>
        """.trimIndent()
        val details = source.parseDetailsHtml(detailHtml, list[0], "https://gedecomix.com/porncomic/sample-book/")
        assertEquals(listOf("Chapter 2", "Chapter 1"), details.chapters.map { it.title })

        val chapterHtml = """
            <img class="logo" src="https://gedecomix.com/static/2026/08/GedeComix-Logo-1.webp">
            <div class="mc-rpages">
              <figure class="mc-rpage"><img class="mc-rpage__img" src="https://gedecomix.com/static/WP-manga/data/x/001.webp"></figure>
              <figure class="mc-rpage"><img class="mc-rpage__img" src="https://gedecomix.com/static/WP-manga/data/x/002.webp"></figure>
            </div>
        """.trimIndent()
        val pages = source.parseChapterPagesHtml(chapterHtml, "https://gedecomix.com/porncomic/sample-book/ch-1/")
        assertEquals(
            listOf(
                "https://gedecomix.com/static/WP-manga/data/x/001.webp",
                "https://gedecomix.com/static/WP-manga/data/x/002.webp",
            ),
            pages.map { it.imageUrl },
        )
    }

    @Test
    fun dongman91ExposesCategoriesAndMetadata() {
        val source = Dongman91ComicSource()
        assertEquals("91dongman", source.info.id)
        assertEquals("91动漫", source.info.name)
        val categories = source.info.categories.map { it.id }
        assertEquals(listOf("tongrenzhi", "books", "hanman", "ranking"), categories)
    }

    @Test
    fun jcomicParsesCardsChaptersAndPreferSignedFallbackImages() {
        val source = JComicSource()
        assertEquals("jcomic", source.info.id)
        assertEquals("https://jcomic.net/cat/%E5%85%A8%E5%BD%A9/2", JComicSource.browseUrl("全彩", 2))
        assertEquals("https://jcomic.net/search/%E5%8E%9F%E7%A5%9E", JComicSource.searchUrl("原神", 1))

        val listHtml = """
            <div class="row col-lg-4 col-md-6 col-xs-12">
              <a target="_blank" href="/eps/[Artist] Sample | Title">
                <div class="col-xs-6 col-md-12 list-item">
                  <img class="img-responsive comic-thumb" src="https://img.jcomic.net/abc/1/001.jpg"
                       onerror="this.onerror=null;this.src='https://images.jcomic.net/abc/1/001.jpg?X-Amz-Expires=60&amp;X-Amz-Signature=sig1';">
                </div>
                <div class="col-xs-6 col-md-12 list-content">
                  <p class="comic-title">[Artist] Sample | Title (42)</p>
                  <a href="/author/Arlanmi"><button type="button">Arlanmi</button></a>
                  <a href="/cat/全彩"><button type="button">全彩</button></a>
                </div>
              </a>
            </div>
        """.trimIndent()
        val list = source.parseListHtml(listHtml)
        assertEquals(1, list.size)
        assertEquals("[Artist] Sample | Title", list[0].id)
        assertEquals("Arlanmi", list[0].subtitle)
        assertEquals(listOf("全彩"), list[0].tags)
        assertEquals(
            "https://images.jcomic.net/abc/1/001.jpg?X-Amz-Expires=60&X-Amz-Signature=sig1",
            list[0].coverUrl,
        )

        val detailHtml = """
            <a target="_blank" href="/page/[Artist] Sample | Title"><div class="list-item"><img class="comic-thumb" src="https://img.jcomic.net/abc/1/001.jpg"></div></a>
            <a href="/page/[Artist] Sample | Title/1"><button type="button">第1話</button></a>
            <a href="/page/[Artist] Sample | Title/2"><button type="button">第2話</button></a>
        """.trimIndent()
        val details = source.parseDetailsHtml(detailHtml, list[0])
        assertEquals(listOf("[Artist] Sample | Title/1", "[Artist] Sample | Title/2"), details.chapters.map { it.id })
        assertEquals(listOf("第1話", "第2話"), details.chapters.map { it.title })

        val pageHtml = """
            <img class="jcomic-img" src="https://img.jcomic.net/abc/1/001.jpg" onerror="this.onerror=null;this.src='https://images.jcomic.net/abc/1/001.jpg?X-Amz-Signature=p1';">
            <img class="jcomic-img lazy-page" data-src="https://img.jcomic.net/abc/1/002.jpg" data-fallback="https://images.jcomic.net/abc/1/002.jpg?X-Amz-Signature=p2">
        """.trimIndent()
        val pages = source.parseChapterPagesHtml(pageHtml, "https://jcomic.net/page/test/1")
        assertEquals(
            listOf(
                "https://images.jcomic.net/abc/1/001.jpg?X-Amz-Signature=p1",
                "https://images.jcomic.net/abc/1/002.jpg?X-Amz-Signature=p2",
            ),
            pages.map { it.imageUrl },
        )
    }

    @Test
    fun jcomicParsesNextJsAppRouterDom() {
        val source = JComicSource()
        val listHtml = """
            <article class="comic-card">
              <a target="_blank" href="/eps/%E3%82%86%E3%81%BE%20Fanbox">
                <img src="https://images.jcomic.net/abc/1/1.jpeg" alt="Sample"/>
                <p class="comic-title">Sample Comic (12)</p>
              </a>
              <p>作者: <a href="/author/test">TestAuthor</a></p>
              <p>分類: <a class="chip" href="/cat/%E5%85%A8%E5%BD%A9">全彩</a></p>
            </article>
        """.trimIndent()
        val list = source.parseListHtml(listHtml)
        assertEquals(1, list.size)
        assertEquals("ゆま Fanbox", list[0].id)
        assertEquals("Sample Comic (12)", list[0].title)
        assertEquals("https://images.jcomic.net/abc/1/1.jpeg", list[0].coverUrl)

        val detailHtml = """
            <a href="/page/sample"><img src="https://images.jcomic.net/abc/1/1.jpeg"/></a>
            <a class="chip" href="/page/sample/1">第1話</a>
            <a class="chip" href="/page/sample/2">第2話</a>
        """.trimIndent()
        val details = source.parseDetailsHtml(detailHtml, list[0])
        assertEquals(listOf("sample/1", "sample/2"), details.chapters.map { it.id })
        assertEquals(listOf("第1話", "第2話"), details.chapters.map { it.title })

        val pageHtml = """
            <header><img src="https://jcomic.net/logo.png"/></header>
            <div class="reader-pages">
              <div class="reader-page"><img src="https://images.jcomic.net/abc/1/1.jpeg" alt="Page 1"/></div>
              <div class="reader-page"><img src="https://images.jcomic.net/abc/1/2.png" alt="Page 2"/></div>
            </div>
        """.trimIndent()
        val pages = source.parseChapterPagesHtml(pageHtml, "https://jcomic.net/page/sample/1")
        assertEquals(
            listOf("https://images.jcomic.net/abc/1/1.jpeg", "https://images.jcomic.net/abc/1/2.png"),
            pages.map { it.imageUrl },
        )
    }

    @Test
    fun manwaParsesBooklistSearchRankDetailsAndEncryptedReaderPages() {
        val source = ManwaComicSource()
        assertEquals("manwa", source.info.id)
        assertEquals("https://manwa.me/booklist?gender=1&page=2", ManwaComicSource.browseUrl("gender:1", 2))
        assertEquals("https://manwa.me/rank", ManwaComicSource.browseUrl("rank", 1))
        assertEquals(null, ManwaComicSource.browseUrl("rank", 2))

        val listHtml = """
            <ul class="manga-list-2">
              <li>
                <div class="manga-list-2-cover">
                  <a href="/book/555320" title="Book One">
                    <img class="manga-list-2-cover-img" src="https://mwappimgs.cc/static/cover1.jpg">
                  </a>
                </div>
                <p class="manga-list-2-title"><a href="/book/555320">Book One</a></p>
              </li>
            </ul>
            <ul class="book-list">
              <li>
                <div class="book-list-cover">
                  <a href="/book/72531" title="Book Two">
                    <img class="book-list-cover-img lazy" data-original="https://mwappimgs.cc/static/cover2.jpg" src="https://mwappimgs.cc/static/images/imagecover_s.png">
                  </a>
                </div>
                <div class="book-list-info"><p class="book-list-info-title">Book Two</p></div>
              </li>
            </ul>
        """.trimIndent()
        val list = source.parseListHtml(listHtml)
        assertEquals(listOf("555320", "72531"), list.map { it.id })
        assertEquals(
            listOf("https://mwappimgs.cc/static/cover1.jpg", "https://mwappimgs.cc/static/cover2.jpg"),
            list.map { it.coverUrl },
        )

        val detailHtml = """
            <h1 class="detail-main-info-title">Book Two</h1>
            <ul id="detail-list-select">
              <li><a href="/chapter/30119779" class="chapteritem">第1话</a></li>
              <li><a href="/chapter/30119796" class="chapteritem">第2话</a></li>
              <li><a href="/chapter/30119779">开始阅读</a></li>
            </ul>
        """.trimIndent()
        val details = source.parseDetailsHtml(detailHtml, list[1])
        assertEquals(listOf("30119779", "30119796"), details.chapters.map { it.id })
        assertEquals(listOf("第1话", "第2话"), details.chapters.map { it.title })

        val readerHtml = """
            <img src="https://mwappimgs.cc/static/images/head_logo.png">
            <img class="content-img lazy_img" src="https://mwappimgs.cc/static/images/imagecover3.jpg" data-r-src="https://mwappimgs.cc/static/upload3/book/id/72531/30119779/001_zb.webp?v=1">
            <img class="content-img lazy_img" src="https://mwappimgs.cc/static/images/imagecover3.jpg" data-r-src="https://mwappimgs.cc/static/upload3/book/id/72531/30119779/002_zb.webp?v=1">
        """.trimIndent()
        val pages = source.parseChapterPagesHtml(readerHtml, "https://manwa.me/chapter/30119779")
        assertEquals(
            listOf(
                "https://mwappimgs.cc/static/upload3/book/id/72531/30119779/001_zb.webp?v=1",
                "https://mwappimgs.cc/static/upload3/book/id/72531/30119779/002_zb.webp?v=1",
            ),
            pages.map { it.imageUrl },
        )
    }
}
