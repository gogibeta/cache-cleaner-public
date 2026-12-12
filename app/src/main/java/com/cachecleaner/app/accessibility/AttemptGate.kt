package com.cachecleaner.app.accessibility

/**
 * Monotonic attempt-epoch gate for the automation engine.
 *
 * Every package attempt (including the reopen-and-retry) gets a fresh epoch
 * from [begin]. Asynchronous work spawned for an attempt — click coroutines,
 * watchdogs, pollers — captures its epoch and must check [isCurrent] before
 * clicking anything or completing the attempt signal. Without this, work
 * from a timed-out attempt could complete the *next* package's signal
 * (reporting it cleaned without touching it) or tap on the next screen.
 *
 * [invalidate] (cancel / run end) makes every outstanding epoch stale.
 *
 * Pure and JVM-testable; all engine access is on the main thread.
 */
internal class AttemptGate {

    private var epoch = 0

    /** Starts a new attempt and returns its epoch. */
    fun begin(): Int = ++epoch

    /** The epoch of the attempt currently in flight (0 before the first). */
    fun current(): Int = epoch

    /** True only for the epoch of the attempt currently in flight. */
    fun isCurrent(candidate: Int): Boolean = candidate != 0 && candidate == epoch

    /** Makes every outstanding epoch stale (cancel / run finished). */
    fun invalidate() {
        epoch++
    }
}
