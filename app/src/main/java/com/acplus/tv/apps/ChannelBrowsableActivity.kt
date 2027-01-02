package com.acplus.tv.apps

import android.app.Activity
import android.os.Bundle

/**
 * Handles Android TV's standard TvContract.ACTION_REQUEST_CHANNEL_BROWSABLE intent so media apps
 * (such as Cuvee, Jellyfin, Plex, Kodi, etc.) detect a valid TV channel reader even on Chinese
 * ROMs without Google TV Home and publish their preview/watch-next programs into TvProvider.
 */
class ChannelBrowsableActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext
        Thread({ TopShelfContent.reloadAll(app) }, "acplus-channel-reload").start()
        setResult(RESULT_OK)
        finish()
    }
}
