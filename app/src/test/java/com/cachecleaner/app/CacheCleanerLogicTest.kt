package com.cachecleaner.app

import com.cachecleaner.app.accessibility.A11yState
import com.cachecleaner.app.accessibility.A11yStateLogic
import com.cachecleaner.app.accessibility.AttemptGate
import com.cachecleaner.app.accessibility.AttemptSignal
import com.cachecleaner.app.accessibility.AutomationPolicy
import com.cachecleaner.app.accessibility.NodeMatchers
import com.cachecleaner.app.accessibility.PackageOutcome
import com.cachecleaner.app.accessibility.Step
import com.cachecleaner.app.accessibility.nextStep
import com.cachecleaner.app.data.AppListPolicy
import com.cachecleaner.app.data.CacheFreedCalculator
import com.cachecleaner.app.data.AutoWhitelist
import com.cachecleaner.app.data.RunningClassifier
import com.cachecleaner.app.ui.formatBytes
import com.cachecleaner.app.ui.RunFinishTracker
import com.cachecleaner.app.service.RunCompletion
import com.cachecleaner.app.ui.RunSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the pure logic in the app:
 * dialog matching, automation policy, retry policy, the in-memory
 * run-completion signal, byte formatting and the automatic safety
 * whitelist.
 */
class CacheCleanerLogicTest {

    // ---------- NodeMatchers: dialog confirm ----------

    @Test
    fun confirmId_matchesDialogOkButton() {
        assertTrue(NodeMatchers.isConfirmId("com.android.settings:id/button1"))
        assertTrue(NodeMatchers.isConfirmId("android:id/button1"))
    }

    @Test
    fun confirmId_rejectsOtherButtons() {
        assertFalse(NodeMatchers.isConfirmId("com.android.settings:id/button2"))
        assertFalse(NodeMatchers.isConfirmId("android:id/clear_cache_btn_text"))
        assertFalse(NodeMatchers.isConfirmId(null))
        assertFalse(NodeMatchers.isConfirmId(""))
    }

    @Test
    fun confirmText_matchesOkLabels() {
        assertTrue(NodeMatchers.isConfirmText("OK"))
        assertTrue(NodeMatchers.isConfirmText("ok"))
        assertTrue(NodeMatchers.isConfirmText("Yes"))
        assertFalse(NodeMatchers.isConfirmText("Clear cache"))
        assertFalse(NodeMatchers.isConfirmText(null))
    }

    @Test
    fun confirmId_matchesFullSettingsIds() {
        // The dialog positive-button ids the engine searches for.
        for (id in listOf(
            "com.android.settings:id/button1",
            "android:id/button1"
        )) {
            assertTrue("expected $id to match", NodeMatchers.isConfirmId(id))
        }
    }

    // ---------- AutoWhitelist ----------

    @Test
    fun whitelist_coversCriticalSystemPackages() {
        val pkgs = AutoWhitelist.SYSTEM_PACKAGES
        assertTrue(pkgs.contains("com.android.systemui"))
        assertTrue(pkgs.contains("com.android.settings"))
        assertTrue(pkgs.contains("android"))
    }

    @Test
    fun whitelist_doesNotContainOrdinaryApps() {
        val pkgs = AutoWhitelist.SYSTEM_PACKAGES
        assertFalse(pkgs.contains("com.whatsapp"))
        assertFalse(pkgs.contains("com.instagram.android"))
    }

    @Test
    fun whitelist_hasExpectedSize() {
        assertEquals(56, AutoWhitelist.SYSTEM_PACKAGES.size)
    }

    // ---------- AutomationPolicy ----------

    @Test
    fun policy_packageWatchdog_isTenSeconds() {
        assertEquals(10000L, AutomationPolicy.PACKAGE_TIMEOUT_MS)
    }

    @Test
    fun policy_interDelay_normalIs500_turboIs0() {
        assertEquals(500L, AutomationPolicy.interDelayMs(false))
        assertEquals(0L, AutomationPolicy.interDelayMs(true))
    }

