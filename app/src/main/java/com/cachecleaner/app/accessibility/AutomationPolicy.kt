package com.cachecleaner.app.accessibility

/**
 * Pure, platform-independent automation policy for the cache-clean run.
 *
 * The timing values below mirror the publicly observable behavior of the
 * reference app (XCleaner 2.6, reverse-engineered for interoperability):
 *
 * - Per-package watchdog: 10 seconds normally, 6 seconds in turbo mode
 *   (the Storage screen can be slow).
 * - Inter-package delay: 500 ms normally, 0 ms in turbo mode. (The
 *   stale-window/label gate makes a long settle delay unnecessary.)
 * - Pre-click delay (Storage / Clear cache / dialog OK): 100 ms normally,
 *   0 ms in turbo mode.
 * - Confirmation-dialog watchdog after the clear click: 2500 ms normally,
 *   600 ms in turbo mode. This is an upper bound only: the engine exits
 *   the dialog wait early once the Clear-cache button is disabled/gone
 *   with no dialog present (cache already cleared), so the typical
 *   no-dialog package does not pay the full watchdog in either mode.
 *
 * Event-type handling: the service declares the full mask
 * (window-state-changed + view-scrolled + window-content-changed) statically
 * in accessibility_service_config.xml with notificationTimeout=0, so events
 * arrive immediately instead of being throttled to one batch per 100 ms.
 * The mask is never changed at runtime (runtime changes unbind the service).
 */
object AutomationPolicy {

    /** Per-package watchdog in milliseconds, normal mode. */
    const val PACKAGE_TIMEOUT_MS = 10000L

    /** Per-package watchdog in milliseconds, turbo mode. */
    const val TURBO_PACKAGE_TIMEOUT_MS = 6000L

    /** Inter-package delay, normal mode. */
    const val NORMAL_INTER_DELAY_MS = 500L

    /** Inter-package delay, turbo mode. */
    const val TURBO_INTER_DELAY_MS = 0L

    /** Pre-click delay, normal mode. */
    const val NORMAL_PRE_CLICK_DELAY_MS = 100L

    /** Pre-click delay, turbo mode. */
    const val TURBO_PRE_CLICK_DELAY_MS = 0L

    /** Confirmation-dialog watchdog after the clear click, normal mode. */
    const val NORMAL_DIALOG_WATCHDOG_MS = 2500L

    /** Confirmation-dialog watchdog after the clear click, turbo mode. */
    const val TURBO_DIALOG_WATCHDOG_MS = 600L

    /**
     * How long to wait for the Clear-cache button to appear on the Storage
     * screen before giving up with CLEAR_CACHE_MISSING. The Storage screen
     * populates asynchronously (storage stats compute in the background),
     * so the button is often missing from the first window event but
     * appears a second or two later. With aggressive 100 ms polling,
     * 2.5 s is plenty — the old 4 s was for unreliable event-driven
     * waiting. Must be shorter than the per-package watchdog (6 s turbo).
     */
    const val STORAGE_SETTLE_TIMEOUT_MS = 2500L

    /**
     * How long to wait for the Storage screen to appear after a successful
     * Storage-row click before pressing back and retrying the package.
     * Phone logs show the screen normally appears in <2 s. This MUST stay
     * below the per-package watchdog in both modes — the old fixed 8 s
     * could never fire in turbo mode (6 s watchdog), so a true-but-no-op
     * Storage click burned the whole attempt instead of retrying cleanly.
     */
    const val NORMAL_STORAGE_OPEN_TIMEOUT_MS = 6000L
    const val TURBO_STORAGE_OPEN_TIMEOUT_MS = 4000L

    /** Storage-screen-open watchdog for the current mode. */
    fun storageOpenTimeoutMs(turbo: Boolean): Long =
        if (turbo) TURBO_STORAGE_OPEN_TIMEOUT_MS else NORMAL_STORAGE_OPEN_TIMEOUT_MS

    const val EVENT_WINDOW_STATE_CHANGED = 32
    const val EVENT_WINDOW_CONTENT_CHANGED = 2048
    const val EVENT_VIEW_SCROLLED = 4096

    /** Event types the service listens to while a run is active (32 | 4096). */
    val RUN_EVENT_TYPES = EVENT_WINDOW_STATE_CHANGED or EVENT_VIEW_SCROLLED // 4128

    /** Inter-package delay for the current mode. */
    fun interDelayMs(turbo: Boolean): Long =
        if (turbo) TURBO_INTER_DELAY_MS else NORMAL_INTER_DELAY_MS

    /** Pre-click delay for the current mode. */
    fun preClickDelayMs(turbo: Boolean): Long =
        if (turbo) TURBO_PRE_CLICK_DELAY_MS else NORMAL_PRE_CLICK_DELAY_MS

    /** Per-package watchdog for the current mode. */
    fun packageTimeoutMs(turbo: Boolean): Long =
        if (turbo) TURBO_PACKAGE_TIMEOUT_MS else PACKAGE_TIMEOUT_MS

    /** Confirmation-dialog watchdog for the current mode. */
    fun dialogWatchdogMs(turbo: Boolean): Long =
        if (turbo) TURBO_DIALOG_WATCHDOG_MS else NORMAL_DIALOG_WATCHDOG_MS

    // ---- polling cadence (first check is always immediate; these are
    // the intervals between subsequent checks) ----

    /** App-info screen poll interval. */
    fun appInfoPollMs(turbo: Boolean): Long = if (turbo) 100L else 250L

    /** Clear-cache button poll interval on the Storage screen. */
    fun storagePollMs(turbo: Boolean): Long = if (turbo) 50L else 100L

    /** Confirmation-dialog poll interval after the clear click. */
    fun dialogPollMs(turbo: Boolean): Long = if (turbo) 50L else 100L

    /**
     * Earliest no-dialog early exit: after this long with no dialog and
     * the Clear-cache button disabled/gone on a recognized screen, the
     * cache is already cleared (a pending dialog leaves it enabled).
     */
    fun dialogEarlyExitMs(turbo: Boolean): Long = if (turbo) 200L else 300L

    /**
     * When to verify the clear click actually landed (vivo true-but-no-op
     * check): button still enabled + no dialog at this point means the
     * click did nothing and a gesture tap is tried.
     */
    fun gestureVerifyMs(turbo: Boolean): Long = if (turbo) 400L else 500L

    /** Recheck interval while the Clear-cache button is disabled. */
    fun disabledRecheckMs(turbo: Boolean): Long = if (turbo) 100L else 200L

    /** Delay between ACTION_CLICK retries before gesture fallback. */
    fun clickRetryMs(turbo: Boolean): Long = if (turbo) 150L else 300L

    /** Enable window-content-changed events on the given event-type mask. */
    fun withContentChanged(eventTypes: Int): Int =
        eventTypes or EVENT_WINDOW_CONTENT_CHANGED

    /** Disable window-content-changed events on the given event-type mask. */
    fun withoutContentChanged(eventTypes: Int): Int =
        eventTypes and EVENT_WINDOW_CONTENT_CHANGED.inv()

}
