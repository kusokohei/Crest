package com.crest

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CrestPlugin : Plugin() {
    override fun load(context: Context) {
        CrestSettings.init(context)
        CrestImportedPages.init(context)
        registerMainAPI(CrestProvider())

        openSettings = { ctx ->
            val activity = ctx as? AppCompatActivity ?: context as? AppCompatActivity
            activity?.let {
                CrestSettingsFragment().show(it.supportFragmentManager, "CrestSettingsFragment")
            }
        }
    }
}