    @Test
    fun policy_preClickDelay_normalIs100_turboIs0() {
        assertEquals(100L, AutomationPolicy.preClickDelayMs(false))
        assertEquals(0L, AutomationPolicy.preClickDelayMs(true))
    }

    @Test
    fun policy_packageTimeout_normalIs10s_turboIs6s() {
        assertEquals(10000L, AutomationPolicy.packageTimeoutMs(false))
        assertEquals(6000L, AutomationPolicy.packageTimeoutMs(true))
    }

    @Test
    fun policy_dialogWatchdog_normalIs2500_turboIs600() {
        assertEquals(2500L, AutomationPolicy.dialogWatchdogMs(false))
        assertEquals(600L, AutomationPolicy.dialogWatchdogMs(true))
    }

    @Test
    fun policy_runEventTypes_matchReference4128() {
        // window-state-changed (32) | view-scrolled (4096)
        assertEquals(4128, AutomationPolicy.RUN_EVENT_TYPES)
    }

    @Test
    fun policy_withContentChanged_setsBit2048() {
        assertEquals(2048, AutomationPolicy.withContentChanged(0) and 2048)
        assertEquals(
            4128 + 2048,
            AutomationPolicy.withContentChanged(AutomationPolicy.RUN_EVENT_TYPES)
        )
    }

    @Test
    fun policy_withoutContentChanged_clearsBit2048() {
        val with = AutomationPolicy.withContentChanged(AutomationPolicy.RUN_EVENT_TYPES)
        assertEquals(
            AutomationPolicy.RUN_EVENT_TYPES,
            AutomationPolicy.withoutContentChanged(with)
        )
    }

    @Test
    fun policy_eventTypeToggle_roundTrip() {
        val base = AutomationPolicy.RUN_EVENT_TYPES
        assertEquals(base, AutomationPolicy.withoutContentChanged(AutomationPolicy.withContentChanged(base)))
    }

    // ---------- RunningClassifier (kept from proven logic) ----------

    private fun installedApp(
        packageName: String,
        enabled: Boolean = true,
        flags: Int = 0
    ) = RunningClassifier.InstalledApp(packageName, enabled, flags)

    @Test
    fun classifier_flagStopped_matchesReferenceBit() {
        // ApplicationInfo.FLAG_STOPPED == 1 << 21 (kept as a constant so the
        // classifier stays JVM-testable without android.jar).
        assertEquals(1 shl 21, RunningClassifier.FLAG_STOPPED)
    }

    @Test
    fun classifier_filterRunning_keepsEligibleInInstalledOrder() {
        val installed = listOf(
            installedApp("com.zed"),
            installedApp("com.abc")
        )
        val out = RunningClassifier.filterRunning(
            installed, emptySet(), emptySet()
        ) { true }
        assertEquals(listOf("com.zed", "com.abc"), out)
    }

    @Test
    fun classifier_filterRunning_dropsForceStoppedApps() {
        val stopped = RunningClassifier.FLAG_STOPPED
        val installed = listOf(
            installedApp("com.dead", flags = stopped),
            installedApp("com.alive")
        )
        val out = RunningClassifier.filterRunning(
            installed, emptySet(), emptySet()
        ) { true }
        assertEquals(listOf("com.alive"), out)
    }

    @Test
    fun classifier_filterRunning_dropsDisabledApps() {
        val installed = listOf(
            installedApp("com.off", enabled = false),
            installedApp("com.on")
        )
        val out = RunningClassifier.filterRunning(
            installed, emptySet(), emptySet()
        ) { true }
        assertEquals(listOf("com.on"), out)
    }

    @Test
    fun classifier_filterRunning_dropsNonLaunchable() {
        val installed = listOf(
            installedApp("com.noui"),
            installedApp("com.ui")
        )
        val out = RunningClassifier.filterRunning(
            installed, emptySet(), emptySet()
        ) { it == "com.ui" }
        assertEquals(listOf("com.ui"), out)
    }

