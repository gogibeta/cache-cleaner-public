package com.cachecleaner.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager

/**
 * Accessibility service that powers the cache-clean automation.
 *
 * It does nothing on its own: every relevant event is forwarded to
 * [CacheClearEngine], which performs the actual Storage -> Clear cache ->
 * OK clicks during a user-started run. Outside a run the service is idle.
 *
 * Crash-proofing is a correctness requirement, not hygiene: if an
 * accessibility service throws (or ANRs on the main thread), Android
 * disables it and the user must manually re-enable it in Settings — on
 * vivo/OriginOS this is exactly the "service stopped by itself" failure.
 * Every callback here therefore swallows all exceptions, does no blocking
 * or heavy work, and forwards to the engine, which applies the same rule
 * to its own event handling and coroutines.
 *
 * The event types / flags / notification timeout are declared statically
 * in accessibility_service_config.xml and are NEVER changed at runtime:
 * calling setServiceInfo() makes the system unbind (then rebind) the
 * service, which killed automation on the user's vivo within a second of
 * every toggle. The engine ignores events while no run is active, so the
 * static mask costs nothing when idle.
 */
class CacheAccessService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: CacheAccessService? = null
            private set

        /**
         * True if the user has enabled this service in system Settings,
         * whether or not the system has bound it yet. Checked through
         * AccessibilityManager's enabled list, with the Settings.Secure
         * list as a fallback (some OEM builds lag one or the other).
         */
        fun isEnabled(context: Context): Boolean {
            return try {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
                    as? AccessibilityManager
                val listed = am?.getEnabledAccessibilityServiceList(
                    android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
                ).orEmpty().any { info ->
                    A11yStateLogic.matchesServiceId(
                        info.id, context.packageName, CacheAccessService::class.java.name
                    )
                }
                if (listed) return true
                val secure = android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                secure.split(':').any { entry ->
                    A11yStateLogic.matchesServiceId(
                        entry, context.packageName, CacheAccessService::class.java.name
                    )
                }
            } catch (_: Exception) {
                false
            }
        }

        /** Enabled-vs-connected state for UI and run gating. */
        fun state(context: Context): A11yState =
            A11yStateLogic.of(
                enabledInSettings = isEnabled(context),
                serviceConnected = instance != null
            )
    }

    override fun onServiceConnected() {
        try {
            super.onServiceConnected()
        } catch (_: Exception) {
        }
        instance = this
        try {
            CacheClearEngineHolder.engine?.onServiceRebound()
        } catch (_: Exception) {
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        try {
            CacheClearEngineHolder.engine?.onServiceUnbound()
        } catch (_: Exception) {
        }
        return try {
            super.onUnbind(intent)
        } catch (_: Exception) {
            false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        try {
            CacheClearEngineHolder.engine?.onAccessibilityEvent(event)
        } catch (_: Exception) {
            // Never let an exception escape into the system: Android
            // disables accessibility services that crash.
        }
    }

    override fun onInterrupt() {
        // Nothing to interrupt: clicks are short, discrete actions.
    }

    /** Best-effort global BACK press (used to leave Settings after a run). */
    fun pressBack(): Boolean {
        return try {
            performGlobalAction(GLOBAL_ACTION_BACK)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Opens the given intent from the accessibility-service context.
     * A system-bound accessibility service is not subject to the background
     * activity-start restriction the same way a background app is, so this
     * is the reliable way to open the next App info screen mid-run.
     * Failures propagate to the engine, which treats a failed open as a
     * retryable timeout for that package.
     */
    fun startActivityForAutomation(intent: Intent) {
        startActivity(intent)
    }
}

/**
 * Process-wide holder so the engine (created with an application context) and
 * the service can find each other without leaks.
 */
object CacheClearEngineHolder {
    @Volatile
    var engine: CacheClearEngine? = null
}
