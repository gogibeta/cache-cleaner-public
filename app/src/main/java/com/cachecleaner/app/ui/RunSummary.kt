package com.cachecleaner.app.ui

import java.util.Locale

/**
 * Structured summary of a finished cache-clean run.
 *
 * Pure Kotlin with no Android dependencies so it can be unit-tested on the
 * JVM. The engine emits a machine-readable marker into RunLog
 * ("[dbg] run finished: ..."); the UI parses it back into this.
 */
data class RunSummary(
    val cleaned: Int,
    val failed: Int,
    val skipped: Int,
    /** Sum over cleaned packages of max(0, cacheBefore - cacheAfter), bytes. */
    val cacheFreedBytes: Long,
    /** Wall-clock run time, in milliseconds. */
    val durationMs: Long,
    val turbo: Boolean
)

private val MARKER_RE = Regex(
    """run finished:\s*cleaned=(\d+)\s+failed=(\d+)\s+skipped=(\d+)""" +
        """(?:\s+cache_freed_mb=(\d+))?(?:\s+cache_freed_bytes=(\d+))?""" +
        """(?:\s+duration_s=(\d+))?(?:\s+turbo=(true|false))?"""
)

/**
 * Builds the machine-readable marker the engine appends to RunLog.
 * Newer fields are optional in the grammar so older markers still parse.
 */
fun formatRunMarker(
    cleaned: Int,
    failed: Int,
    skipped: Int,
    cacheFreedBytes: Long,
    durationMs: Long,
    turbo: Boolean
): String =
    "run finished: cleaned=$cleaned failed=$failed skipped=$skipped " +
        // Exact bytes (the MB field alone truncated sub-MB frees to 0 and
        // understated the summary); MB kept for older log parsers.
        "cache_freed_mb=${cacheFreedBytes.coerceAtLeast(0L) / 1_048_576L} " +
        "cache_freed_bytes=${cacheFreedBytes.coerceAtLeast(0L)} " +
        "duration_s=${durationMs.coerceAtLeast(0L) / 1000L} " +
        "turbo=$turbo"

/** Parses a marker previously built by [formatRunMarker]; null when malformed. */
fun parseRunSummary(marker: String): RunSummary? {
    val m = MARKER_RE.find(marker) ?: return null
    val g = m.groupValues
    return RunSummary(
        cleaned = g[1].toInt(),
        failed = g[2].toInt(),
        skipped = g[3].toInt(),
        cacheFreedBytes = if (g[5].isNotEmpty()) g[5].toLong()
            else g[4].ifEmpty { "0" }.toLong() * 1_048_576L,
        durationMs = g[6].ifEmpty { "0" }.toLong() * 1000L,
        turbo = g[7] == "true"
    )
}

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
    return String.format(Locale.US, "%.1f KB", kb)
}

/**
 * Exactly-once tracker for finished-run refreshes, keyed by a monotonic
 * sequence number (RunLog.finishedRunSeq) rather than the marker text:
 * two consecutive runs can produce byte-identical markers (same counts,
 * duration and freed MB), and text-based dedup would skip the second
 * run's list refresh and summary.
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