    @Test
    fun classifier_filterRunning_dropsExclusions() {
        val installed = listOf(
            installedApp("com.me"),
            installedApp("com.you")
        )
        val out = RunningClassifier.filterRunning(
            installed, setOf("com.me"), emptySet()
        ) { true }
        assertEquals(listOf("com.you"), out)
    }

    @Test
    fun classifier_filterRunning_dropsSafetyList() {
        val installed = listOf(
            installedApp("com.android.systemui"),
            installedApp("com.you")
        )
        val out = RunningClassifier.filterRunning(
            installed, emptySet(), setOf("com.android.systemui")
        ) { true }
        assertEquals(listOf("com.you"), out)
    }

    @Test
    fun classifier_filterRunning_dropsEmptyPackageNames() {
        val installed = listOf(installedApp(""), installedApp("com.you"))
        val out = RunningClassifier.filterRunning(
            installed, emptySet(), emptySet()
        ) { true }
        assertEquals(listOf("com.you"), out)
    }

    @Test
    fun classifier_eventPackages_firstSeenOrderDeduped() {
        val out = RunningClassifier.eventPackages(
            listOf("com.b", "com.a", "com.b", "com.a", "com.c")
        ) { true }.toList()
        assertEquals(listOf("com.b", "com.a", "com.c"), out)
    }

    @Test
    fun classifier_eventPackages_dropsNonLaunchableAndEmpty() {
        val out = RunningClassifier.eventPackages(
            listOf("", "com.noui", "com.ui")
        ) { it == "com.ui" }.toList()
        assertEquals(listOf("com.ui"), out)
    }

    // ---------- nextStep (retry policy) ----------

    @Test
    fun nextStep_cacheCleared_alwaysCleaned() {
        assertEquals(
            Step.Terminal(PackageOutcome.CLEANED),
            nextStep(AttemptSignal.CACHE_CLEARED, false, false)
        )
        assertEquals(
            Step.Terminal(PackageOutcome.CLEANED),
            nextStep(AttemptSignal.CACHE_CLEARED, true, true)
        )
    }

    @Test
    fun nextStep_missingOrTimeout_retriesOnceThenFails() {
        for (signal in listOf(
            AttemptSignal.STORAGE_MISSING,
            AttemptSignal.CLEAR_CACHE_MISSING,
            AttemptSignal.TIMEOUT
        )) {
            assertEquals(Step.Retry, nextStep(signal, false, false))
            assertEquals(
                Step.Terminal(PackageOutcome.FAILED),
                nextStep(signal, true, false)
            )
            // Same on MIUI.
            assertEquals(Step.Retry, nextStep(signal, false, true))
            assertEquals(
                Step.Terminal(PackageOutcome.FAILED),
                nextStep(signal, true, true)
            )
        }
    }

    @Test
    fun nextStep_skippedClean_alwaysSkippedNoRetry() {
        // A disabled Clear-cache button means "already clean": terminal
        // SKIPPED whether or not a retry already happened.
        assertEquals(
            Step.Terminal(PackageOutcome.SKIPPED),
            nextStep(AttemptSignal.SKIPPED_CLEAN, false, false)
        )
        assertEquals(
            Step.Terminal(PackageOutcome.SKIPPED),
            nextStep(AttemptSignal.SKIPPED_CLEAN, true, true)
        )
    }

    @Test
    fun nextStep_serviceLost_mapsToRetry() {
        // SERVICE_LOST is normally handled inline by the engine (wait for
        // rebind); the policy mapping just keeps the when exhaustive.
        assertEquals(Step.Retry, nextStep(AttemptSignal.SERVICE_LOST, false, false))
        assertEquals(Step.Retry, nextStep(AttemptSignal.SERVICE_LOST, true, true))
    }

    // ---------- run completion signal ----------




    // ---------- AppListPolicy: include system apps toggle ----------

