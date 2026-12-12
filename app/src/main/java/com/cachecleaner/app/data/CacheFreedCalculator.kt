package com.cachecleaner.app.data

/**
 * Pure freed-space computation for a finished run.
 *
 * Rules (numbers shown to the user must match reality):
 * - only packages actually cleaned count — skipped/failed never contribute,
 *   even if their cache happened to shrink during the run;
 * - per package, freed is clamped to [0, before]: never negative (an app
 *   writing new cache during the run), never more than it had cached;
 * - missing measurements count as 0.
 */
object CacheFreedCalculator {

    fun freedBytes(
        cleaned: Collection<String>,
        cacheBefore: Map<String, Long>,
        cacheAfter: Map<String, Long>
    ): Long {
        var total = 0L
        for (pkg in cleaned.distinct()) {
            val before = (cacheBefore[pkg] ?: 0L).coerceAtLeast(0L)
            val after = (cacheAfter[pkg] ?: 0L).coerceAtLeast(0L)
            total += (before - after).coerceIn(0L, before)
        }
        return total
    }

    /**
     * Total cache across listed apps, deduplicated by uid: packages sharing
     * a uid report the same shared cache from queryStatsForUid, so summing
     * per package would double-count it. Per uid the maximum reported
     * value is taken (measurements of the same shared cache can differ
     * slightly by query timing).
     */
    fun totalListedCacheBytes(entries: List<Pair<Int, Long>>): Long =
        entries.groupBy({ it.first }, { it.second.coerceAtLeast(0L) })
            .values.sumOf { it.maxOrNull() ?: 0L }
}
