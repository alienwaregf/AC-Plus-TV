package com.acplus.tv

import android.content.Context
import android.util.Log
import java.io.File

/**
 * One-time move of re-fetchable files out of filesDir and into cacheDir, so the
 * system "Clear data" button only ever wipes settings (SharedPreferences and
 * databases). Runs on app start, before the owners of the moved files init.
 *
 * Idempotent: after the first run the old paths are gone, so later runs are
 * no-ops. Best-effort: every step is guarded, a failure only logs and leaves
 * the old file where it is; the new code reads the new location and re-creates
 * whatever is missing, so a half-moved state is harmless.
 *
 * Deliberately NOT moved here: files/icons (the owner's own uploads, no
 * server copy — clearing cache would destroy them; see CustomIcons), and
 * files/screensaver-videos (the owner's uploaded videos, same reason — an
 * earlier version moved them to cacheDir, and run() below moves them back).
 * app-backgrounds stays in cacheDir: its URL lives in preferences and the
 * file is fetched back by itself when it is gone (see AppBackgrounds).
 */
object CacheMigration {
    private const val TAG = "CacheMigration"

    /** Name in filesDir; the same name is used in cacheDir. */
    private val DIRS = listOf(
        "library",
        "backdrop",
        "clip-glass",
        "app-backgrounds",
    )
    private val FILES = listOf(
        "live-frame.jpg",
        "video-frame.jpg",
        "aerials.json",
        "aerials.json.tmp",
    )

    fun run(context: Context) {
        val filesDir = context.filesDir
        val cacheDir = context.cacheDir
        for (name in DIRS) {
            runCatching { move(filesDir, cacheDir, name, isDir = true) }
                .onFailure { Log.w(TAG, "could not move $name to cache", it) }
        }
        for (name in FILES) {
            runCatching { move(filesDir, cacheDir, name, isDir = false) }
                .onFailure { Log.w(TAG, "could not move $name to cache", it) }
        }
        // Back out of the earlier move of the owner's uploaded screensaver
        // videos: they cannot be fetched back, so they never belonged in
        // cacheDir. moveBack only carries over films filesDir does not have.
        runCatching { moveBack(cacheDir, filesDir, "screensaver-videos") }
            .onFailure { Log.w(TAG, "could not move screensaver-videos back to files", it) }
        // Stale empty leftovers from earlier moves (posters/app-art already
        // moved by TopShelf; logos already live in cacheDir). Only removed
        // when empty, so nothing with content is ever deleted here.
        for (name in listOf("logos", "appart", "posters")) {
            runCatching {
                val old = File(filesDir, name)
                if (old.isDirectory && old.listFiles()?.isEmpty() == true) old.delete()
            }.onFailure { Log.w(TAG, "could not drop empty $name", it) }
        }
    }

    private fun move(filesDir: File, cacheDir: File, name: String, isDir: Boolean) {
        val old = File(filesDir, name)
        if (!old.exists()) return
        val new = File(cacheDir, name)
        if (new.exists()) {
            // New code already wrote here: the old copy is a duplicate.
            old.deleteRecursively()
            return
        }
        // renameTo is atomic on the same volume; the copy below is only for
        // the exotic case where it fails.
        if (old.renameTo(new)) return
        // Copy via a temp name so an interrupted copy never leaves a
        // half-written live file; the old file stays until the new one is
        // fully in place.
        val tmp = File(cacheDir, "$name.migrating")
        tmp.deleteRecursively()
        val copied = runCatching {
            if (isDir) old.copyRecursively(tmp) else old.copyTo(tmp)
            true
        }.getOrDefault(false)
        if (!copied || !tmp.renameTo(new)) {
            tmp.deleteRecursively()
            return // old intact; next run retries
        }
        old.deleteRecursively()
    }

    /**
     * The reverse of [move]: back from cacheDir to filesDir, for something
     * that turned out not to be cache after all. When filesDir already has
     * its own copy (videos uploaded after this build), only films it does not
     * have are carried over, and a cache film with no twin is never deleted.
     */
    private fun moveBack(cacheDir: File, filesDir: File, name: String) {
        val old = File(cacheDir, name)
        if (!old.isDirectory) return
        val new = File(filesDir, name)
        if (!new.exists()) {
            move(cacheDir, filesDir, name, isDir = true)
            return
        }
        old.listFiles()?.forEach { child ->
            val twin = File(new, child.name)
            if (twin.exists()) return@forEach
            runCatching {
                if (!child.renameTo(twin)) {
                    if (child.isDirectory) child.copyRecursively(twin) else child.copyTo(twin)
                    child.deleteRecursively()
                }
            }.onFailure { Log.w(TAG, "could not move back $name/${child.name}", it) }
        }
        runCatching { if (old.listFiles()?.isEmpty() == true) old.delete() }
    }
}