    @Test
    fun systemApps_flagMatchesAndroid() {
        // ApplicationInfo.FLAG_SYSTEM == 1 shl 0.
        assertEquals(1 shl 0, AppListPolicy.FLAG_SYSTEM)
        assertTrue(AppListPolicy.isSystemApp(AppListPolicy.FLAG_SYSTEM))
        // Updated system apps keep FLAG_SYSTEM (plus FLAG_UPDATED_SYSTEM_APP=128).
        assertTrue(AppListPolicy.isSystemApp(AppListPolicy.FLAG_SYSTEM or 128))
        assertFalse(AppListPolicy.isSystemApp(0))
        assertFalse(AppListPolicy.isSystemApp(128))
    }

    @Test
    fun systemApps_includedByDefault() {
        // Toggle ON (the default) preserves historical behavior.
        assertTrue(AppListPolicy.shouldInclude(AppListPolicy.FLAG_SYSTEM, true))
        assertTrue(AppListPolicy.shouldInclude(0, true))
    }

    @Test
    fun systemApps_excludedWhenToggleOff() {
        assertFalse(AppListPolicy.shouldInclude(AppListPolicy.FLAG_SYSTEM, false))
        assertFalse(
            AppListPolicy.shouldInclude(AppListPolicy.FLAG_SYSTEM or 128, false)
        )
        // User-installed apps always stay.
        assertTrue(AppListPolicy.shouldInclude(0, false))
    }

    // ---------- NodeMatchers: label ranking ----------

    @Test
    fun matchRank_exactBeatsStartsWithBeatsContains() {
        assertEquals(0, NodeMatchers.textMatchRank("Storage", "Storage"))
        assertEquals(0, NodeMatchers.textMatchRank(" storage ", "Storage"))
        assertEquals(1, NodeMatchers.textMatchRank("Storage & cache", "Storage"))
        assertEquals(2, NodeMatchers.textMatchRank("Clear storage", "Storage"))
        assertEquals(2, NodeMatchers.textMatchRank("Internal storage", "Storage"))
        assertEquals(-1, NodeMatchers.textMatchRank("Battery", "Storage"))
        assertEquals(-1, NodeMatchers.textMatchRank(null, "Storage"))
        assertEquals(-1, NodeMatchers.textMatchRank("Storage", ""))
    }

    @Test
    fun matchScore_storageRowBeatsClearStorageButton() {
        // Searching "Storage" must prefer the row over the destructive
        // "Clear storage" button on the Storage screen.
        val row = NodeMatchers.matchScore("Storage & cache", "Storage")
        val button = NodeMatchers.matchScore("Clear storage", "Storage")
        assertTrue(row < button)
        // Exact label beats both.
        assertTrue(NodeMatchers.matchScore("Storage", "Storage") < row)
        assertEquals(Int.MAX_VALUE, NodeMatchers.matchScore("Battery", "Storage"))
    }

    @Test
    fun confirmText_isExactOnly() {
        // Substring "ok" inside another word must never count as dialog OK.
        assertFalse(NodeMatchers.isConfirmText("Bookmarks"))
        assertFalse(NodeMatchers.isConfirmText("OK, got it"))
        assertTrue(NodeMatchers.isConfirmText(" OK "))
    }

    // ---------- AttemptGate: stale attempt isolation ----------

    @Test
    fun attemptGate_onlyLatestEpochIsCurrent() {
        val gate = AttemptGate()
        val first = gate.begin()
        assertTrue(gate.isCurrent(first))
        val second = gate.begin()
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
        assertEquals(second, gate.current())
    }

    @Test
    fun attemptGate_invalidateStalesEverything() {
        val gate = AttemptGate()
        val epoch = gate.begin()
        gate.invalidate()
        assertFalse(gate.isCurrent(epoch))
        // A later attempt gets a fresh, current epoch.
        val next = gate.begin()
        assertTrue(gate.isCurrent(next))
        assertFalse(gate.isCurrent(epoch))
    }

    @Test
    fun attemptGate_zeroEpochNeverCurrent() {
        val gate = AttemptGate()
        assertFalse(gate.isCurrent(0))
    }

