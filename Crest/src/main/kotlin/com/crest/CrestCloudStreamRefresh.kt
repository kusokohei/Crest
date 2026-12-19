package com.crest

import com.lagradost.cloudstream3.MainActivity

/**
 * Thin wrapper around CloudStream's verified host API. Keeping the direct reference in
 * one small object makes it easy to audit and ensures any host incompatibility is caught
 * at runtime so the dialog can show the safe manual-refresh message instead of crashing.
 */
internal object CrestCloudStreamRefresh {
    fun requestHomeReload(): Boolean {
        return try {
            MainActivity.reloadHomeEvent.invoke(true)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
