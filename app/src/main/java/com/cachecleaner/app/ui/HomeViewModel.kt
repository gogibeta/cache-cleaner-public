package com.cachecleaner.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.cachecleaner.app.accessibility.CacheClearEngineHolder
import com.cachecleaner.app.accessibility.CacheAccessService
import com.cachecleaner.app.data.AppEntry
import com.cachecleaner.app.data.AppRepository
import com.cachecleaner.app.data.CacheFreedCalculator
import com.cachecleaner.app.data.FileLogger
import com.cachecleaner.app.data.PrefsStore
import com.cachecleaner.app.service.RunLog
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

    private val _logVersion = MutableStateFlow(0L)
    val logVersion: StateFlow<Long> = _logVersion.asStateFlow()

    private val _hasUsageAccess = MutableStateFlow(false)
    val hasUsageAccess: StateFlow<Boolean> = _hasUsageAccess.asStateFlow()

    private val _a11yEnabled = MutableStateFlow(false)
    val a11yEnabled: StateFlow<Boolean> = _a11yEnabled.asStateFlow()

    /** Prominent accessibility disclosure agreement (Play requirement). */
    private val _a11yDisclosureAccepted = MutableStateFlow(false)
    val a11yDisclosureAccepted: StateFlow<Boolean> =
        _a11yDisclosureAccepted.asStateFlow()

    /** True once the service has been seen enabled in this session. */
    private var a11yWasEnabled = false

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /** Last finished-run summary, shown as the success card. */
    private val _lastSummary = MutableStateFlow<RunSummary?>(null)
    val lastSummary: StateFlow<RunSummary?> = _lastSummary.asStateFlow()

    /** One-shot toast message for log export results. */
    private val _toastMsg = MutableStateFlow<String?>(null)
    val toastMsg: StateFlow<String?> = _toastMsg.asStateFlow()

    /** Number of lines currently in the persistent log.json. */
    private val _logLines = MutableStateFlow(0L)
    val logLines: StateFlow<Long> = _logLines.asStateFlow()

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
        _a11yEnabled.value = withContext(Dispatchers.IO) {
            CacheAccessService.isEnabled(getApplication())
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
                val v = RunLog.version
                if (v != _logVersion.value) {
                    _logVersion.value = v
                    // Exactly one refresh per finished run, keyed by the
                    // monotonic marker sequence (identical marker text from
                    // a second run must still refresh).
                    if (runFinishTracker.shouldRefresh(RunLog.finishedRunSeq)) {
                        RunLog.snapshot()
                            .lastOrNull { it.startsWith("[dbg] run finished:") }
                            ?.removePrefix("[dbg] ")
                            ?.let { parseRunSummary(it) }
                            ?.let { _lastSummary.value = it }
                        // Completed apps leave the selection: a second run
                        // starts from a deliberate new selection, and
                        // already-clean apps cannot resurrect as selected.
                        _selection.value = emptySet()
                        viewModelScope.launch { loadApps() }
                    }
                }
                _logLines.value = withContext(Dispatchers.IO) { FileLogger.lineCount() }
                // Refresh access states cheaply while visible.
                val a11yNow = CacheAccessService.isEnabled(getApplication())
                if (a11yNow) {
                    a11yWasEnabled = true
                } else if (a11yWasEnabled) {
                    // Service was enabled and is now disabled: the prominent
                    // disclosure must be shown again before re-enabling.
                    a11yWasEnabled = false
                    if (_a11yDisclosureAccepted.value) {
                        prefs.setA11yDisclosureAccepted(false)
                    }
                }
                _a11yEnabled.value = a11yNow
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
        RunLog.clear()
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

    fun logLines(): List<String> = RunLog.snapshot()

    fun clearSummary() {
        _lastSummary.value = null
    }

    fun consumeToast() {
        _toastMsg.value = null
    }

    /** Copies the persistent log.json into the public Downloads folder. */
    fun downloadLog() {
        viewModelScope.launch(Dispatchers.IO) {
            val name = FileLogger.copyToDownloads(getApplication())
            _toastMsg.value = if (name != null)
                "Log saved to Downloads/$name"
            else
                "Could not save the log — nothing recorded yet?"
        }
    }

    /** Returns a share intent for log.json (FileProvider), or null. */
    fun shareLogIntent(): android.content.Intent? {
        return FileLogger.shareIntent(getApplication())
    }

    override fun onCleared() {
        monitorJob?.cancel()
        super.onCleared()
    }
}
