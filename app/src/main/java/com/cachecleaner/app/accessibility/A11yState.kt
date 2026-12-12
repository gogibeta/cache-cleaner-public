package com.cachecleaner.app.accessibility

/**
 * Accessibility-service connection state, as the UI needs to present it.
 *
 * [DISABLED] — not enabled in system Settings (never enabled, or the user /
 * system turned it off; on vivo/OriginOS the system can also switch it off
 * by itself when it kills the app).
 * [ENABLED_NOT_CONNECTED] — enabled in Settings but no live service
 * instance: the system has not bound it yet, or it died and has not
 * rebound. Runs cannot work in this state and must not silently hang.
 * [CONNECTED] — enabled and bound; automation can run.
 */
enum class A11yState {
    DISABLED,
    ENABLED_NOT_CONNECTED,
    CONNECTED
}

/** Pure state logic, unit-tested on the JVM. */
object A11yStateLogic {

    fun of(enabledInSettings: Boolean, serviceConnected: Boolean): A11yState = when {
        serviceConnected -> A11yState.CONNECTED
        enabledInSettings -> A11yState.ENABLED_NOT_CONNECTED
        else -> A11yState.DISABLED
    }

    /**
     * Whether to show the "Accessibility service stopped — tap to
     * re-enable" banner. Shown when the service is enabled but not
     * connected (the system killed it), or when it was connected earlier
     * this session and is now gone. Not shown for a plain never-enabled
     * service — the setup checklist covers first-time setup.
     */
    fun showStoppedBanner(state: A11yState, wasConnectedThisSession: Boolean): Boolean =
        state == A11yState.ENABLED_NOT_CONNECTED ||
            (state == A11yState.DISABLED && wasConnectedThisSession)

    /**
     * True when an enabled-services entry refers to [className] in
     * [packageName]. Entries come in two forms: "pkg/pkg.Class" (from
     * AccessibilityManager ids and Settings.Secure) and "pkg/.Class"
     * (short form). Comparison is case-insensitive, matching how the
     * system stores flattened component names.
     */
    fun matchesServiceId(entry: String, packageName: String, className: String): Boolean {
        val slash = entry.indexOf('/')
        if (slash <= 0 || slash == entry.lastIndex) return false
        val entryPkg = entry.substring(0, slash)
        if (!entryPkg.equals(packageName, ignoreCase = true)) return false
        val entryClass = entry.substring(slash + 1)
        val fullClass = if (entryClass.startsWith(".")) packageName + entryClass else entryClass
        return fullClass.equals(className, ignoreCase = true)
    }
}
