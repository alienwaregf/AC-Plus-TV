package com.acplus.tv

import android.app.Application
import com.acplus.tv.apps.BilibiliSubs
import com.acplus.tv.apps.YoutubeSubs
import com.acplus.tv.ratings.Ratings
import com.acplus.tv.tmdb.TmdbTrending
import com.acplus.tv.wallpaper.Wallpapers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class TvHomeApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        // Move re-fetchable files out of filesDir into cacheDir, before the
        // owners of the moved files init (see CacheMigration).
        runCatching { CacheMigration.run(this) }
        com.acplus.tv.settings.AerialSettings.init(this)
        com.acplus.tv.settings.BilibiliLogin.init(this)
        Wallpapers.init(this)
        TmdbTrending.init(this)
        Ratings.init(this)
        YoutubeSubs.init(this)
        BilibiliSubs.init(this)
        startClockTick()
        startBiliTick()
    }

    private fun startClockTick() {
        appScope.launch {
            while (true) {
                val now = System.currentTimeMillis()
                val next = ((now / CLOCK_TICK_MS) + 1) * CLOCK_TICK_MS
                delay(next - now)
                if (TmdbTrending.trendingGateOpen()) {
                    TmdbTrending.refreshClockTick()
                }
                if (Wallpapers.selectedId == Wallpapers.AUTO) {
                    appScope.launch(Dispatchers.IO) { YoutubeSubs.refreshAllIfStale() }
                }
            }
        }
    }

    private fun startBiliTick() {
        appScope.launch {
            while (true) {
                val now = System.currentTimeMillis()
                val next = ((now / BILI_TICK_MS) + 1) * BILI_TICK_MS
                delay(next - now)
                if (Wallpapers.selectedId == Wallpapers.AUTO) {
                    appScope.launch(Dispatchers.IO) { BilibiliSubs.refreshAll() }
                }
            }
        }
    }

    companion object {
        private const val CLOCK_TICK_MS = 30 * 60 * 1000L
        private const val BILI_TICK_MS = 10 * 60 * 1000L
    }
}
