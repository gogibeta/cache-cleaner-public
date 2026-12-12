package com.cachecleaner.app.service

import com.cachecleaner.app.ui.RunSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory "a clean run just finished" signal.
 *
 * The runner service publishes the structured [RunSummary] here when a run
 * completes; the UI collects it to show the result card and refresh the app
 * list exactly once per run. Each publication carries a monotonic sequence
 * number so two runs with identical results are still distinct events.
 *
 * No run data is written to disk, and nothing here survives process death
 * (by design — a stale summary from a previous process must not trigger
 * a refresh).
 */
object RunCompletion {

    data class FinishedRun(
        val seq: Long,
        val summary: RunSummary
    )

    private val seqCounter = AtomicLong(0L)
    private val _latest = MutableStateFlow<FinishedRun?>(null)

    /** Most recent finished run in this process, or null if none yet. */
    val latest: StateFlow<FinishedRun?> = _latest.asStateFlow()

    fun publish(summary: RunSummary) {
        _latest.value = FinishedRun(seqCounter.incrementAndGet(), summary)
    }
}