    // ---------- AutomationPolicy: watchdog consistency ----------

    @Test
    fun policy_storageOpenWatchdog_firesBeforePackageTimeout() {
        // Regression: the old fixed 8 s open watchdog could never fire in
        // turbo mode (6 s package watchdog).
        assertTrue(
            AutomationPolicy.storageOpenTimeoutMs(true) <
                AutomationPolicy.packageTimeoutMs(true)
        )
        assertTrue(
            AutomationPolicy.storageOpenTimeoutMs(false) <
                AutomationPolicy.packageTimeoutMs(false)
        )
        assertEquals(4000L, AutomationPolicy.storageOpenTimeoutMs(true))
        assertEquals(6000L, AutomationPolicy.storageOpenTimeoutMs(false))
    }

    @Test
    fun policy_dialogWatchdog_withinPackageTimeout() {
        assertTrue(
            AutomationPolicy.dialogWatchdogMs(true) <
                AutomationPolicy.packageTimeoutMs(true)
        )
        assertTrue(
            AutomationPolicy.dialogWatchdogMs(false) <
                AutomationPolicy.packageTimeoutMs(false)
        )
    }



    @Test
    fun runCompletion_publishesSummaryWithIncreasingSeq() {
        val summary = RunSummary(3, 1, 2, 5L * 1_048_576L, 42_000L, true)
        RunCompletion.publish(summary)
        val first = RunCompletion.latest.value!!
        assertEquals(summary, first.summary)
        // Identical summary published again is a new event (new seq), so
        // the UI refreshes for the second run too.
        RunCompletion.publish(summary)
        val second = RunCompletion.latest.value!!
        assertEquals(summary, second.summary)
        assertTrue(second.seq > first.seq)
    }

    @Test
    fun runCompletion_exactFreedBytesPreserved() {
        // Sub-MB frees must not report as 0 in the summary.
        RunCompletion.publish(RunSummary(1, 0, 0, 500_000L, 3_000L, false))
        assertEquals(500_000L, RunCompletion.latest.value!!.summary.cacheFreedBytes)
    }

    @Test
    fun runFinishTracker_refreshesExactlyOncePerRun() {
        val tracker = RunFinishTracker()
        assertFalse(tracker.shouldRefresh(0L))
        assertTrue(tracker.shouldRefresh(1L))
        assertFalse(tracker.shouldRefresh(1L))
        // Second run, even with an identical summary, has a new sequence.
        assertTrue(tracker.shouldRefresh(2L))
        assertFalse(tracker.shouldRefresh(2L))
    }

    // ---------- CacheFreedCalculator: numbers ----------

    @Test
    fun freed_sumsOnlyCleanedPackages() {
        val before = mapOf("a" to 1000L, "b" to 2000L, "c" to 4000L)
        val after = mapOf("a" to 100L, "b" to 0L, "c" to 0L)
        // b skipped, c failed: only a counts, even though b/c shrank too.
        assertEquals(900L, CacheFreedCalculator.freedBytes(listOf("a"), before, after))
        assertEquals(
            2900L,
            CacheFreedCalculator.freedBytes(listOf("a", "b"), before, after)
        )
    }

    @Test
    fun freed_neverNegative_neverMoreThanBefore() {
        // App wrote new cache during the run: after > before -> 0, not negative.
        assertEquals(
            0L,
            CacheFreedCalculator.freedBytes(
                listOf("a"), mapOf("a" to 100L), mapOf("a" to 500L)
            )
        )
        // Negative/corrupt measurements clamp to 0.
        assertEquals(
            0L,
            CacheFreedCalculator.freedBytes(
                listOf("a"), mapOf("a" to -50L), mapOf("a" to -10L)
            )
        )
        // Missing measurements count as 0; duplicates counted once.
        assertEquals(
            100L,
            CacheFreedCalculator.freedBytes(
                listOf("a", "a", "missing"), mapOf("a" to 100L), emptyMap()
            )
        )
        assertEquals(0L, CacheFreedCalculator.freedBytes(emptyList(), emptyMap(), emptyMap()))
    }

