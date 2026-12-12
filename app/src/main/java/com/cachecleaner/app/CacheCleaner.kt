package com.cachecleaner.app

import android.app.Application
import com.cachecleaner.app.accessibility.CacheClearEngine
import com.cachecleaner.app.accessibility.CacheClearEngineHolder

/**
 * Creates the process-wide [CacheClearEngine] early so the accessibility
 * service can forward events to it from the moment it connects.
 */
class CacheCleaner : Application() {
    override fun onCreate() {
        super.onCreate()
        if (CacheClearEngineHolder.engine == null) {
            try {
                CacheClearEngineHolder.engine = CacheClearEngine(applicationContext)
            } catch (_: Exception) {
                // The runner service creates the engine on demand if this
                // early creation ever fails.
            }
        }
    }
}
