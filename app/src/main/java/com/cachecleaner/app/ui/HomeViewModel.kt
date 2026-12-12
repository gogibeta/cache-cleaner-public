package com.cachecleaner.app.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.cachecleaner.app.accessibility.A11yState
import com.cachecleaner.app.accessibility.A11yStateLogic
import com.cachecleaner.app.accessibility.CacheClearEngineHolder
import com.cachecleaner.app.accessibility.CacheAccessService
import com.cachecleaner.app.data.AppEntry
import com.cachecleaner.app.data.AppRepository
import com.cachecleaner.app.data.CacheFreedCalculator
import com.cachecleaner.app.data.PrefsStore
import com.cachecleaner.app.service.RunCompletion
import com.cachecleaner.app.service.RunProgress
import com.cachecleaner.app.service.CacheRunnerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = AppRepository(app.applicationContext)
    private val prefs = PrefsStore(app.applicationContext)

    private val _apps = MutableStateFlow<List<AppEntry>>(emptyList())
    val apps: StateFlow<List<AppEntry>> = _apps.asStateFlow()

    /** Total cache bytes across the currently listed apps (uid-deduped). */
    private val _totalCache = MutableStateFlow(0L)
    val totalCache: StateFlow<Long> = _totalCache.asStateFlow()

    /** Listed apps with measured cache > 0 (meaningful only with usage access). */
    private val _appsWithCache = MutableStateFlow(0)
    val appsWithCache: StateFlow<Int> = _appsWithCache.asStateFlow()

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _selection = MutableStateFlow<Set<String>>(emptySet())
    val selection: StateFlow<Set<String>> = _selection.asStateFlow()

    private val _whitelist = MutableStateFlow<Set<String>>(emptySet())
    val whitelist: StateFlow<Set<String>> = _whitelist.asStateFlow()

    private val _turbo = MutableStateFlow(true)
    val turbo: StateFlow<Boolean> = _turbo.asStateFlow()

    private val _themeMode = MutableStateFlow("system")
    val themeMode: StateFlow<String> = _themeMode.asStateFlow()

    /** Whether launchable system apps are listed (default true). */
    private val _includeSystemApps = MutableStateFlow(true)
    val includeSystemApps: StateFlow<Boolean> = _includeSystemApps.asStateFlow()

    /** Minimum cache bytes for an app to appear in the list. */
    private val _cacheThreshold = MutableStateFlow(PrefsStore.DEFAULT_CACHE_THRESHOLD_BYTES)
    val cacheThreshold: StateFlow<Long> = _cacheThreshold.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** Live run progress for the on-screen "X of Y" overlay; null when idle. */
    val progress: StateFlow<RunProgress.State?> = RunProgress.state

    private val _hasUsageAccess = MutableStateFlow(false)
    val hasUsageAccess: StateFlow<Boolean> = _hasUsageAccess.asStateFlow()

    /**
     * True only when the accessibility service is enabled AND connected —
     * the state in which a run can actually work. Enabled-but-not-connected
     * (system killed it) reads as false here and is surfaced separately
     * via [a11yState] / [showA11yStoppedBanner].
     */
    private val _a11yEnabled = MutableStateFlow(false)
    val a11yEnabled: StateFlow<Boolean> = _a11yEnabled.asStateFlow()

    private val _a11yState = MutableStateFlow(A11yState.DISABLED)
    val a11yState: StateFlow<A11yState> = _a11yState.asStateFlow()

    /** "Accessibility service stopped — tap to re-enable" banner. */
    private val _showA11yStoppedBanner = MutableStateFlow(false)
    val showA11yStoppedBanner: StateFlow<Boolean> =
        _showA11yStoppedBanner.asStateFlow()

    /** True when exempt from battery optimization (service survives). */
    private val _batteryExempt = MutableStateFlow(false)
    val batteryExempt: StateFlow<Boolean> = _batteryExempt.asStateFlow()

    /** Prominent accessibility disclosure agreement (Play requirement). */
    private val _a11yDisclosureAccepted = MutableStateFlow(false)
    val a11yDisclosureAccepted: StateFlow<Boolean> =
        _a11yDisclosureAccepted.asStateFlow()

    /** True once the service has been seen enabled in this session. */
    private var a11yWasEnabled = false

    /** True once the service has been seen connected in this session. */
    private var a11yWasConnected = false

    /** When the service was first seen enabled-but-not-connected. */
    private var a11yNotConnectedSinceMs = 0L

    private companion object {
        const val A11Y_BANNER_GRACE_MS = 4000L
    }

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /** Last finished-run summary, shown as the success card. */
    private val _lastSummary = MutableStateFlow<RunSummary?>(null)
    val lastSummary: StateFlow<RunSummary?> = _lastSummary.asStateFlow()

    private var monitorJob: Job? = null

    /**
     * Generation counter for [loadApps]: overlapping loads (refresh,
     * threshold/toggle change, run-finished rescan) must not let a slower
     * older load overwrite a newer list/selection.
     */
    private var loadGeneration = 0

    /** Exactly-once post-run refresh tracker (sequence-based dedup). */
    private val runFinishTracker = RunFinishTracker()

    init {
        viewModelScope.launch {
            prefs.whitelist.collect { _whitelist.value = it }
        }
        viewModelScope.launch {
            prefs.turbo.collect { _turbo.value = it }
        }
        viewModelScope.launch {
            prefs.themeMode.collect { _themeMode.value = it }
        }
        viewModelScope.launch {
            prefs.a11yDisclosureAccepted.collect {
                _a11yDisclosureAccepted.value = it
            }
        }
        viewModelScope.launch {
            prefs.includeSystemApps.collect {
                if (it != _includeSystemApps.value) {
                    _includeSystemApps.value = it
                    loadApps()
                }
            }
        }
        viewModelScope.launch {
            var lastThreshold: Long? = null
            prefs.cacheThresholdBytes.collect {
                val changed = lastThreshold != null && it != lastThreshold
                lastThreshold = it
                _cacheThreshold.value = it
                if (changed && !_running.value) loadApps()
            }
        }
        // Finished-run signal (in memory): show the result card and
        // refresh the list exactly once per run, keyed by the monotonic
        // publication sequence (identical summaries still refresh).
        viewModelScope.launch {
            RunCompletion.latest.collect { finished ->
                if (finished != null &&
                    runFinishTracker.shouldRefresh(finished.seq)
                ) {
                    _lastSummary.value = finished.summary
                    // Completed apps leave the selection: a second run
                    // starts from a deliberate new selection, and
                    // already-clean apps cannot resurrect as selected.
                    _selection.value = emptySet()
                    loadApps()
                }
            }
        }
        refreshAll()
        startMonitors()
    }

    fun refreshAll() {
        viewModelScope.launch { refreshAccessStates() }
        // Manual refresh during a run must not reload/intersect selection
        // under the engine; the post-run refresh covers it exactly once.
        if (_running.value) return
        viewModelScope.launch { loadApps() }
    }

    private suspend fun refreshAccessStates() {
        _hasUsageAccess.value = withContext(Dispatchers.IO) { repo.hasUsageAccess() }
        applyA11yState(CacheAccessService.state(getApplication()))
        _batteryExempt.value = isBatteryExempt()
    }

    private fun isBatteryExempt(): Boolean = try {
        val pm = getApplication<Application>()
            .getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(
            getApplication<Application>().packageName
        ) == true
    } catch (_: Exception) {
        false
    }

    private fun applyA11yState(state: A11yState) {
        _a11yState.value = state
        _a11yEnabled.value = state == A11yState.CONNECTED
        if (state == A11yState.CONNECTED) a11yWasConnected = true
        // Grace period: right after the user enables the service (or the
        // system rebinds it), enabled-but-not-connected is normal for a
        // few seconds. Flashing "service stopped" then is wrong and
        // scary; only show the banner if it stays disconnected.
        val now = android.os.SystemClock.uptimeMillis()
        if (state == A11yState.ENABLED_NOT_CONNECTED) {
            if (a11yNotConnectedSinceMs == 0L) a11yNotConnectedSinceMs = now
        } else {
            a11yNotConnectedSinceMs = 0L
        }
        val sustained = state != A11yState.ENABLED_NOT_CONNECTED ||
            now - a11yNotConnectedSinceMs >= A11Y_BANNER_GRACE_MS
        _showA11yStoppedBanner.value = sustained &&
            A11yStateLogic.showStoppedBanner(state, a11yWasConnected)
    }

    /**
     * Opens the system battery-optimization settings list. Deliberately
     * NOT a REQUEST_IGNORE_BATTERY_OPTIMIZATIONS prompt (Play restricts
     * that permission); the user exempts the app from the list.
     */
    fun openBatterySettings() {
        try {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .setFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            getApplication<Application>().startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private suspend fun loadApps() {
        val generation = ++loadGeneration
        _loading.value = true
        try {
            val wl = prefs.whitelist.first()
            val threshold = prefs.cacheThresholdBytes.first()
            val includeSystem = prefs.includeSystemApps.first()
            _cacheThreshold.value = threshold
            _includeSystemApps.value = includeSystem
            val list = withContext(Dispatchers.IO) {
                repo.loadApps(wl, threshold, includeSystem)
            }
            // A newer load started while this one was in flight; its
            // result wins, this stale one must not overwrite it.
            if (generation != loadGeneration) return
            _apps.value = list
            _totalCache.value = CacheFreedCalculator.totalListedCacheBytes(
                list.map { it.uid to it.cacheBytes }
            )
            _appsWithCache.value = list.count { it.cacheBytes > 0 }
            // Drop selection entries that no longer exist (including
            // system apps hidden by the toggle).
            val pkgs = list.map { it.packageName }.toSet()
            _selection.value = _selection.value.intersect(pkgs)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the previous list on a load failure instead of crashing
            // the ViewModel scope; the refresh button retries.
        } finally {
            if (generation == loadGeneration) _loading.value = false
        }
    }

    private fun startMonitors() {
        monitorJob?.cancel()
        monitorJob = viewModelScope.launch {
            while (isActive) {
                _running.value = CacheClearEngineHolder.engine?.running == true
                // Refresh access states cheaply while visible. Enabled
                // vs connected matters: on vivo the system can kill the
                // service while it stays enabled in Settings, and the UI
                // must show the re-enable banner instead of a dead Clean
                // button.
                val stateNow = CacheAccessService.state(getApplication())
                if (stateNow != A11yState.DISABLED) {
                    a11yWasEnabled = true
                } else if (a11yWasEnabled) {
                    // Service was enabled and is now disabled: the prominent
                    // disclosure must be shown again before re-enabling.
                    a11yWasEnabled = false
                    if (_a11yDisclosureAccepted.value) {
                        prefs.setA11yDisclosureAccepted(false)
                    }
                }
                applyA11yState(stateNow)
                _batteryExempt.value = isBatteryExempt()
                // Usage access also updates live: granting it in Settings
                // must immediately populate cache sizes (and revoking must
                // clear them), without waiting for a manual refresh.
                val usageNow = withContext(Dispatchers.IO) { repo.hasUsageAccess() }
                if (usageNow != _hasUsageAccess.value) {
                    _hasUsageAccess.value = usageNow
                    if (!_running.value) viewModelScope.launch { loadApps() }
                }
                delay(1500)
            }
        }
    }

    // ---------- selection ----------

    fun setQuery(q: String) {
        _query.value = q
    }

    fun toggleSelect(pkg: String) {
        if (_running.value) return
        _selection.value = _selection.value.toMutableSet().also { s ->
            if (!s.add(pkg)) s.remove(pkg)
        }
    }

    fun selectAllRunning(visible: List<AppEntry>) {
        if (_running.value) return
        _selection.value = _selection.value + visible.filter { it.isRunning }.map { it.packageName }
    }

    fun selectAllVisible(visible: List<AppEntry>) {
        if (_running.value) return
        _selection.value = _selection.value + visible.map { it.packageName }
    }

    fun clearSelection() {
        if (_running.value) return
        _selection.value = emptySet()
    }

    // ---------- whitelist / turbo ----------

    fun toggleWhitelist(pkg: String) {
        if (_running.value) return
        viewModelScope.launch {
            if (prefs.isWhitelisted(pkg)) prefs.removeFromWhitelist(pkg)
            else prefs.addToWhitelist(pkg)
            loadApps()
        }
    }

    fun unwhitelist(pkg: String) {
        viewModelScope.launch {
            prefs.removeFromWhitelist(pkg)
            loadApps()
        }
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch { prefs.setThemeMode(mode) }
    }

    fun setTurbo(enabled: Boolean) {
        if (_running.value) return
        _turbo.value = enabled
        viewModelScope.launch { prefs.setTurbo(enabled) }
    }

    /**
     * "Include system apps" toggle. Turning it off immediately deselects
     * system apps (so a run started during the reload cannot include
     * now-hidden apps), persists the choice, and reloads the list.
     */
    fun setIncludeSystemApps(enabled: Boolean) {
        if (_running.value) return
        if (_includeSystemApps.value == enabled) return
        _includeSystemApps.value = enabled
        if (!enabled) {
            val systemPkgs = _apps.value.filter { it.isSystem }.map { it.packageName }.toSet()
            _selection.value = _selection.value - systemPkgs
        }
        viewModelScope.launch {
            prefs.setIncludeSystemApps(enabled)
            loadApps()
        }
    }

    /** Minimum cache bytes for an app to appear in the list (0 = show all). */
    fun setCacheThreshold(bytes: Long) {
        if (_running.value) return
        // Update state immediately; the prefs collector reloads the list.
        _cacheThreshold.value = bytes.coerceAtLeast(0L)
        viewModelScope.launch { prefs.setCacheThresholdBytes(bytes) }
    }

    // ---------- run ----------

    fun cleanSelected() {
        // Guard against double-taps: _running is otherwise only refreshed
        // by the 1.5 s monitor poll, so a fast second tap could start a
        // second run over the first.
        if (_running.value) return
        if (CacheClearEngineHolder.engine?.running == true) {
            _running.value = true
            return
        }
        val pkgs = _selection.value.toList()
        if (pkgs.isEmpty()) return
        _running.value = true
        CacheRunnerService.start(getApplication(), pkgs, _turbo.value)
    }

    fun cancelRun() {
        _running.value = false
        CacheRunnerService.cancel(getApplication())
        CacheClearEngineHolder.engine?.cancel()
    }

    fun openUsageSettings() = repo.openUsageAccessSettings()

    /** Records agreement to the accessibility disclosure. */
    fun acceptA11yDisclosure() {
        _a11yDisclosureAccepted.value = true
        viewModelScope.launch { prefs.setA11yDisclosureAccepted(true) }
    }

    fun clearSummary() {
        _lastSummary.value = null
    }

    override fun onCleared() {
        monitorJob?.cancel()
        super.onCleared()
    }
}