    @Test
    fun totalListed_dedupesSharedUid() {
        // Two packages sharing uid 100 report the same shared cache;
        // the total must count it once.
        val entries = listOf(100 to 1000L, 100 to 1000L, 101 to 500L)
        assertEquals(1500L, CacheFreedCalculator.totalListedCacheBytes(entries))
        // Slight measurement differences for the same uid take the max.
        assertEquals(
            1500L,
            CacheFreedCalculator.totalListedCacheBytes(
                listOf(100 to 900L, 100 to 1000L, 101 to 500L)
            )
        )
        assertEquals(0L, CacheFreedCalculator.totalListedCacheBytes(emptyList()))
    }

    @Test
    fun threshold_atOrAboveIncluded_belowExcluded() {
        val mb = 1024L * 1024L
        assertTrue(AppListPolicy.meetsCacheThreshold(mb, mb, true))
        assertTrue(AppListPolicy.meetsCacheThreshold(mb + 1, mb, true))
        assertFalse(AppListPolicy.meetsCacheThreshold(mb - 1, mb, true))
        assertTrue(AppListPolicy.meetsCacheThreshold(0L, 0L, true))
        // Without usage access the filter is bypassed (all report 0).
        assertTrue(AppListPolicy.meetsCacheThreshold(0L, mb, false))
    }

    @Test
    fun sorting_exactBytesDescThenLabel() {
        val items = listOf(
            Triple("b", 1000L, "Beta"),
            Triple("a", 3000L, "Alpha"),
            Triple("c", 1000L, "alpha2"),
            Triple("d", 0L, "Delta")
        )
        val sorted = AppListPolicy.sortByCacheDesc(items, { it.second }, { it.third })
        assertEquals(listOf("a", "c", "b", "d"), sorted.map { it.first })
    }

    // ---------- formatBytes ----------

    @Test
    fun formatBytes_scales() {
        assertEquals("1.50 GB", formatBytes((1.5 * 1_073_741_824).toLong()))
        assertEquals("42.0 MB", formatBytes(42L * 1_048_576L))
        assertEquals("1.5 MB", formatBytes(3L * 524_288L))
        assertEquals("512 KB", formatBytes(512L * 1024L))
        assertEquals("7.0 KB", formatBytes(7L * 1024L))
        assertEquals("0.0 KB", formatBytes(0L))
        // Never negative.
        assertEquals("0.0 KB", formatBytes(-100L))
    }

    // ---------- accessibility service state ----------

    @Test
    fun a11yStateDistinguishesDisabledStoppedAndConnected() {
        assertEquals(A11yState.DISABLED, A11yStateLogic.of(false, false))
        assertEquals(
            A11yState.ENABLED_NOT_CONNECTED,
            A11yStateLogic.of(true, false)
        )
        assertEquals(A11yState.CONNECTED, A11yStateLogic.of(true, true))
        // A live instance is connected even if a settings list lags.
        assertEquals(A11yState.CONNECTED, A11yStateLogic.of(false, true))
    }

    @Test
    fun stoppedBannerOnlyWhenServiceDied() {
        // Enabled but not connected: system killed it -> banner.
        assertTrue(
            A11yStateLogic.showStoppedBanner(
                A11yState.ENABLED_NOT_CONNECTED, wasConnectedThisSession = false
            )
        )
        // Was connected, now disabled (system switched it off) -> banner.
        assertTrue(
            A11yStateLogic.showStoppedBanner(
                A11yState.DISABLED, wasConnectedThisSession = true
            )
        )
        // Never enabled: setup checklist only, no banner.
        assertFalse(
            A11yStateLogic.showStoppedBanner(
                A11yState.DISABLED, wasConnectedThisSession = false
            )
        )
        // Healthy: no banner.
        assertFalse(
            A11yStateLogic.showStoppedBanner(
                A11yState.CONNECTED, wasConnectedThisSession = true
            )
        )
    }

