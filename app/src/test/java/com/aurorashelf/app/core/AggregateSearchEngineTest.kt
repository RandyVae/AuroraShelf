package com.aurorashelf.app.core

import com.aurorashelf.app.data.AggregateSearchEngine
import com.aurorashelf.app.model.VideoItem
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AggregateSearchEngineTest {
    private fun fakeItem(id: String, title: String = "Title $id") = VideoItem(
        id = id,
        title = title,
        author = "Author",
        duration = "05:00",
        views = "100",
        pageUrl = "https://example.com/$id",
        thumbnailUrl = null,
    )

    @Test
    fun enforcesBoundedConcurrencyAndSupportsIndependentLoadMoreAndRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val failOnce = AtomicBoolean(true)

        val engine = AggregateSearchEngine(
            scope = scope,
            maxConcurrency = 4,
            sourceExecutor = { sourceKey, _, page ->
                val cur = inFlight.incrementAndGet()
                peak.updateAndGet { maxOf(it, cur) }
                try {
                    delay(40)
                    if (sourceKey.endsWith("huangguo") && failOnce.compareAndSet(true, false)) {
                        throw IllegalStateException("CLOUDFLARE challenge detected")
                    }
                    AggregateSearchEngine.SearchPageResult(
                        items = listOf(fakeItem("$sourceKey-p$page")),
                        hasNext = page == 1,
                    )
                } finally {
                    inFlight.decrementAndGet()
                }
            },
        )

        engine.start("test")
        // Wait until all initial sections settle
        val deadline = System.currentTimeMillis() + 5_000L
        while (engine.isSearching.value && System.currentTimeMillis() < deadline) {
            delay(25)
        }

        assertFalse("Search should finish", engine.isSearching.value)
        assertTrue("Peak concurrency (${peak.get()}) must not exceed 4", peak.get() <= 4)

        val failedSection = engine.sections.value.firstOrNull { it.sourceKey.endsWith("huangguo") }
        assertTrue("Expected huangguo section", failedSection != null)
        assertTrue("Expected CLOUDFLARE to trigger needsConfirmation", failedSection!!.needsConfirmation)

        val okSection = engine.sections.value.first { it.items.isNotEmpty() && it.hasNext }
        val okKey = okSection.sourceKey

        // Independent retry on failed section must not clear okSection
        engine.retry(failedSection.sourceKey)
        engine.loadMore(okKey)
        val retryDeadline = System.currentTimeMillis() + 3_000L
        while (
            (engine.sections.value.any { it.isLoading }) &&
            System.currentTimeMillis() < retryDeadline
        ) {
            delay(20)
        }

        val retried = engine.sections.value.first { it.sourceKey == failedSection.sourceKey }
        assertEquals(1, retried.items.size)
        assertFalse(retried.needsConfirmation)

        val paged = engine.sections.value.first { it.sourceKey == okKey }
        assertEquals(2, paged.items.size)
        assertEquals(2, paged.page)
        assertFalse(paged.hasNext)

        engine.cancel()
        scope.cancel()
    }

    @Test
    fun cancelStopsSearchingAndRejectsStaleResults() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val engine = AggregateSearchEngine(
            scope = scope,
            maxConcurrency = 4,
            sourceExecutor = { sourceKey, _, page ->
                delay(200)
                AggregateSearchEngine.SearchPageResult(
                    items = listOf(fakeItem("$sourceKey-$page")),
                    hasNext = false,
                )
            },
        )
        engine.start("slow")
        delay(20)
        engine.cancel()
        assertFalse(engine.isSearching.value)
        delay(250)
        assertTrue("Cancelled results must not populate sections", engine.sections.value.all { it.items.isEmpty() })
        scope.cancel()
    }
}
