package dev.pabloext0.spool.link

data class CacheEntry(
    val videoId: String,
    val sizeBytes: Long,
    val lastAccessedMs: Long,
    val pinned: Boolean,
    val filePath: String,
)

data class EvictionPlan(
    val toEvict: List<CacheEntry>,
    val totalBytesAfter: Long,
    val canFit: Boolean,
)

/**
 * Plans LRU eviction for the offline cache under a byte budget.
 * Strictly NEVER evicts any entry with `pinned == true`.
 */
class OfflineCacheManager(val maxBudgetBytes: Long) {
    init {
        require(maxBudgetBytes >= 0L) { "maxBudgetBytes must be >= 0" }
    }

    fun planEviction(entries: List<CacheEntry>, incomingBytes: Long): EvictionPlan =
        Companion.planEviction(entries, maxBudgetBytes, incomingBytes)

    companion object {
        fun planEviction(
            entries: List<CacheEntry>,
            maxBudgetBytes: Long,
            incomingBytes: Long,
        ): EvictionPlan {
            require(maxBudgetBytes >= 0L) { "maxBudgetBytes must be >= 0" }
            require(incomingBytes >= 0L) { "incomingBytes must be >= 0" }

            val currentTotal = entries.sumOf { it.sizeBytes }
            val projectedInitial = currentTotal + incomingBytes
            if (projectedInitial <= maxBudgetBytes) {
                return EvictionPlan(
                    toEvict = emptyList(),
                    totalBytesAfter = projectedInitial,
                    canFit = true,
                )
            }

            // Oldest unpinned entries first; tie-break deterministically by videoId.
            val unpinnedLru = entries
                .filter { !it.pinned }
                .sortedWith(compareBy<CacheEntry> { it.lastAccessedMs }.thenBy { it.videoId })

            val toEvict = mutableListOf<CacheEntry>()
            var evictedBytes = 0L

            for (candidate in unpinnedLru) {
                toEvict.add(candidate)
                evictedBytes += candidate.sizeBytes
                if (projectedInitial - evictedBytes <= maxBudgetBytes) {
                    break
                }
            }

            val totalAfter = projectedInitial - evictedBytes
            return EvictionPlan(
                toEvict = toEvict,
                totalBytesAfter = totalAfter,
                canFit = totalAfter <= maxBudgetBytes,
            )
        }
    }
}
