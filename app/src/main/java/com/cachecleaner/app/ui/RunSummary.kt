package com.cachecleaner.app.ui

import java.util.Locale

/**
 * Structured summary of a finished cache-clean run, delivered to the UI
 * in memory via `RunCompletion` (service package) when a run completes.
 *
 * Pure Kotlin with no Android dependencies so it can be unit-tested on the
 * JVM.
 */
data class RunSummary(
    val cleaned: Int,
    val failed: Int,
    val skipped: Int,
    /** Sum over cleaned packages of max(0, cacheBefore - cacheAfter), bytes. */
    val cacheFreedBytes: Long,
    /** Wall-clock run time, in milliseconds. */
    val durationMs: Long,
    val turbo: Boolean,
    /** Run aborted because the accessibility service stopped mid-run. */
    val serviceLost: Boolean = false
)

/** Human-friendly byte count, e.g. "42 MB", "1.50 GB". Never negative. */
fun formatBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L)
    val gb = b / 1_073_741_824.0
    if (gb >= 1) return String.format(Locale.US, "%.2f GB", gb)
    val mb = b / 1_048_576.0
    if (mb >= 100) return String.format(Locale.US, "%.0f MB", mb)
    if (mb >= 1) return String.format(Locale.US, "%.1f MB", mb)
    val kb = b / 1024.0
    if (kb >= 100) return String.format(Locale.US, "%.0f KB", kb)
    if (b == 0L) return "0 KB"
    return String.format(Locale.US, "%.1f KB", kb)
}

/**
 * Exactly-once tracker for finished-run refreshes, keyed by the monotonic
 * sequence number each `RunCompletion` publication carries: two consecutive
 * runs can produce identical summaries, and value-based dedup would skip
 * the second run's list refresh.
 */
class RunFinishTracker {
    private var lastSeq = 0L

    /** True exactly once per new finished-run sequence number. */
    fun shouldRefresh(seq: Long): Boolean {
        if (seq <= 0L || seq == lastSeq) return false
        lastSeq = seq
        return true
    }
}