    @Test
    fun serviceIdMatchingHandlesBothForms() {
        val pkg = "com.cachecleaner.app"
        val cls = "com.cachecleaner.app.accessibility.CacheAccessService"
        assertTrue(A11yStateLogic.matchesServiceId("$pkg/$cls", pkg, cls))
        assertTrue(
            A11yStateLogic.matchesServiceId(
                "$pkg/.accessibility.CacheAccessService", pkg, cls
            )
        )
        assertFalse(
            A11yStateLogic.matchesServiceId(
                "com.other.app/$cls", pkg, cls
            )
        )
        assertFalse(
            A11yStateLogic.matchesServiceId(
                "$pkg/com.other.app.SomeService", pkg, cls
            )
        )
        assertFalse(A11yStateLogic.matchesServiceId("garbage", pkg, cls))
        assertFalse(A11yStateLogic.matchesServiceId("$pkg/", pkg, cls))
    }

    // ---------- turbo cadence ----------

    @Test
    fun turboCadenceIsStrictlyFasterThanNormal() {
        assertTrue(AutomationPolicy.appInfoPollMs(true) < AutomationPolicy.appInfoPollMs(false))
        assertTrue(AutomationPolicy.storagePollMs(true) < AutomationPolicy.storagePollMs(false))
        assertTrue(AutomationPolicy.dialogPollMs(true) < AutomationPolicy.dialogPollMs(false))
        assertTrue(AutomationPolicy.dialogEarlyExitMs(true) < AutomationPolicy.dialogEarlyExitMs(false))
        assertTrue(AutomationPolicy.gestureVerifyMs(true) < AutomationPolicy.gestureVerifyMs(false))
        assertTrue(AutomationPolicy.disabledRecheckMs(true) < AutomationPolicy.disabledRecheckMs(false))
        assertTrue(AutomationPolicy.clickRetryMs(true) < AutomationPolicy.clickRetryMs(false))
        // Early exit must land inside the dialog watchdog in both modes,
        // and gesture verification before the watchdog expires.
        for (turbo in listOf(true, false)) {
            assertTrue(
                AutomationPolicy.dialogEarlyExitMs(turbo) <
                    AutomationPolicy.dialogWatchdogMs(turbo)
            )
            assertTrue(
                AutomationPolicy.gestureVerifyMs(turbo) <
                    AutomationPolicy.dialogWatchdogMs(turbo)
            )
        }
    }

    @Test
    fun clearStorageNeverMatchesStorageRowOrClearCache() {
        val exclude = listOf("Clear storage", "Clear data")
        // The delete-data controls are excluded however well they match
        // "Storage" as a substring.
        assertTrue(NodeMatchers.isExcludedLabel("Clear storage", null, exclude))
        assertTrue(NodeMatchers.isExcludedLabel("Clear data", null, exclude))
        assertTrue(NodeMatchers.isExcludedLabel(null, "Clear storage", exclude))
        // Legitimate targets are not excluded.
        assertFalse(NodeMatchers.isExcludedLabel("Storage & cache", null, exclude))
        assertFalse(NodeMatchers.isExcludedLabel("Clear cache", null, exclude))
        assertFalse(NodeMatchers.isExcludedLabel("Storage", null, exclude))
    }

    @Test
    fun deleteDataDialogTextIsRefused() {
        assertTrue(NodeMatchers.isDeleteDataDialogText("Delete app data?"))
        assertTrue(
            NodeMatchers.isDeleteDataDialogText(
                "This app's data will be permanently deleted from this device"
            )
        )
        assertTrue(NodeMatchers.isDeleteDataDialogText("Clear storage"))
        assertFalse(NodeMatchers.isDeleteDataDialogText("Clear cache?"))
        assertFalse(NodeMatchers.isDeleteDataDialogText("OK"))
        assertFalse(NodeMatchers.isDeleteDataDialogText(null))
    }

    @Test
    fun formatBytesZeroIsClean() {
        assertEquals("0 KB", formatBytes(0))
    }
}
