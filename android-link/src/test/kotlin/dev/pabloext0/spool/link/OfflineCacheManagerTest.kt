package dev.pabloext0.spool.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineCacheManagerTest {
    @Test
    fun doesNotEvictWhenIncomingFits() {
        val entries = listOf(
            CacheEntry("v1", 200, 100L, pinned = false, filePath = "/c/v1"),
            CacheEntry("v2", 300, 200L, pinned = true, filePath = "/c/v2"),
        )
        val plan = OfflineCacheManager.planEviction(entries, maxBudgetBytes = 1000, incomingBytes = 400)
        assertTrue(plan.toEvict.isEmpty())
        assertTrue(plan.canFit)
        assertEquals(900L, plan.totalBytesAfter)
    }

    @Test
    fun evictsUnpinnedLruEntriesInOrder() {
        val entries = listOf(
            CacheEntry("old", 400, 10L, pinned = false, filePath = "/c/old"),
            CacheEntry("pinned-oldest", 500, 1L, pinned = true, filePath = "/c/pinned"),
            CacheEntry("mid", 400, 50L, pinned = false, filePath = "/c/mid"),
            CacheEntry("new", 400, 90L, pinned = false, filePath = "/c/new"),
        )
        val plan = OfflineCacheManager(maxBudgetBytes = 1500).planEviction(entries, incomingBytes = 300)
        // Current = 1700, incoming = 300 -> need to free at least 500 bytes.
        // pinned-oldest (ts=1) MUST be skipped; evict old (400) + mid (400) = 800 freed.
        assertEquals(listOf("old", "mid"), plan.toEvict.map { it.videoId })
        assertTrue(plan.canFit)
        assertEquals(1200L, plan.totalBytesAfter)
    }

    @Test
    fun neverEvictsPinnedEntriesEvenUnderExtremePressure() {
        val entries = listOf(
            CacheEntry("p1", 600, 1L, pinned = true, filePath = "/c/p1"),
            CacheEntry("p2", 600, 2L, pinned = true, filePath = "/c/p2"),
            CacheEntry("u1", 200, 100L, pinned = false, filePath = "/c/u1"),
        )
        val plan = OfflineCacheManager.planEviction(entries, maxBudgetBytes = 1000, incomingBytes = 500)
        assertEquals(listOf("u1"), plan.toEvict.map { it.videoId })
        assertTrue(plan.toEvict.none { it.pinned })
        assertFalse(plan.canFit)
        assertEquals(1700L, plan.totalBytesAfter)
    }
}
