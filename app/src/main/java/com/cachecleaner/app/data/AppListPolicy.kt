package com.cachecleaner.app.data

/**
 * Pure app-list inclusion rules, kept JVM-testable (no android.jar types).
 *
 * [FLAG_SYSTEM] mirrors `ApplicationInfo.FLAG_SYSTEM` (1 shl 0): the app is
 * installed in the system image. Updated system apps keep this bit (plus
 * FLAG_UPDATED_SYSTEM_APP), so they are treated as system apps too, which is
 * what users expect from an "include system apps" toggle.
 */
object AppListPolicy {

    /** Mirrors ApplicationInfo.FLAG_SYSTEM. */
    const val FLAG_SYSTEM = 1 shl 0

    fun isSystemApp(flags: Int): Boolean = (flags and FLAG_SYSTEM) != 0

    /**
     * Whether an app with the given ApplicationInfo flags belongs in the
     * list. When [includeSystemApps] is false, system apps are excluded;
     * user-installed apps are always included (other filters — whitelist,
     * safety list, cache threshold — apply separately).
     */
    fun shouldInclude(flags: Int, includeSystemApps: Boolean): Boolean =
        includeSystemApps || !isSystemApp(flags)

    /**
     * Cache-threshold filter: an app is listed when its measured cache is
     * at or above [thresholdBytes]. Without usage access every app reports
     * 0 cache, so the filter is bypassed (the UI must then not claim the
     * list is "apps with cache" — see HomeScreen overview).
     */
    fun meetsCacheThreshold(
        cacheBytes: Long,
        thresholdBytes: Long,
        hasUsageAccess: Boolean
    ): Boolean = !hasUsageAccess || cacheBytes >= thresholdBytes

    /**
     * List order: biggest exact cache first, then label A-Z. Sorting uses
     * exact bytes, so displayed (rounded) sizes never appear out of order
     * beyond rounding ties.
     */
    fun <T> sortByCacheDesc(
        items: List<T>,
        cacheBytes: (T) -> Long,
        label: (T) -> String
    ): List<T> = items.sortedWith(
        compareByDescending<T> { cacheBytes(it) }
            .thenBy { label(it).lowercase() }
    )
}
