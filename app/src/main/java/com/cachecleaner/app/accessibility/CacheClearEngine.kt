package com.cachecleaner.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.cachecleaner.app.data.CacheFreedCalculator
import com.cachecleaner.app.data.CacheStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Drives one cache-clean run: for every target package it opens the system
 * "App info" screen and clicks Storage -> "Clear cache" (-> dialog OK),
 * using the [CacheAccessService] accessibility events as its eyes.
 *
 * The automation mirrors the publicly observable behavior of the reference
 * app (XCleaner 2.6, `com.anysoft.zerocleaner`, reverse-engineered for
 * interoperability). Android offers no API for clearing another app's
 * cache, so the reference drives the Settings UI:
 *
 * - Only window-state-changed (32) + view-scrolled (4096) +
 *   window-content-changed (2048) events are monitored. The full mask is
 *   declared statically in accessibility_service_config.xml and NEVER
 *   changed at runtime: calling setServiceInfo() at runtime makes the
 *   system unbind/rebind the service, which killed automation within
 *   0.1-0.6 s on the user's vivo (log analysis 2026-09-29). Events are
 *   ignored while no run is active.
 * - The App info screen is opened with
 *   `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` ("package:<pkg>").
 * - Watched hosts: `com.android.settings` and (on MIUI)
 *   `com.miui.securitycenter`.
 * - "Storage" is matched by the *localized* Settings strings for the
 *   resource names `app_manager_menu_clear_data` (MIUI),
 *   `storage_settings_for_app` / `storage_settings` / `storage_use`
 *   (AOSP), resolved from the Settings package that raised the event;
 *   English "Storage" / "Storage & cache" are fallbacks. If the row is not
 *   visible the App info list is scrolled forward (up to 3 scrolls), like
 *   the reference's scroll handler.
 * - "Clear cache" is matched by the localized Settings strings for
 *   `clear_cache_btn_text` / `app_manager_clear_cache` (English fallback
 *   "Clear cache"). Some OEM App info screens show the button directly;
 *   then the Storage step is skipped, like the reference's
 *   SKIP_NEXT_STEP.
 * - If a confirmation dialog appears, its positive button is clicked via
 *   the view ids `com.android.settings:id/button1` /
 *   `android:id/button1`, falling back to the localized system OK / Yes
 *   strings.
 * - MIUI is detected via the `ro.miui.ui.version.name` system property,
 *   like the reference (and like AppSleep's `u.w()`).
 * - Per-package watchdog: 10 seconds normally, 6 seconds in turbo mode.
 *   One reopen-and-retry per package.
 * - Inter-package delay: 1000 ms normally, 0 ms in turbo mode.
 * - Pre-click delay: 100 ms normally, 0 ms in turbo mode.
 * - Confirmation-dialog watchdog after the clear click: 2500 ms normally,
 *   600 ms in turbo mode (the dialog poll uses this full window).
 * - Click results are checked; stale nodes are re-found before retrying,
 *   and a vivo true-but-no-op Clear-cache click gets one gesture-tap
 *   fallback. A confirmation dialog is polled for the full dialog
 *   watchdog and only a landed OK (or no dialog at all) counts as cleaned.
 * - Screens are recognized by evidence (App-info rows / target label,
 *   Storage controls, dialog id/class), not merely by stage: a Settings
 *   event alone never triggers a click. Attempt epochs (AttemptGate)
 *   keep stale async work from acting on the next package.
 * - Freed space is measured with StorageStatsManager (the reference's
 *   `queryStatsForUid(...).getCacheBytes()`): cache bytes per package are
 *   read before the attempt, and freed = sum over cleaned packages of
 *   max(0, before - after). Best-effort; 0 without usage access.
 *
 * Kept deliberately from the proven Stop Apps engine:
 * - Never clicks a node after recycling it, and always clicks the
 *   *actionable* (clickable) ancestor rather than a text child.
 * - Window ids already handled are skipped (deduplication).
 * - The run refuses to start when the accessibility service is enabled but
 *   not connected, instead of hanging on a dead run.
 */
class CacheClearEngine(private val appContext: Context) {

    interface Listener {
        fun onProgress(done: Int, total: Int, currentPackage: String?)
        fun onFinished(result: RunResult)
    }

    data class RunResult(
        val cleaned: List<String>,
        val failed: List<String>,
        val skipped: List<String>,
        /**
         * Sum over cleaned packages of max(0, cacheBefore - cacheAfter),
         * in bytes. Best-effort; 0 when usage access is missing.
         */
        val cacheFreedBytes: Long = 0L,
        /** Wall-clock time the run took, in milliseconds. */
        val durationMs: Long = 0L,
        /**
         * True when the run aborted because the accessibility service was
         * lost mid-run and did not rebind in time. Unattempted packages
         * are counted in [failed]; the UI shows the re-enable banner.
         */
        val serviceLost: Boolean = false
    )

    private enum class Stage { IDLE, WAIT_APP_INFO, WAIT_STORAGE, WAIT_DIALOG }

    @Volatile
    var running = false
        private set

    @Volatile
    var currentPackage: String? = null
        private set

    /**
     * Engine scope. The exception handler is load-bearing: an uncaught
     * exception in any engine coroutine would crash the process, and
     * Android responds by disabling the accessibility service (the user
     * then has to re-enable it by hand — the vivo "service stopped by
     * itself" failure). Nothing may throw out of this scope.
     */
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, _ -> }
    )
    private var job: kotlinx.coroutines.Job? = null
    private var listener: Listener? = null
    private var turbo = false

    /** Set when the service is lost mid-run and does not rebind in time. */
    @Volatile
    private var serviceLostAbort = false

    private var stage = Stage.IDLE
    private var targetPkg = ""
    private var targetLabel = ""
    private var attemptSignal: CompletableDeferred<AttemptSignal>? = null
    private var clearCacheClicked = false
    private var scrollTries = 0
    private var lastContentEventHandledMs = 0L
    private var lastScrollTimeMs = 0L
    private var appInfoEvidenceSinceMs = 0L
    /**
     * Epoch gate separating attempts: async work (clicks, watchdogs,
     * pollers) captures its attempt epoch and must not click or complete a
     * signal once a newer attempt has begun. See [AttemptGate].
     */
    private val attemptGate = AttemptGate()
    /** Single-action guards so event + poller can't both click one attempt. */
    private var appInfoActionStarted = false
    private var clearCacheActionStarted = false
    private var dialogActionStarted = false
    /**
     * Window ids handled by the previous attempt. The next package's App
     * info may reuse the same Settings window; events from it are only
     * trusted once the target app's label is visible (otherwise it is
     * still the previous app's screen and clicking would act on it).
     */
    private var staleWindowIds: Set<Int> = emptySet()
    /**
     * Completed by [onServiceRebound] when the accessibility service comes
     * back after [onServiceUnbound] parked the current attempt with
     * [AttemptSignal.SERVICE_LOST]. Null when no rebind is being awaited.
     */
    @Volatile
    private var rebindSignal: CompletableDeferred<Unit>? = null

    private val handledWindowIds = mutableSetOf<Int>()
    /** Per-run app-label cache (PackageManager IPC per lookup otherwise). */
    private val labelCache = mutableMapOf<String, String>()
    private val settingsTextCache = mutableMapOf<String, Set<String>>()
    private val cacheStats = CacheStats(appContext)
    /**
     * Watchdog that bounds how long we wait for the Clear-cache button to
     * appear on the Storage screen. The screen populates asynchronously,
     * so the button is often absent from the first window event.
     */
    private var storageWatchdog: kotlinx.coroutines.Job? = null
    /**
     * Watchdog for "the Storage click succeeded but the Storage screen
     * never appeared". Phone logs show this happening (click result=true,
     * then silence): without a bound the engine sits in WAIT_STORAGE until
     * the 30 s package timeout and the user has to intervene manually.
     */
    private var storageOpenWatchdog: kotlinx.coroutines.Job? = null
    private var storageClickTime = 0L
    private var storageScreenSeen = false
    /** Poller for the App info screen (events are unreliable on vivo). */
    private var appInfoPollJob: kotlinx.coroutines.Job? = null
    /** Poller for the Clear-cache button on the Storage screen. */
    private var storagePollJob: kotlinx.coroutines.Job? = null
    // MIUI detection mirrors the reference: the
    // `ro.miui.ui.version.name` system property, not the manufacturer.
    private val miui: Boolean = detectMiui()

    private fun detectMiui(): Boolean {
        return try {
            val cls = Class.forName("android.os.SystemProperties")
            val method = cls.getMethod("get", String::class.java)
            val raw = method.invoke(cls, "ro.miui.ui.version.name")
            val value = raw as? String
            value != null && value.isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------ run

    /**
     * Starts a run. Returns false (and reports the failure through
     * [listener]) when the accessibility service is not connected, so the
     * caller can tell the user what to do instead of hanging on a dead run.
     */
    fun start(packages: List<String>, turbo: Boolean, listener: Listener): Boolean {
        if (running) {
            // Never silently drop a new request or swap listeners mid-run:
            // the caller must wait for (or cancel) the current run.
            return false
        }
        val service = CacheAccessService.instance
        if (service == null) {
            // Enabled but not connected (or disabled): fail fast with the
            // service-lost flag so the UI shows the re-enable banner
            // instead of hanging on a dead run.
            listener.onFinished(
                RunResult(
                    emptyList(), packages.distinct(), emptyList(),
                    serviceLost = true
                )
            )
            return false
        }
        this.listener = listener
        this.turbo = turbo
        serviceLostAbort = false
        running = true
        handledWindowIds.clear()
        settingsTextCache.clear()
        labelCache.clear()
        stage = Stage.IDLE
        val queue = packages.distinct()
        job = scope.launch {
            try {
                runQueue(queue)
            } finally {
                finish()
            }
        }
        return true
    }

    fun cancel() {
        running = false
        // Invalidate the attempt epoch first so any in-flight click /
        // watchdog / poller that wakes up before cancellation lands sees
        // itself as stale and does not tap or complete a signal.
        attemptGate.invalidate()
        try {
            job?.cancel()
        } catch (_: Exception) {
        }
    }

    /**
     * Launches attempt-scoped work as a child of the run job, so cancelling
     * the run (or the run finishing) cancels in-flight clicks, watchdogs
     * and pollers with it — previously they were independent scope
     * coroutines that kept tapping Settings after the user cancelled.
     */
    private fun launchAttempt(
        epoch: Int,
        block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit
    ): kotlinx.coroutines.Job {
        val parent = job
        val guarded: suspend kotlinx.coroutines.CoroutineScope.() -> Unit = {
            if (attemptGate.isCurrent(epoch)) {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Attempt work must never crash the process (Android
                    // disables the accessibility service on crash). The
                    // attempt watchdog bounds the package either way.
                }
            }
        }
        return if (parent != null) scope.launch(parent) { guarded() }
        else scope.launch { guarded() }
    }

    /** True while [epoch] is the live attempt and its signal is pending. */
    private fun isCurrentAttempt(epoch: Int): Boolean =
        running && attemptGate.isCurrent(epoch) &&
            attemptSignal?.isCompleted != true

    private fun cancelAttemptJobs() {
        storageWatchdog?.cancel(); storageWatchdog = null
        storageOpenWatchdog?.cancel(); storageOpenWatchdog = null
        storagePollJob?.cancel(); storagePollJob = null
        appInfoPollJob?.cancel(); appInfoPollJob = null
    }

    private suspend fun runQueue(queue: List<String>) {
        val t0 = System.currentTimeMillis()
        val cleaned = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val cacheBefore = mutableMapOf<String, Long>()
        // Overlap stats measurement with navigation: the next package's
        // "before" size is measured while the current one cleans. It is
        // still measured before that package's own clear, so the freed
        // delta stays honest (cache written in between only makes the
        // reported freed amount conservative, never inflated).
        var nextBefore: kotlinx.coroutines.Deferred<Long>? = null
        try {
            for ((index, pkg) in queue.withIndex()) {
                if (!running) break
                targetPkg = pkg
                currentPackage = pkg
                listener?.onProgress(index, queue.size, pkg)
                val prefetched = nextBefore
                nextBefore = null
                cacheBefore[pkg] = try {
                    prefetched?.await()
                        ?: withContext(Dispatchers.IO) { cacheStats.cacheBytes(pkg) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    0L
                }
                if (index + 1 < queue.size) {
                    val nextPkg = queue[index + 1]
                    nextBefore = scope.async(Dispatchers.IO) {
                        try {
                            cacheStats.cacheBytes(nextPkg)
                        } catch (_: Exception) {
                            0L
                        }
                    }
                }
                when (cleanOnePackage(pkg)) {
                    PackageOutcome.CLEANED -> cleaned += pkg
                    PackageOutcome.SKIPPED -> skipped += pkg
                    PackageOutcome.FAILED -> failed += pkg
                }
                currentPackage = null
                if (serviceLostAbort) {
                    // Service died and did not rebind: abort gracefully
                    // instead of burning a timeout per remaining package.
                    // Unattempted packages count as failed so the summary
                    // sums to the queue; the UI shows the re-enable banner.
                    failed += queue.subList(index + 1, queue.size)
                    break
                }
                if (running && index < queue.size - 1) {
                    val delayMs = AutomationPolicy.interDelayMs(turbo)
                    if (delayMs > 0) delay(delayMs)
                }
            }
        } catch (e: CancellationException) {
            nextBefore?.cancel()
            throw e
        } catch (_: Exception) {
            // Never crash the process (Android disables the accessibility
            // service on crash): report what completed, fail the rest.
            val done = cleaned.size + failed.size + skipped.size
            if (done < queue.size) {
                failed += queue.subList(done, queue.size)
            }
        } finally {
            nextBefore?.cancel()
        }
        listener?.onProgress(queue.size, queue.size, null)
        // Freed space: per cleaned package, before minus after (clamped).
        var freed = 0L
        if (cleaned.isNotEmpty()) {
            // Brief settle so StorageStats reflects the last clear before
            // measuring "after" (stats can lag the deletion slightly).
            delay(if (turbo) 250 else 400)
            // After-sizes measured in parallel (one binder call each).
            val after = try {
                withContext(Dispatchers.IO) {
                    coroutineScope {
                        cleaned.map { pkg ->
                            async { pkg to cacheStats.cacheBytes(pkg) }
                        }.awaitAll().toMap()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyMap()
            }
            freed = CacheFreedCalculator.freedBytes(cleaned, cacheBefore, after)
        }
        val durationMs = System.currentTimeMillis() - t0
        listener?.onFinished(
            RunResult(
                cleaned, failed, skipped, freed, durationMs,
                serviceLost = serviceLostAbort
            )
        )
    }

    private fun finish() {
        running = false
        attemptGate.invalidate()
        currentPackage = null
        stage = Stage.IDLE
        attemptSignal = null
        rebindSignal = null
        cancelAttemptJobs()
    }

    /**
     * Called by [CacheAccessService.onUnbind] on the main thread. If a
     * package attempt is in flight, park it with [AttemptSignal.SERVICE_LOST]
     * so [cleanOnePackage] can wait for the rebind instead of burning the
     * per-package watchdog on a dead service (vivo battery management tears
     * the service down ~0.1 s after App info opens).
     */
    fun onServiceUnbound() {
        try {
            val s = attemptSignal
            if (!running || s == null || s.isCompleted) return
            rebindSignal = CompletableDeferred()
            s.complete(AttemptSignal.SERVICE_LOST)
        } catch (_: Exception) {
        }
    }

    /** Called by [CacheAccessService.onServiceConnected] on the main thread. */
    fun onServiceRebound() {
        try {
            val rs = rebindSignal
            if (rs != null && !rs.isCompleted) {
                rs.complete(Unit)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Bounded wait for the accessibility service to rebind after a loss.
     * Returns true if it came back (caller retries the package), false if
     * the wait timed out — the run then aborts gracefully with
     * [RunResult.serviceLost] instead of timing out package by package.
     */
    private suspend fun waitForRebind(): Boolean {
        // The service may already be back (fast rebind raced us here).
        if (CacheAccessService.instance != null) return true
        val rs = rebindSignal ?: CompletableDeferred<Unit>().also { rebindSignal = it }
        val rebound = try {
            // Slice the wait and re-check the instance: a rebind that
            // raced the deferred creation above must not cost the full
            // timeout.
            val deadline = SystemClock.uptimeMillis() + REBIND_WAIT_MS
            var back = false
            while (!back && SystemClock.uptimeMillis() < deadline) {
                back = try {
                    withTimeout(500) { rs.await() }
                    true
                } catch (_: TimeoutCancellationException) {
                    CacheAccessService.instance != null
                }
            }
            back
        } catch (e: CancellationException) {
            // Run was cancelled while waiting — propagate, don't
            // silently fail the package.
            throw e
        } catch (_: Exception) {
            false
        }
        rebindSignal = null
        return rebound
    }

    // ------------------------------------------------------------ one package

    private suspend fun cleanOnePackage(pkg: String): PackageOutcome {
        var retried = false
        targetLabel = appLabel(pkg)
        while (true) {
            if (!running) return PackageOutcome.FAILED
            val epoch = attemptGate.begin()
            stage = Stage.WAIT_APP_INFO
            clearCacheClicked = false
            scrollTries = 0
            lastScrollTimeMs = 0L
            appInfoEvidenceSinceMs = 0L
            storageScreenSeen = false
            appInfoActionStarted = false
            clearCacheActionStarted = false
            dialogActionStarted = false
            storageClickTime = 0L
            cancelAttemptJobs()
            // Windows handled by the previous attempt are stale: the same
            // Settings window may be reused for this package, so its events
            // are only trusted once this app's label is visible (see
            // onAccessibilityEvent). Clearing the handled set here also
            // fixes the opposite bug — a reused window id staying
            // suppressed for the whole next package.
            staleWindowIds = handledWindowIds.toSet()
            handledWindowIds.clear()
            attemptSignal = CompletableDeferred()
            if (CacheAccessService.instance == null) {
                // Service died between packages (or never rebound after a
                // previous loss): bounded rebind wait, then abort the run
                // gracefully — never open App info through the background
                // app context and burn a watchdog per package.
                if (waitForRebind()) {
                    retried = true
                    handledWindowIds.clear()
                    continue
                }
                serviceLostAbort = true
                return PackageOutcome.FAILED
            }
            openAppDetails(pkg, epoch)
            startAppInfoPolling(epoch)
            val signal = try {
                withTimeout(AutomationPolicy.packageTimeoutMs(turbo)) {
                    attemptSignal!!.await()
                }
            } catch (_: TimeoutCancellationException) {
                AttemptSignal.TIMEOUT
            } catch (e: CancellationException) {
                // Run cancelled: propagate instead of swallowing it as a
                // package failure (structured concurrency; the service's
                // cancel path owns the UI state from here).
                throw e
            }
            // Attempt decided: stop its pollers/watchdogs so they cannot
            // act on the retry / next package.
            cancelAttemptJobs()
            if (signal == AttemptSignal.SERVICE_LOST) {
                // The accessibility service was torn down mid-attempt.
                // Bounded wait for the rebind (vivo logs show 6-56 s),
                // then retry this package from a clean App info open. If
                // it never comes back, abort the whole run gracefully:
                // remaining packages would each burn a watchdog on a dead
                // service, and the user needs the re-enable banner, not a
                // silent hang.
                if (waitForRebind()) {
                    retried = true
                    handledWindowIds.clear()
                    continue
                }
                serviceLostAbort = true
                return PackageOutcome.FAILED
            }
            when (val step = nextStep(signal, retried, miui)) {
                is Step.Terminal -> {
                    return step.outcome
                }
                Step.Retry -> {
                    retried = true
                    handledWindowIds.clear()
                }
            }
        }
    }

    private fun openAppDetails(pkg: String, epoch: Int) {
        // Flags mirror the reference exactly: NEW_TASK | CLEAR_TOP |
        // EXCLUDE_FROM_RECENTS | NO_HISTORY (1417707520). CLEAR_TOP is
        // essential: without it, consecutive opens for different packages
        // can reuse a stale App info screen.
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$pkg")
        ).setFlags(1417707520)
        // Mid-run our app is in the background (a Settings screen is
        // foreground). On Android 10+ a background app cannot start
        // activities; opening through the system-bound accessibility
        // service does not have this problem.
        val service = CacheAccessService.instance
        try {
            if (service != null) {
                service.startActivityForAutomation(intent)
            } else {
                appContext.startActivity(intent)
            }
        } catch (_: Exception) {
            completeAttempt(AttemptSignal.TIMEOUT, epoch)
        }
    }

    // ----------------------------------------------------------------- events

    /**
     * Called on the main thread by [CacheAccessService] for every
     * accessibility event.
     *
     * Mirrors the reference dispatcher:
     * - the tree is ALWAYS `event.source` (never `rootInActiveWindow`);
     * - the source must be a container (`childCount != 0`) with a valid
     *   window id;
     * - windows already handled (a button was found and clicked in them)
     *   are skipped via [handledWindowIds].
     */
    fun onAccessibilityEvent(event: AccessibilityEvent) {
        // Nothing may throw out of event handling: Android disables an
        // accessibility service whose callbacks crash, and the user then
        // has to re-enable it by hand.
        try {
        if (!running) return
        val type = event.eventType
        // Throttle content-changed floods: with notificationTimeout=0,
        // vivo Settings can deliver hundreds of content-changed events
        // per second (animations, storage-stats updates), each triggering
        // a full node-tree walk on the main thread. Saturating the main
        // thread risks an ANR, and Android disables accessibility
        // services that ANR — the user then finds the service removed
        // mid-run. State-changed events are never throttled; the pollers
        // cover anything a throttled content event would have shown.
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val now = SystemClock.uptimeMillis()
            if (now - lastContentEventHandledMs < CONTENT_EVENT_THROTTLE_MS) return
            lastContentEventHandledMs = now
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val eventPkg = event.packageName?.toString() ?: return
        if (!isSettingsHost(eventPkg)) return
        val epoch = attemptGate.current()
        if (!isCurrentAttempt(epoch)) return
        val eventClass = try { event.className?.toString() } catch (_: Exception) { null }
        val source: AccessibilityNodeInfo = try {
            event.source
        } catch (_: Exception) {
            null
        } ?: return
        try {
            if (source.childCount == 0) return
            val winId = source.windowId
            if (winId <= 0) return
            if (winId in handledWindowIds) return
            // A window handled by the previous attempt may still be showing
            // the previous app (or may have been reused for this one). In
            // WAIT_APP_INFO only trust it once this app's label is visible;
            // otherwise clicking could clear the previous app's cache and
            // report it as this package's result.
            if (stage == Stage.WAIT_APP_INFO && winId in staleWindowIds &&
                !targetLabelPresent(source)
            ) {
                return
            }
            when (stage) {
                Stage.WAIT_APP_INFO -> handleAppInfoWindow(source, eventPkg, epoch)
                Stage.WAIT_STORAGE -> handleStorageWindow(source, eventPkg, epoch)
                Stage.WAIT_DIALOG -> handleDialogWindow(source, epoch, eventClass)
                Stage.IDLE -> Unit
            }
        } catch (_: Exception) {
        }
        } catch (_: Exception) {
        }
    }

    /**
     * Polls the active window while waiting for App info. Window events are
     * unreliable on vivo and the first event can be a transient/loading
     * screen; polling lets the attempt proceed as soon as a recognizable
     * App info screen for the target app is actually present, instead of
     * failing STORAGE_MISSING on the first unrecognized event.
     */
    private fun startAppInfoPolling(epoch: Int) {
        if (appInfoPollJob?.isActive == true) return
        appInfoPollJob = launchAttempt(epoch) {
            var firstPoll = true
            while (isCurrentAttempt(epoch) && stage == Stage.WAIT_APP_INFO) {
                // Immediate first check (App info may already be up);
                // then poll at the mode cadence.
                if (!firstPoll) delay(AutomationPolicy.appInfoPollMs(turbo))
                firstPoll = false
                if (!isCurrentAttempt(epoch) || stage != Stage.WAIT_APP_INFO) break
                val root = activeRoot() ?: continue
                try {
                    val pkg = root.packageName?.toString() ?: ""
                    if (!isSettingsHost(pkg)) continue
                    val winId = try { root.windowId } catch (_: Exception) { -1 }
                    if (winId in handledWindowIds) continue
                    if (winId in staleWindowIds && !targetLabelPresent(root)) continue
                    handleAppInfoWindow(root, pkg, epoch)
                } catch (_: Exception) {
                } finally {
                    try { root.recycle() } catch (_: Exception) {}
                }
            }
        }
    }

    /** Current active-window root, or null. Caller recycles. */
    private suspend fun activeRoot(): AccessibilityNodeInfo? = try {
        withContext(Dispatchers.Main) {
            CacheAccessService.instance?.rootInActiveWindow
        }
    } catch (_: Exception) {
        null
    }

    // ---------------------------------------------------------- click helpers
    //
    // Robust clicking for vivo/OriginOS and other OEMs, based on research
    // of SD Maid, bmx666/android-appcachecleaner, and XCleaner:
    //
    // 1. ACTION_CLICK can return true but do nothing on vivo/OriginOS
    //    (SD Maid: "an accessibility click on these vbuttons emits
    //    TYPE_VIEW_CLICKED but never triggers the handler"). Fall back to
    //    a dispatchGesture tap at the node's center.
    // 2. ACTION_CLICK can return false on stale nodes. Retry with a fresh
    //    lookup (bmx666 doPerformClick pattern).
    // 3. After a "successful" click, verify it took effect (bmx666:
    //    if button still enabled, click again).

    /**
     * Performs a click on [node], retrying on failure and falling back to a
     * gesture tap on vivo/OriginOS where ACTION_CLICK silently fails.
     * Returns true if the click was dispatched (not a guarantee it took
     * effect).
     *
     * [refind] supplies a *fresh* node for the same control when a retry is
     * needed: retrying a stale node (the old behavior) can never succeed,
     * and gesture-tapping its old bounds can tap whatever replaced it on
     * screen. The finder must return null when the screen no longer shows
     * the expected control (e.g. the click actually navigated), in which
     * case no further click/gesture is attempted. Ownership: the caller
     * still recycles [node]; any fresh node obtained here is recycled here.
     */
    private suspend fun robustClick(
        node: AccessibilityNodeInfo,
        refind: (() -> AccessibilityNodeInfo?)? = null
    ): Boolean {
        var current = node
        var screenGone = false
        try {
            repeat(CLICK_MAX_TRIES) { attempt ->
                val result = try {
                    withContext(Dispatchers.Main) {
                        current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                } catch (_: Exception) {
                    false
                }
                if (result) {
                    if (attempt > 0) {
                    }
                    return true
                }
                if (attempt < CLICK_MAX_TRIES - 1) {
                    delay(AutomationPolicy.clickRetryMs(turbo))
                    // Refresh first; if the node went stale (or refresh is
                    // not enough), re-find the control from a fresh tree.
                    val refreshed = try { current.refresh() } catch (_: Exception) { false }
                    if (!refreshed || refind != null) {
                        val fresh = try { refind?.invoke() } catch (_: Exception) { null }
                        if (fresh != null) {
                            if (current !== node) {
                                try { current.recycle() } catch (_: Exception) {}
                            }
                            current = fresh
                        } else if (refind != null) {
                            // Expected control no longer on screen: the
                            // click may have navigated after all, or the
                            // screen changed. Never gesture-tap stale bounds.
                            screenGone = true
                            return false
                        }
                    }
                }
            }
            if (screenGone) return false
            // ACTION_CLICK failed. On vivo/OriginOS, fall back to gesture
            // tap (SD Maid's fix for the silent-click quirk).
            if (isVivo()) {
                return gestureTap(current)
            }
            return false
        } finally {
            if (current !== node) {
                try { current.recycle() } catch (_: Exception) {}
            }
        }
    }

    /**
     * Taps at the node's center using dispatchGesture. This works on
     * vivo/OriginOS where performAction(ACTION_CLICK) returns true but
     * does nothing (SD Maid OriginOS spec).
     */
    private suspend fun gestureTap(node: AccessibilityNodeInfo): Boolean {
        return try {
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            // Refuse degenerate bounds (SD Maid defense-in-depth).
            if (bounds.isEmpty() || bounds.width() < 2 || bounds.height() < 2) {
                return false
            }
            val x = bounds.centerX().toFloat()
            val y = bounds.centerY().toFloat()
            val path = android.graphics.Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(
                path, 0, 50
            )
            val gesture = GestureDescription.Builder()
                .addStroke(stroke)
                .build()
            val service = CacheAccessService.instance ?: return false
            val dispatched = withContext(Dispatchers.Main) {
                val latch = CompletableDeferred<Boolean>()
                service.dispatchGesture(gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            latch.complete(true)
                        }
                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            latch.complete(false)
                        }
                    }, null)
                try {
                    withTimeout(2000) { latch.await() }
                } catch (_: Exception) {
                    false
                }
            }
            dispatched
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns true if this is a vivo/OriginOS device where ACTION_CLICK
     * is known to silently fail (SD Maid OriginOS spec).
     */
    private fun isVivo(): Boolean {
        return try {
            val mfg = android.os.Build.MANUFACTURER ?: ""
            val brand = android.os.Build.BRAND ?: ""
            mfg.contains("vivo", ignoreCase = true) ||
                brand.contains("vivo", ignoreCase = true) ||
                brand.contains("iqoo", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    // ---------------------------------------------------------- app-info stage

    private fun handleAppInfoWindow(
        root: AccessibilityNodeInfo,
        eventPkg: String,
        epoch: Int
    ) {
        if (stage != Stage.WAIT_APP_INFO || !isCurrentAttempt(epoch)) return
        if (appInfoActionStarted) return
        val storage = findStorageRow(root, eventPkg)
        val direct = if (storage == null) findClearCacheButton(root, eventPkg) else null
        // Screen recognition: a Settings window event is not automatically
        // this app's App info screen — it can be a loading/transient screen
        // or the previous app's Storage screen (which also has a
        // "Clear cache" button!). Only act when there is App-info evidence:
        // the Storage row itself, other App-info rows, or the target app's
        // label. Without evidence, wait (events + polling) instead of
        // clicking the wrong screen or failing STORAGE_MISSING at once.
        val evidence = storage != null || hasAppInfoEvidence(root, eventPkg) ||
            targetLabelPresent(root)
        if (!evidence) return
        // Some OEM App info screens show "Clear cache" directly: click it
        // and skip the Storage step (reference SKIP_NEXT_STEP).
        if (direct != null) {
            appInfoActionStarted = true
            markHandled(direct)
            clickClearCache(direct, eventPkg, epoch)
            return
        }
        if (storage == null) {
            // Not visible yet: the Storage row is below the fold on many
            // App-info screens. Scroll, but pace the attempts: the poller
            // fires every 50-100 ms and the list needs time to actually
            // move and re-layout. Burning all scroll tries in ~500 ms
            // (the old behavior) failed apps whose row was simply lower.
            val now = SystemClock.uptimeMillis()
            if (appInfoEvidenceSinceMs == 0L) appInfoEvidenceSinceMs = now
            if (scrollTries < MAX_SCROLLS &&
                now - lastScrollTimeMs >= SCROLL_INTERVAL_MS
            ) {
                lastScrollTimeMs = now
                // Count every attempt: on some Settings screens (AOSP SPA
                // App info for apps with an "Additional settings" row) no
                // node reports isScrollable, so ACTION_SCROLL_FORWARD
                // always returns false and the old code waited out the
                // whole package timeout, twice, per app. A gesture swipe
                // moves those lists; counting attempts bounds the wait.
                // Always gesture-swipe: on AOSP SPA App info the
                // ScrollView reports scrollable and ACTION_SCROLL_FORWARD
                // returns true but does not move the list (verified on
                // InstaBox: 14 attempts burned ~4.8 s each), so gating
                // the swipe on a false return meant it never ran.
                gestureSwipeUp(root)
                scrollTries++
                return
            }
            // Only fail on sustained evidence: App info is recognizably
            // here, we scrolled as far as we can, and the row still does
            // not exist. Otherwise keep waiting for events/polling.
            if (now - appInfoEvidenceSinceMs >= MISSING_EVIDENCE_MS &&
                scrollTries >= MAX_SCROLLS
            ) {
                completeAttempt(AttemptSignal.STORAGE_MISSING, epoch)
            }
            return
        }
        appInfoActionStarted = true
        markHandled(storage)
        try {
            if (!storage.isEnabled) {
                completeAttempt(AttemptSignal.STORAGE_MISSING, epoch)
                return
            }
            val node = storage
            launchAttempt(epoch) {
                AutomationPolicy.preClickDelayMs(turbo).let { if (it > 0) delay(it) }
                if (!isCurrentAttempt(epoch) || stage != Stage.WAIT_APP_INFO) {
                    try { node.recycle() } catch (_: Exception) {}
                    return@launchAttempt
                }
                val clickResult = try {
                    robustClick(node) { refindStorageRow(eventPkg) }
                } catch (_: Exception) {
                    false
                } finally {
                    try { node.recycle() } catch (_: Exception) {}
                }
                if (!isCurrentAttempt(epoch)) return@launchAttempt
                if (!clickResult) {
                    // The click didn't land (stale node, not yet laid out).
                    // Don't advance to WAIT_STORAGE — the Storage screen will
                    // never open. Fail this attempt with a retryable signal
                    // so the package is reopened from a clean App info.
                    completeAttempt(AttemptSignal.STORAGE_MISSING, epoch)
                    return@launchAttempt
                }
                // Fire-and-forget like the reference: the Storage screen's
                // own window-state-changed event drives the next stage.
                // The storage-open watchdog (below) catches the case where
                // the click "succeeded" but the screen never appears.
                storageClickTime = SystemClock.uptimeMillis()
                storageScreenSeen = false
                advanceStage(Stage.WAIT_STORAGE)
                startStorageOpenWatchdog(epoch)
                // Poll too: content-changed events are unreliable on vivo,
                // and the Storage screen may already be present.
                startStoragePolling(epoch)
            }
        } catch (_: Exception) {
            try { storage.recycle() } catch (_: Exception) {}
        }
    }

    /**
     * Fresh Storage row for click retries, or null when the active screen
     * is no longer App info (e.g. the first click actually navigated to
     * Storage, where a "Storage" substring search could hit the
     * "Clear storage" button — clearing data instead of cache).
     */
    private fun refindStorageRow(eventPkg: String): AccessibilityNodeInfo? {
        val root = freshRootSync() ?: return null
        try {
            val pkg = root.packageName?.toString() ?: ""
            if (!isSettingsHost(pkg)) return null
            if (hasStorageEvidence(root, pkg)) return null
            if (!hasAppInfoEvidence(root, pkg) && !targetLabelPresent(root)) return null
            return findStorageRow(root, eventPkg)
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    /** Active-window root from the main thread (non-suspend). Caller recycles. */
    private fun freshRootSync(): AccessibilityNodeInfo? = try {
        CacheAccessService.instance?.rootInActiveWindow
    } catch (_: Exception) {
        null
    }

    // ---------------------------------------------------------- storage stage

    private fun handleStorageWindow(
        root: AccessibilityNodeInfo,
        eventPkg: String,
        epoch: Int
    ) {
        if (stage != Stage.WAIT_STORAGE || !isCurrentAttempt(epoch)) return
        val button = findClearCacheButton(root, eventPkg)
        // Screen recognition: any Settings event during WAIT_STORAGE is not
        // proof the Storage screen opened — App info content changes (size
        // text updating) also arrive here. Only mark the screen "seen"
        // (cancelling the open watchdog) on real Storage evidence: the
        // Clear-cache button, a Clear storage/data control, or storage
        // size labels. Polling runs either way, so a slow-populating
        // Storage screen is still found the moment its button appears.
        val evidence = button != null || hasStorageEvidence(root, eventPkg)
        if (evidence && !storageScreenSeen) {
            storageScreenSeen = true
            storageOpenWatchdog?.cancel()
            storageOpenWatchdog = null
        }
        if (button == null) {
            startStoragePolling(epoch)
            if (evidence) startStorageWatchdog(epoch)
            return
        }
        if (clearCacheActionStarted) return
        clearCacheActionStarted = true
        storageWatchdog?.cancel()
        storageWatchdog = null
        storageOpenWatchdog?.cancel()
        storageOpenWatchdog = null
        storagePollJob?.cancel()
        storagePollJob = null
        markHandled(button)
        clickClearCache(button, eventPkg, epoch)
    }

    /**
     * Aggressively polls for the Clear-cache button every 100 ms.
     * Window-content-changed events are unreliable on vivo/OriginOS —
     * polling rootInActiveWindow directly is faster and more reliable.
     * Bounded by the attempt itself: it stops when the stage changes, the
     * attempt signal completes, or the epoch goes stale (the per-package
     * watchdog bounds the total wait).
     */
    private fun startStoragePolling(epoch: Int) {
        if (storagePollJob?.isActive == true) return
        storagePollJob = launchAttempt(epoch) {
            var firstPoll = true
            while (isCurrentAttempt(epoch) && stage == Stage.WAIT_STORAGE) {
                // Immediate first check (screen may already be present),
                // then poll at the mode cadence.
                if (!firstPoll) delay(AutomationPolicy.storagePollMs(turbo))
                firstPoll = false
                if (!isCurrentAttempt(epoch) || stage != Stage.WAIT_STORAGE) break
                val root = activeRoot() ?: continue
                try {
                    val pkg = root.packageName?.toString() ?: ""
                    if (!isSettingsHost(pkg)) continue
                    val button = findClearCacheButton(root, pkg)
                    if (button != null) {
                        if (clearCacheActionStarted) {
                            try { button.recycle() } catch (_: Exception) {}
                            return@launchAttempt
                        }
                        clearCacheActionStarted = true
                        // The Storage screen is really here: cancel BOTH
                        // watchdogs. (Previously the open watchdog was left
                        // armed on this path and could press Back + complete
                        // TIMEOUT during the dialog/next package.)
                        storageScreenSeen = true
                        storageWatchdog?.cancel()
                        storageWatchdog = null
                        storageOpenWatchdog?.cancel()
                        storageOpenWatchdog = null
                        storagePollJob = null
                        markHandled(button)
                        clickClearCache(button, pkg, epoch)
                        return@launchAttempt
                    }
                    // No button yet: if this is recognizably the Storage
                    // screen, arm the settle watchdog; otherwise keep
                    // waiting under the open watchdog / package timeout.
                    if (!storageScreenSeen && hasStorageEvidence(root, pkg)) {
                        storageScreenSeen = true
                        storageOpenWatchdog?.cancel()
                        storageOpenWatchdog = null
                        startStorageWatchdog(epoch)
                    }
                } catch (_: Exception) {
                } finally {
                    try { root.recycle() } catch (_: Exception) {}
                }
            }
        }
    }

    /**
     * Bounds the wait for the Clear-cache button once the Storage screen is
     * recognizably present but its button has not appeared (stats still
     * computing). Fires CLEAR_CACHE_MISSING so the package retries.
     */
    private fun startStorageWatchdog(epoch: Int) {
        if (storageWatchdog?.isActive == true) return
        storageWatchdog = launchAttempt(epoch) {
            delay(AutomationPolicy.STORAGE_SETTLE_TIMEOUT_MS)
            if (isCurrentAttempt(epoch) && stage == Stage.WAIT_STORAGE) {
                completeAttempt(AttemptSignal.CLEAR_CACHE_MISSING, epoch)
            }
        }
    }

    /**
     * Fires if the Storage screen never appears after a successful Storage
     * click (true-but-no-op click). Re-checks the active screen first — it
     * may have arrived without an event — and only then presses back and
     * completes TIMEOUT so the package retries from a clean open. The
     * timeout stays below the per-package watchdog in both modes
     * (AutomationPolicy.storageOpenTimeoutMs).
     */
    private fun startStorageOpenWatchdog(epoch: Int) {
        storageOpenWatchdog?.cancel()
        storageOpenWatchdog = launchAttempt(epoch) {
            delay(AutomationPolicy.storageOpenTimeoutMs(turbo))
            if (!isCurrentAttempt(epoch) || stage != Stage.WAIT_STORAGE ||
                storageScreenSeen
            ) {
                return@launchAttempt
            }
            // Last-moment re-check before pressing Back on what might
            // already be the Storage screen.
            val root = activeRoot()
            if (root != null) {
                try {
                    val pkg = root.packageName?.toString() ?: ""
                    if (isSettingsHost(pkg) &&
                        (findClearCacheButton(root, pkg) != null ||
                            hasStorageEvidence(root, pkg))
                    ) {
                        storageScreenSeen = true
                        startStoragePolling(epoch)
                        return@launchAttempt
                    }
                } catch (_: Exception) {
                } finally {
                    try { root.recycle() } catch (_: Exception) {}
                }
            }
            if (!isCurrentAttempt(epoch) || stage != Stage.WAIT_STORAGE) {
                return@launchAttempt
            }
            try {
                withContext(Dispatchers.Main) {
                    CacheAccessService.instance?.performGlobalAction(
                        AccessibilityService.GLOBAL_ACTION_BACK
                    )
                }
            } catch (_: Exception) {
            }
            delay(500)
            completeAttempt(AttemptSignal.TIMEOUT, epoch)
        }
    }

    private fun clickClearCache(
        button: AccessibilityNodeInfo,
        eventPkg: String,
        epoch: Int
    ) {
        launchAttempt(epoch) {
            var node = button
            // Disabled-button handling (SD Maid 3-way logic, tightened):
            // - Clear cache disabled while Clear storage/data is enabled
            //   => sizes are computed and cache is zero => SKIPPED_CLEAN.
            // - Both disabled/absent => size calculation may still be
            //   running: wait and re-check with a FRESH button node for up
            //   to the settle timeout. If it never enables, the state is
            //   unknown — retry the package (CLEAR_CACHE_MISSING) instead
            //   of misreporting it as already clean.
            // The old code checked only the button's parent subtree (often
            // just the button itself) and gave up as "already clean" after
            // a single 1 s wait on a possibly stale node.
            val disabledDeadline =
                SystemClock.uptimeMillis() + AutomationPolicy.STORAGE_SETTLE_TIMEOUT_MS
            while (true) {
                if (!isCurrentAttempt(epoch)) {
                    try { node.recycle() } catch (_: Exception) {}
                    return@launchAttempt
                }
                val disabled = try { !node.isEnabled } catch (_: Exception) { true }
                if (!disabled) break
                val clearDataState = clearDataEnabledState(eventPkg)
                if (clearDataState == true) {
                    try { node.recycle() } catch (_: Exception) {}
                    completeAttempt(AttemptSignal.SKIPPED_CLEAN, epoch)
                    return@launchAttempt
                }
                if (SystemClock.uptimeMillis() >= disabledDeadline) {
                    try { node.recycle() } catch (_: Exception) {}
                    if (clearDataState == false) {
                        // Clear storage/data exists but is also disabled:
                        // sizes never finished computing, state unknown.
                        completeAttempt(AttemptSignal.CLEAR_CACHE_MISSING, epoch)
                    } else {
                        // No Clear storage/data control on this screen
                        // (direct-button OEM App info) and the button stayed
                        // disabled for the whole settle window: zero cache.
                        completeAttempt(AttemptSignal.SKIPPED_CLEAN, epoch)
                    }
                    return@launchAttempt
                }
                delay(AutomationPolicy.disabledRecheckMs(turbo))
                val fresh = refindClearCacheButton(eventPkg)
                if (fresh != null) {
                    try { node.recycle() } catch (_: Exception) {}
                    node = fresh
                } else {
                    try { node.refresh() } catch (_: Exception) {}
                }
            }
            AutomationPolicy.preClickDelayMs(turbo).let { if (it > 0) delay(it) }
            if (!isCurrentAttempt(epoch)) {
                try { node.recycle() } catch (_: Exception) {}
                return@launchAttempt
            }
            val clickResult = try {
                robustClick(node) { refindClearCacheButton(eventPkg) }
            } catch (_: Exception) {
                false
            }
            try { node.recycle() } catch (_: Exception) {}
            if (!isCurrentAttempt(epoch)) return@launchAttempt
            if (!clickResult) {
                completeAttempt(AttemptSignal.CLEAR_CACHE_MISSING, epoch)
                return@launchAttempt
            }
            // A confirmation dialog may or may not appear. Enter WAIT_DIALOG
            // immediately so dialog events are handled, then poll for the
            // dialog for the full policy watchdog (600 ms turbo / 2500 ms
            // normal). The old fixed 400 ms check could declare success
            // before a slow dialog appeared, leaving it unconfirmed (cache
            // not cleared) and blocking the next package.
            clearCacheClicked = true
            advanceStage(Stage.WAIT_DIALOG)
            var dialogDeadline =
                SystemClock.uptimeMillis() + AutomationPolicy.dialogWatchdogMs(turbo)
            var gestureTried = false
            var firstDialogPoll = true
            val clickAt = SystemClock.uptimeMillis()
            while (isCurrentAttempt(epoch) && stage == Stage.WAIT_DIALOG &&
                SystemClock.uptimeMillis() < dialogDeadline
            ) {
                if (!firstDialogPoll) delay(AutomationPolicy.dialogPollMs(turbo))
                firstDialogPoll = false
                if (!isCurrentAttempt(epoch) || stage != Stage.WAIT_DIALOG) break
                val dialogRoot = activeRoot()
                if (dialogRoot != null) {
                    try {
                        if (hasDeleteDataDialogText(dialogRoot)) {
                            // Wrong dialog (delete app data): never
                            // confirm it. Back out and retry the package
                            // from a clean App-info state.
                            try {
                                CacheAccessService.instance?.pressBack()
                            } catch (_: Exception) {
                            }
                            delay(400)
                            completeAttempt(
                                AttemptSignal.CLEAR_CACHE_MISSING, epoch
                            )
                            return@launchAttempt
                        }
                        val ok = findDialogOkButton(dialogRoot, null)
                        if (ok != null) {
                            if (!claimDialogAction()) {
                                try { ok.recycle() } catch (_: Exception) {}
                                return@launchAttempt
                            }
                            markHandled(ok)
                            val okClicked = try {
                                robustClick(ok) { refindDialogOkButton() }
                            } catch (_: Exception) {
                                false
                            } finally {
                                try { ok.recycle() } catch (_: Exception) {}
                            }
                            if (!isCurrentAttempt(epoch)) return@launchAttempt
                            if (okClicked) {
                                completeAttempt(AttemptSignal.CACHE_CLEARED, epoch)
                            } else {
                                // Dialog still up and OK did not land: do
                                // not report cleaned. Retry reopens App
                                // info from a clean state.
                                completeAttempt(AttemptSignal.CLEAR_CACHE_MISSING, epoch)
                            }
                            return@launchAttempt
                        }
                        // Early exit (both modes): no dialog after 300 ms
                        // and the Clear-cache button is now disabled/gone
                        // on a recognizable Storage/App-info screen means
                        // the cache is already cleared — a pending dialog
                        // would leave the button enabled behind it. This
                        // avoids paying the full dialog watchdog
                        // (600 ms turbo / 2500 ms normal) per package.
                        if (SystemClock.uptimeMillis() - clickAt >=
                                AutomationPolicy.dialogEarlyExitMs(turbo)
                            ) {
                            val pkg = dialogRoot.packageName?.toString() ?: ""
                            if (isSettingsHost(pkg) &&
                                (hasStorageEvidence(dialogRoot, pkg) ||
                                    hasAppInfoEvidence(dialogRoot, pkg) ||
                                    targetLabelPresent(dialogRoot))
                            ) {
                                val btn = findClearCacheButton(dialogRoot, pkg)
                                val done = btn == null ||
                                    try { !btn.isEnabled } catch (_: Exception) { false }
                                try { btn?.recycle() } catch (_: Exception) {}
                                if (done) {
                                    completeAttempt(AttemptSignal.CACHE_CLEARED, epoch)
                                    return@launchAttempt
                                }
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { dialogRoot.recycle() } catch (_: Exception) {}
                    }
                }
                // Post-click verification (vivo true-but-no-op): 400/500 ms
                // after the click, if no dialog appeared and a fresh
                // Clear-cache button is still enabled, the click did not
                // take effect — gesture-tap the fresh button once, then
                // keep polling for the dialog. Checking the dialog first
                // matters: tapping button bounds behind a dialog could
                // hit the dialog instead.
                if (!gestureTried && isVivo() &&
                    SystemClock.uptimeMillis() - clickAt >=
                    AutomationPolicy.gestureVerifyMs(turbo)
                ) {
                    gestureTried = true
                    val freshButton = refindClearCacheButton(eventPkg)
                    val stillEnabled = try {
                        freshButton?.isEnabled == true
                    } catch (_: Exception) {
                        false
                    }
                    if (freshButton != null && stillEnabled) {
                        markHandled(freshButton)
                        val tapped = try {
                            gestureTap(freshButton)
                        } catch (_: Exception) {
                            false
                        }
                        // Give a dialog triggered by the gesture a bounded
                        // window (early exit above usually ends sooner).
                        dialogDeadline = maxOf(
                            dialogDeadline,
                            SystemClock.uptimeMillis() + 600
                        )
                    } else {
                    }
                    try { freshButton?.recycle() } catch (_: Exception) {}
                }
            }
            if (isCurrentAttempt(epoch) && stage == Stage.WAIT_DIALOG) {
                completeAttempt(AttemptSignal.CACHE_CLEARED, epoch)
            }
        }
    }

    /** Claims the single dialog-OK action for this attempt. */
    private fun claimDialogAction(): Boolean {
        if (dialogActionStarted) return false
        dialogActionStarted = true
        return true
    }

    /**
     * Fresh Clear-cache button for retries/verification, or null when a
     * confirmation dialog is present (tapping then could hit the dialog)
     * or the button is no longer on screen.
     */
    private fun refindClearCacheButton(eventPkg: String): AccessibilityNodeInfo? {
        val root = freshRootSync() ?: return null
        try {
            val pkg = root.packageName?.toString() ?: ""
            if (!isSettingsHost(pkg)) return null
            if (findDialogOkButton(root, null) != null) return null
            return findClearCacheButton(root, eventPkg)
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    /** Fresh dialog OK button for click retries, or null if no dialog. */
    private fun refindDialogOkButton(): AccessibilityNodeInfo? {
        val root = freshRootSync() ?: return null
        try {
            return findDialogOkButton(root, null)
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    /**
     * Clear storage/data control state on the active screen:
     * true = present and enabled (sizes computed, so a disabled
     * Clear-cache button really means zero cache), false = present but
     * disabled (size calculation still running), null = absent (e.g.
     * direct-button OEM App info screens).
     */
    private fun clearDataEnabledState(eventPkg: String): Boolean? {
        val root = freshRootSync() ?: return null
        try {
            val pkg = root.packageName?.toString() ?: ""
            if (!isSettingsHost(pkg)) return null
            val clearData = findClearDataButton(root, eventPkg) ?: return null
            val enabled = try { clearData.isEnabled } catch (_: Exception) { false }
            try { clearData.recycle() } catch (_: Exception) {}
            return enabled
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    // ----------------------------------------------------------- dialog stage

    private fun handleDialogWindow(
        root: AccessibilityNodeInfo,
        epoch: Int,
        eventClass: String?
    ) {
        if (stage != Stage.WAIT_DIALOG || !clearCacheClicked) return
        if (!isCurrentAttempt(epoch)) return
        val ok = findDialogOkButton(root, eventClass) ?: return
        if (!claimDialogAction()) {
            try { ok.recycle() } catch (_: Exception) {}
            return
        }
        markHandled(ok)
        stage = Stage.IDLE
        launchAttempt(epoch) {
            AutomationPolicy.preClickDelayMs(turbo).let { if (it > 0) delay(it) }
            if (!isCurrentAttempt(epoch)) {
                try { ok.recycle() } catch (_: Exception) {}
                return@launchAttempt
            }
            val okClicked = try {
                robustClick(ok) { refindDialogOkButton() }
            } catch (_: Exception) {
                false
            } finally {
                try { ok.recycle() } catch (_: Exception) {}
            }
            if (!isCurrentAttempt(epoch)) return@launchAttempt
            // Only report cleaned when the confirmation actually landed;
            // a failed OK leaves the dialog up and the cache uncleared.
            completeAttempt(
                if (okClicked) AttemptSignal.CACHE_CLEARED
                else AttemptSignal.CLEAR_CACHE_MISSING,
                epoch
            )
        }
    }

    /**
     * Completes the attempt signal, but only for the live attempt epoch:
     * stale work from a timed-out/cancelled attempt must never complete
     * the next package's signal.
     */
    private fun completeAttempt(signal: AttemptSignal, epoch: Int) {
        if (!attemptGate.isCurrent(epoch)) return
        val s = attemptSignal ?: return
        if (!s.isCompleted) s.complete(signal)
    }

    private fun markHandled(node: AccessibilityNodeInfo) {
        try {
            handledWindowIds.add(node.windowId)
        } catch (_: Exception) {
        }
    }

    /**
     * Move to the next stage. The handled-window set is cleared because the
     * next screen may legitimately live in the SAME window (e.g. the Storage
     * screen as a fragment inside the App info window on some OEM skins);
     * keeping the old window id suppressed would make the engine ignore the
     * new screen and time out. Within a stage, markHandled() plus the
     * single-action guards still prevent double-clicking the same row.
     * Storage watchdogs/pollers are cancelled on leaving WAIT_STORAGE, and
     * the App-info poller on leaving WAIT_APP_INFO.
     */
    private fun advanceStage(next: Stage) {
        if (stage == Stage.WAIT_APP_INFO && next != Stage.WAIT_APP_INFO) {
            appInfoPollJob?.cancel()
            appInfoPollJob = null
        }
        if (stage == Stage.WAIT_STORAGE && next != Stage.WAIT_STORAGE) {
            storageWatchdog?.cancel()
            storageWatchdog = null
            storageOpenWatchdog?.cancel()
            storageOpenWatchdog = null
            storagePollJob?.cancel()
            storagePollJob = null
        }
        stage = next
        handledWindowIds.clear()
    }

    private fun tryScrollForward(root: AccessibilityNodeInfo): Boolean {
        // Try every scrollable node, not just the first: the first
        // scrollable in tree order may be a header/carousel that cannot
        // scroll forward, while the App-info list below it can.
        // Node visits are capped: this runs on the main thread inside an
        // accessibility callback, and an ANR gets the service killed.
        val deque = ArrayDeque<AccessibilityNodeInfo>()
        deque.add(root)
        var visited = 0
        while (deque.isNotEmpty() && visited < MAX_NODES_VISITED) {
            visited++
            val n = deque.removeFirst()
            try {
                if (n.isScrollable) {
                    val scrolled = try {
                        n.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    } catch (_: Exception) {
                        false
                    }
                    if (scrolled) return true
                }
                for (i in 0 until n.childCount) {
                    try { n.getChild(i)?.let { deque.add(it) } } catch (_: Exception) {}
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    /**
     * Swipe up over the window as a scroll fallback for lists that do
     * not expose a scrollable accessibility node. Fire-and-forget: the
     * poller re-checks for the Storage row after the list settles.
     */
    private fun gestureSwipeUp(root: AccessibilityNodeInfo) {
        try {
            val bounds = android.graphics.Rect()
            root.getBoundsInScreen(bounds)
            if (bounds.isEmpty() || bounds.width() < 50 || bounds.height() < 200) return
            val x = bounds.centerX().toFloat()
            val yFrom = bounds.top + bounds.height() * 0.82f
            val yTo = bounds.top + bounds.height() * 0.22f
            val path = android.graphics.Path().apply {
                moveTo(x, yFrom)
                lineTo(x, yTo)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 320))
                .build()
            CacheAccessService.instance?.dispatchGesture(gesture, null, null)
        } catch (_: Exception) {
        }
    }

    // -------------------------------------------------------------- node find
    //
    // Matching is rank-based (NodeMatchers.matchScore): exact label beats
    // starts-with beats contains, shorter beats longer. The old
    // first-substring-match in tree order could pick a summary line or the
    // "Clear storage" button when searching for "Storage".
    //
    // These deliberately do NOT recycle the nodes they walk (except roots
    // obtained solely for a search, recycled by their callers). Buttons
    // found here are clicked after a short delay, so the search tree must
    // stay valid until the click lands; recycling it first would be a
    // use-after-recycle bug. Only the button actually clicked is recycled,
    // after performAction() returns.

    private fun findStorageRow(
        root: AccessibilityNodeInfo,
        eventPkg: String
    ): AccessibilityNodeInfo? = findBestClickable(
        root,
        localizedSettingsTexts(eventPkg, STORAGE_RES_NAMES) + STORAGE_EN_FALLBACK,
        // Never land on "Clear storage"/"Clear data" while looking for
        // the Storage row: on the Storage screen that button contains
        // "storage" and tapping it opens the delete-data dialog.
        exclude = localizedSettingsTexts(eventPkg, CLEAR_DATA_RES_NAMES) +
            CLEAR_DATA_EN_FALLBACK
    )

    private fun findClearCacheButton(
        root: AccessibilityNodeInfo,
        eventPkg: String
    ): AccessibilityNodeInfo? = findBestClickable(
        root,
        localizedSettingsTexts(eventPkg, CLEAR_CACHE_RES_NAMES) + CLEAR_CACHE_EN_FALLBACK,
        exclude = localizedSettingsTexts(eventPkg, CLEAR_DATA_RES_NAMES) +
            CLEAR_DATA_EN_FALLBACK
    )

    private fun findClearDataButton(
        root: AccessibilityNodeInfo,
        eventPkg: String
    ): AccessibilityNodeInfo? = findBestClickable(
        root,
        localizedSettingsTexts(eventPkg, CLEAR_DATA_RES_NAMES) + CLEAR_DATA_EN_FALLBACK
    )

    /**
     * Dialog positive button. The button1 view id is conclusive. A bare
     * "OK"/"Yes" text match is only trusted with dialog evidence — a
     * dialog window class, or cache-related text on screen — because
     * substring/exact OK labels can exist on ordinary Settings screens and
     * clicking one would be a wrong tap. Text matching is exact-only
     * (NodeMatchers.isConfirmText), never substring ("Bookmarks" contains
     * "ok").
     */
    private fun findDialogOkButton(
        root: AccessibilityNodeInfo,
        eventClass: String?
    ): AccessibilityNodeInfo? {
        // A delete-data dialog ("Delete app data?" / DELETE) must never
        // be confirmed: its positive button is also android:id/button1.
        // Refuse outright; the caller backs out and retries the package.
        if (hasDeleteDataDialogText(root)) return null
        // button1 alone is not proof this is a clear-cache dialog (any
        // AlertDialog has one). Require cache-related dialog text too.
        if (hasCacheDialogText(root)) {
            for (id in DIALOG_OK_VIEW_IDS) {
                findClickableByViewId(root, id)?.let { return it }
            }
        }
        val dialogClass = eventClass?.contains("Dialog", ignoreCase = true) == true
        if (!dialogClass && !hasCacheDialogText(root)) return null
        val confirmTexts = mutableSetOf<String>()
        for (resId in intArrayOf(android.R.string.ok, android.R.string.yes)) {
            try { appContext.getString(resId) } catch (_: Exception) { null }
                ?.let { confirmTexts += it }
        }
        confirmTexts += listOf("OK", "Yes", "Confirm")
        for ((node, text, desc) in labeledNodes(root)) {
            if (NodeMatchers.isConfirmText(text) ||
                NodeMatchers.isConfirmText(desc) ||
                confirmTexts.any {
                    NodeMatchers.textMatchRank(text, it) == 0 ||
                        NodeMatchers.textMatchRank(desc, it) == 0
                }
            ) {
                node.clickableAncestor()?.let { return it }
            }
        }
        return null
    }

    /**
     * Text indicating a delete-app-data confirmation. Such a dialog is
     * never confirmed by this engine under any circumstances.
     */
    private fun hasDeleteDataDialogText(root: AccessibilityNodeInfo): Boolean {
        for ((_, text, desc) in labeledNodes(root)) {
            if (NodeMatchers.isDeleteDataDialogText(text) ||
                NodeMatchers.isDeleteDataDialogText(desc)
            ) return true
        }
        return false
    }

    /** Cache-related text suggesting a clear-cache confirmation dialog. */
    private fun hasCacheDialogText(root: AccessibilityNodeInfo): Boolean {
        for ((_, text, desc) in labeledNodes(root)) {
            val t = (text ?: "") + " " + (desc ?: "")
            if (t.contains("cache", ignoreCase = true)) return true
        }
        return false
    }

    /** App-info screen evidence: rows that only exist on App info. */
    private fun hasAppInfoEvidence(root: AccessibilityNodeInfo, eventPkg: String): Boolean =
        hasAnyLabel(
            root,
            localizedSettingsTexts(eventPkg, APP_INFO_EVIDENCE_RES_NAMES) +
                APP_INFO_EVIDENCE_EN
        )

    /**
     * Storage screen evidence: Clear storage/data control or storage size
     * labels. Deliberately excludes a bare "Cache" label — App info's
     * "Storage & cache" row contains it, which would falsely mark the
     * Storage screen as seen while still on App info.
     */
    private fun hasStorageEvidence(root: AccessibilityNodeInfo, eventPkg: String): Boolean =
        hasAnyLabel(
            root,
            localizedSettingsTexts(eventPkg, CLEAR_DATA_RES_NAMES) +
                CLEAR_DATA_EN_FALLBACK + STORAGE_EVIDENCE_EN
        )

    /** True when the target app's exact label is visible on this screen. */
    private fun targetLabelPresent(root: AccessibilityNodeInfo): Boolean {
        if (targetLabel.isEmpty()) return false
        for ((_, text, desc) in labeledNodes(root)) {
            if (NodeMatchers.textMatchRank(text, targetLabel) == 0 ||
                NodeMatchers.textMatchRank(desc, targetLabel) == 0
            ) {
                return true
            }
        }
        return false
    }

    private fun hasAnyLabel(root: AccessibilityNodeInfo, targets: Collection<String>): Boolean {
        if (targets.isEmpty()) return false
        for ((_, text, desc) in labeledNodes(root)) {
            for (target in targets) {
                if (NodeMatchers.textMatchRank(text, target) >= 0 ||
                    NodeMatchers.textMatchRank(desc, target) >= 0
                ) {
                    return true
                }
            }
        }
        return false
    }

    private data class LabeledNode(
        val node: AccessibilityNodeInfo,
        val text: String?,
        val desc: String?
    )

    /** All nodes in the tree carrying text or a content description. */
    private fun labeledNodes(root: AccessibilityNodeInfo): List<LabeledNode> {
        // Capped BFS (see MAX_NODES_VISITED): Settings screens are far
        // below the cap; a pathological tree must not ANR the service.
        val out = ArrayList<LabeledNode>()
        val deque = ArrayDeque<AccessibilityNodeInfo>()
        deque.add(root)
        var visited = 0
        while (deque.isNotEmpty() && visited < MAX_NODES_VISITED) {
            visited++
            val n = deque.removeFirst()
            try {
                val text = n.text?.toString()
                val desc = n.contentDescription?.toString()
                if (!text.isNullOrEmpty() || !desc.isNullOrEmpty()) {
                    out += LabeledNode(n, text, desc)
                }
                for (i in 0 until n.childCount) {
                    try { n.getChild(i)?.let { deque.add(it) } } catch (_: Exception) {}
                }
            } catch (_: Exception) {
            }
        }
        return out
    }

    /**
     * Best clickable control matching any of [targets] by label rank
     * (exact > starts-with > contains, shorter first), checking both text
     * and contentDescription (vivo/OriginOS puts labels in the latter).
     * Returns the clickable ancestor of the best-labeled node that has one.
     */
    private fun findBestClickable(
        root: AccessibilityNodeInfo,
        targets: Collection<String>,
        exclude: Collection<String> = emptyList()
    ): AccessibilityNodeInfo? {
        if (targets.isEmpty()) return null
        val candidates = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        for ((node, text, desc) in labeledNodes(root)) {
            // Hard exclusion: a node whose label exactly matches an
            // excluded control (e.g. "Clear storage") is never a
            // candidate, however well it matches the target.
            if (NodeMatchers.isExcludedLabel(text, desc, exclude)) continue
            var best = Int.MAX_VALUE
            for (target in targets) {
                best = minOf(
                    best,
                    NodeMatchers.matchScore(text, target),
                    NodeMatchers.matchScore(desc, target)
                )
            }
            if (best != Int.MAX_VALUE) candidates += best to node
        }
        candidates.sortBy { it.first }
        for ((_, node) in candidates) {
            try {
                if (node.isClickable) return node
                node.clickableAncestor()?.let { return it }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun findClickableByViewId(
        root: AccessibilityNodeInfo,
        fullId: String
    ): AccessibilityNodeInfo? {
        val nodes = try {
            root.findAccessibilityNodeInfosByViewId(fullId)
        } catch (_: Exception) {
            emptyList()
        }
        for (n in nodes) {
            try {
                if (n.isClickable) return n
                val ancestor = n.clickableAncestor()
                if (ancestor != null) return ancestor
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun AccessibilityNodeInfo.clickableAncestor(): AccessibilityNodeInfo? {
        var p: AccessibilityNodeInfo? = this
        return try {
            while (p != null && !p.isClickable) p = p.parent
            p
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------ localized strings

    /**
     * The localized Settings strings for the given resource names, resolved
     * from the Settings package that raised the event — exactly like the
     * reference. Cached per run.
     */
    private fun localizedSettingsTexts(
        eventPkg: String,
        resNames: Array<String>
    ): Set<String> {
        val key = eventPkg + "|" + resNames.joinToString(",")
        return settingsTextCache.getOrPut(key) {
            val out = mutableSetOf<String>()
            try {
                val res = appContext.packageManager.getResourcesForApplication(eventPkg)
                for (name in resNames) {
                    val id = res.getIdentifier(name, "string", eventPkg)
                    if (id != 0) {
                        try { out += res.getString(id) } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            }
            out
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun isSettingsHost(pkg: String): Boolean =
        pkg == "com.android.settings" || pkg == "com.miui.securitycenter"

    private fun appLabel(pkg: String): String = labelCache.getOrPut(pkg) {
        try {
            val ai = appContext.packageManager.getApplicationInfo(pkg, 0)
            appContext.packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    companion object {
        /**
         * How long to wait for the accessibility service to rebind after a
         * mid-run unbind. Phone logs show vivo rebinds in 6-56 s; 60 s
         * covers the observed range without hanging forever.
         */
        private const val REBIND_WAIT_MS = 60000L

        /** Settings string resource names for the "Storage" row. */
        private val STORAGE_RES_NAMES = arrayOf(
            "app_manager_menu_clear_data", // MIUI App info row
            "storage_settings_for_app",    // AOSP variants
            "storage_settings",
            "storage_use"
        )
        // English fallbacks. "Internal storage" is what vivo/OriginOS shows
        // (SD Maid issue #4487, confirmed on vivo devices) — this was the
        // X STORAGE_MISSING failure: we searched for "Storage" but the row
        // read "Internal storage".
        private val STORAGE_EN_FALLBACK = arrayOf(
            "Storage & cache",
            "Storage and cache",
            "Storage",
            "Internal storage",
            "Storage usage"
        )

        /** Settings string resource names for the "Clear cache" button. */
        private val CLEAR_CACHE_RES_NAMES = arrayOf(
            "clear_cache_btn_text",
            "app_manager_clear_cache"
        )
        private val CLEAR_CACHE_EN_FALLBACK = arrayOf("Clear cache")

        /** Settings string resource names for the "Clear storage/data" button. */
        private val CLEAR_DATA_RES_NAMES = arrayOf(
            "clear_user_data_text",
            "clear_data_btn_text",
            "app_manager_clear_data"
        )
        private val CLEAR_DATA_EN_FALLBACK = arrayOf("Clear storage", "Clear data")

        /**
         * App-info-only rows used as screen-recognition evidence. Resource
         * names that don't exist on a given OEM resolve to nothing and are
         * harmless; English fallbacks cover AOSP/vivo.
         */
        private val APP_INFO_EVIDENCE_RES_NAMES = arrayOf(
            "force_stop",
            "uninstall_text",
            "app_notifications_title",
            "notification_title",
            "permissions_title",
            "app_permission_title"
        )
        private val APP_INFO_EVIDENCE_EN = arrayOf(
            "Force stop",
            "Uninstall",
            "Notifications",
            "Permissions",
            "Open by default",
            "Mobile data & Wi-Fi"
        )

        /** Storage-screen size labels (evidence the Storage screen is up). */
        private val STORAGE_EVIDENCE_EN = arrayOf(
            "User data",
            "App size",
            "Total size"
        )

        private val DIALOG_OK_VIEW_IDS = arrayOf(
            "com.android.settings:id/button1",
            "android:id/button1"
        )

        /** Max scroll attempts looking for the Storage row. */
        private const val MAX_SCROLLS = 7
        private const val CONTENT_EVENT_THROTTLE_MS = 40L

        /** Minimum spacing between App-info scroll attempts. */
        private const val SCROLL_INTERVAL_MS = 350L

        /** Sustained App-info evidence before STORAGE_MISSING. */
        private const val MISSING_EVIDENCE_MS = 2200L

        /** Cap on node-tree walks on the main thread (ANR guard). */
        private const val MAX_NODES_VISITED = 1500

        /** Max ACTION_CLICK attempts before falling back to gesture (bmx666). */
        private const val CLICK_MAX_TRIES = 3

    }
}
