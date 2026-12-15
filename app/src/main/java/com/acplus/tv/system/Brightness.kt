package com.acplus.tv.system

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

object Brightness {
    private const val XIAOMI_BACKLIGHT = "picture_backlight"

    /**
     * Where Xiaomi's own picture panel keeps the level on newer firmware. Redmi G Pro 27U
     * (MiTV-MFFU1, Android 14, OS3) keeps picture_backlight at 100 and follows only this one, 0–100
     * (issue #1752: the owner's panel moved it and backLightForNormal, and mirroring Aerial's write
     * into it moved the backlight). MiTV-MFTR0 has both keys at the same level and follows
     * picture_backlight, which does not copy itself into this one. So where it exists it is read,
     * and both are written, as Xiaomi's panel leaves them.
     */
    private const val XIAOMI_PANEL_BACKLIGHT = "xiaomi_picture_backlight"


    private fun usesXiaomiBacklight(context: Context) =
        !DeviceProfile.current(context).ignoresPictureBacklight &&
            Settings.Global.getString(context.contentResolver, XIAOMI_BACKLIGHT) != null

    private fun isTcl(context: Context) =
        runCatching { context.packageManager.getPackageInfo("com.tcl.settings", 0) }.isSuccess ||
            TclPq.backlight(context) != null

    private fun isXiaomi(context: Context) =
        runCatching { context.packageManager.getPackageInfo("com.xiaomi.mitv.settings", 0) }.isSuccess

    private fun isLetv(context: Context) =
        runCatching { context.packageManager.getPackageInfo("com.stv.globalsetting", 0) }.isSuccess

    private fun isSony(context: Context) =
        runCatching { context.packageManager.getPackageInfo("com.sony.dtv.configsettings", 0) }.isSuccess ||
            Build.MANUFACTURER.equals("Sony", ignoreCase = true)

    private fun isVidaa(context: Context) =
        listOf("com.jamdeo.tv.vod", "com.hisense.vidaaassistant").any {
            runCatching { context.packageManager.getPackageInfo(it, 0) }.isSuccess
        }

    @Volatile private var mitvLevel: Int? = null

    private const val PREFS = "aerial"
    private const val KEY_MITV_LEVEL = "mitv_backlight"

    private fun storedLevel(context: Context): Int? {
        val value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_MITV_LEVEL, -1)
        return if (value in 1..100) value else null
    }

    private fun stepPercent(percent: Int, direction: Int): Int =
        (if (direction > 0) (percent / 5 + 1) * 5 else ((percent + 4) / 5 - 1) * 5).coerceIn(1, 100)

    fun level(context: Context): Float? = level(context, probeSkyworth = true)

    fun notches(context: Context): Int? = when {
        HisenseLaserPanel.active -> HisenseLaserPanel.LEVEL_MAX
        VidaaBacklight.active -> VidaaBacklight.LEVEL_MAX
        else -> null
    }

    private fun level(context: Context, probeSkyworth: Boolean): Float? {
        SystemProbe.noteXgimiFirmware(context)
        if (SystemProbe.hidesBrightness(context)) return null
        HisenseLaserPanel.level(context)?.let { return it }
        VidaaBacklight.level(context)?.let { return it }
        SystemProbe.xgimiBrightnessLevel()?.let { return it }
        // JMGO projectors: the light engine's level from the firmware middleware. Writing
        // screen_brightness there is accepted and the picture does not move (issue #1887).
        JmgoDlp.level(context)?.let { return it / 100f }
        if (ChanghongPicture.available(context)) {
            if (ChanghongPicture.failed) return null
            ChanghongPicture.backlight(context)?.let { return it / 100f }
        }
        val r = context.contentResolver
        if (isTcl(context)) TclPicture.backlight(context)?.let { return it / 100f }
        return when {
            usesXiaomiBacklight(context) -> {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return null
                Settings.Global.getString(r, XIAOMI_PANEL_BACKLIGHT)?.toIntOrNull()?.let { return it.coerceIn(0, 100) / 100f }
                Settings.Global.getInt(r, XIAOMI_BACKLIGHT, 50) / 100f
            }
            MitvPanel.usable(context) -> (mitvLevel ?: MitvPanel.level(context) ?: storedLevel(context) ?: 50) / 100f
            isXiaomi(context) -> null
            // Where the profile says screen_brightness moves nothing, the middleware's own backlight
            // if it answers (Konka 9652 #2033, Coocaa 5S09_A3 #2021; see VendorBacklight).
            DeviceProfile.current(context).ignoresScreenBrightness && VendorBacklight.level() != null ->
                VendorBacklight.level()?.let { it / 100f }
            isTcl(context) || isSony(context) || isVidaa(context) || isLetv(context) || SystemProbe.skyworthPicturePanel(context) ||
                DeviceProfile.current(context).ignoresScreenBrightness || xgimiWithoutLightEngine() ||
                Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(context) -> null
            else -> {
                if (probeSkyworth) {
                    TianciBacklight.backlight(context)?.let { return it / 100f }
                    if (TianciBacklight.supported) return null
                }
                val skyworth = if (probeSkyworth) SkyworthPicture.backlight(context) else null
                skyworth?.let { it / 100f } ?: Settings.System.getInt(r, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
            }
        }
    }

    /**
     * An XGIMI on the MStar `ironman` platform (its GimiConfigManager is there) without the DLP
     * light-engine HAL: nothing a third-party app can write changes the picture (issue #1822).
     */
    private fun xgimiWithoutLightEngine(): Boolean =
        !SystemProbe.hasXgimiBrightness && runCatching { Class.forName("com.xgimi.clients.GimiConfigManager") }.isSuccess

    fun xgimiStep(current: Float, direction: Int): Float? {
        if (!SystemProbe.hasXgimiBrightness) return null
        val max = SystemProbe.xgimiBrightnessMax
        val now = Math.round(current * max)
        val next = (now + if (direction > 0) 1 else -1).coerceIn(1, max)
        return next / max.toFloat()
    }

    fun adjust(context: Context, direction: Int): Float? {
        if (SystemProbe.hidesBrightness(context)) return null
        SystemProbe.noteXgimiFirmware(context)
        HisenseLaserPanel.level(context)?.let { current ->
            val next = HisenseLaserPanel.step(current, direction)
            HisenseLaserPanel.setLevel(context, next)
            return next
        }
        VidaaBacklight.level(context)?.let { current ->
            val next = VidaaBacklight.step(current, direction)
            return if (VidaaBacklight.setLevel(context, next)) next else current
        }
        SystemProbe.xgimiBrightnessLevel()?.let { current ->
            val next = xgimiStep(current, direction) ?: return current
            val level = Math.round(next * SystemProbe.xgimiBrightnessMax)
            return if (SystemProbe.setXgimiBrightnessLevel(level)) next else current
        }
        // JMGO: the projector's own ten notches, kept by its middleware as 0, 11, 22 ... 88, 100 —
        // the levels its settings slider writes. Step those rather than 5%, which would land between
        // two of them; the notch asked for is reported for the same reason as on XGIMI.
        JmgoDlp.level(context)?.let { current ->
            val notch = (current / 11 + 1).coerceIn(1, 10)
            val next = (notch + direction).coerceIn(1, 10)
            val value = if (next == 10) 100 else (next - 1) * 11
            JmgoDlp.setLevel(context, value)
            return value / 100f
        }
        if (DeviceProfile.current(context).ignoresScreenBrightness && !isXiaomi(context) && !isTcl(context)) {
            VendorBacklight.level()?.let { current ->
                VendorBacklight.setLevel(stepPercent(current, direction))
                return VendorBacklight.level()?.let { it / 100f }
            }
        }
        val current = level(context, probeSkyworth = false) ?: return null
        val percent = Math.round(current * 100)
        val next = stepPercent(percent, direction)
        val r = context.contentResolver
        val changhong = ChanghongPicture.usable(context)
        if (!changhong && !isTcl(context) && !usesXiaomiBacklight(context) && MitvPanel.usable(context)) {
            runCatching {
                // Start the relative step from the level Aerial set last: the middleware's getter is
                // animated, so a panel reading taken mid-step is only the seed of the first step
                // after a restart.
                val from = mitvLevel ?: MitvPanel.level(context) ?: storedLevel(context) ?: percent
                MitvPanel.setBacklight(context, from, next)
                mitvLevel = next
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putInt(KEY_MITV_LEVEL, next).apply()
            }
            // Return what was asked for rather than reading it back: the MiTV middleware animates
            // the panel and its getter reports the transient level, which made the slider jump.
            return next / 100f
        }
        runCatching {
            if (changhong) {
                ChanghongPicture.setBacklight(context, next)
            } else if (isTcl(context)) {
                TclPicture.setBacklight(context, next)
            } else if (usesXiaomiBacklight(context)) {
                if (Settings.Global.getString(r, XIAOMI_PANEL_BACKLIGHT) != null) Settings.Global.putInt(r, XIAOMI_PANEL_BACKLIGHT, next)
                Settings.Global.putInt(r, XIAOMI_BACKLIGHT, next)
            } else {
                val tianci = TianciBacklight.backlight(context)
                if (tianci != null) {
                    TianciBacklight.setBacklight(context, stepPercent(tianci, direction))
                    return TianciBacklight.backlight(context)?.let { it / 100f }
                }
                if (TianciBacklight.supported) return null
                val skyworth = SkyworthPicture.backlight(context)
                if (skyworth != null) {
                    SkyworthPicture.setBacklight(context, stepPercent(skyworth, direction))
                    return SkyworthPicture.backlight(context)?.let { it / 100f }
                }
                Settings.System.putInt(r, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(r, Settings.System.SCREEN_BRIGHTNESS, (next * 255 / 100).coerceAtLeast(1))
            }
        }
        return level(context, probeSkyworth = false)
    }
}

/**
 * JMGO / VIMGO projectors' light engine. com.jmgo.middleware.projector.JmGODlpManager is on the
 * boot class path, and get(512) / set(512, value) is exactly what the projector's own settings do
 * for 投影亮度 (LightBean.setSeekLight in com.jmgo.setting.x): a ten-step level kept as
 * 0, 11, 22 ... 88, 100, where 0 is the dimmest step and not a black screen — measured on a VIMGO
 * C1 Pro (mt5862, Android 9, firmware 1.1.31.19) by stepping it both ways and watching the picture.
 * The system screen_brightness is written there and the picture never moves (issue #1887).
 *
 * A plain app reaches it: the write was made from a locally signed APK with no permission, root or
 * system signature, and moved the light engine. The firmware does refuse third-party writes to its
 * own enabled_accessibility_services, but not to this service.
 *
 * Looked up once: a TV without the class must not pay a Class.forName per poll, and the middleware
 * does not appear after boot.
 */
private object JmgoDlp {
    /** The light engine's level in the middleware's settings table, as the projector writes it. */
    private const val LEVEL = 512

    private class Api(val manager: Any, val get: java.lang.reflect.Method, val set: java.lang.reflect.Method)

    @Volatile private var failed = false
    private var cached: Api? = null

    @Synchronized
    private fun api(context: Context): Api? {
        if (failed) return null
        cached?.let { return it }
        val api = runCatching {
            val clazz = Class.forName("com.jmgo.middleware.projector.JmGODlpManager")
            val manager = clazz.getMethod("getInstance", Context::class.java)
                .invoke(null, context.applicationContext) ?: return@runCatching null
            Api(
                manager = manager,
                get = clazz.getMethod("get", Int::class.javaPrimitiveType),
                set = clazz.getMethod("set", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType),
            )
        }.getOrNull()
        if (api == null) failed = true else cached = api
        return api
    }

    fun level(context: Context): Int? {
        val api = api(context) ?: return null
        return runCatching { api.get.invoke(api.manager, LEVEL) as Int }.getOrNull()?.takeIf { it in 0..100 }
    }

    fun setLevel(context: Context, value: Int) {
        val api = api(context) ?: return
        runCatching { api.set.invoke(api.manager, LEVEL, value.coerceIn(0, 100)) }
    }
}

private object TclPicture {
    private fun manager(context: Context): Any? = runCatching {
        Class.forName("com.tcl.tvmanager.TTvPictureManager")
            .getMethod("getInstance", Context::class.java)
            .invoke(null, context.applicationContext)
    }.getOrNull()

    private fun graphicBacklight(context: Context): Int? {
        val pm = manager(context) ?: return null
        return runCatching { pm.javaClass.getMethod("getGraphicBacklight").invoke(pm) as Int }
            .getOrNull()?.takeIf { it in 1..100 }
    }

    fun backlight(context: Context): Int? = graphicBacklight(context) ?: TclPq.backlight(context)

    fun setBacklight(context: Context, percent: Int) {
        if (graphicBacklight(context) == null && TclPq.backlight(context) != null) {
            TclPq.setBacklight(context, percent.coerceIn(1, 100))
            return
        }
        val pm = manager(context) ?: return
        pm.javaClass.getMethod("setGraphicBacklight", Int::class.javaPrimitiveType).invoke(pm, percent.coerceIn(1, 100))
    }
}

private object TclPq {
    private class Api(val manager: Any, val get: java.lang.reflect.Method, val set: java.lang.reflect.Method, val current: Any, val save: Any)

    @Volatile private var failed = false

    private fun api(context: Context): Api? {
        if (failed) return null
        return runCatching {
            val loader = context.applicationContext.classLoader
            val managerClass = Class.forName("com.tcl.tv.pq.TvBacklightManager", true, loader)
            val applyClass = Class.forName("com.tcl.tv.pq.EnApplyType", true, loader)
            val actClass = Class.forName("com.tcl.tv.pq.EnTclActType", true, loader)
            Api(
                manager = managerClass.getMethod("getInstance").invoke(null) ?: return null,
                get = managerClass.getMethod("getBacklight"),
                set = managerClass.getMethod("setBacklight", applyClass, Int::class.javaPrimitiveType, actClass),
                current = applyClass.getField("EN_APPLY_CURRENT").get(null)!!,
                save = actClass.getField("EN_TCL_ACT_EXEC_SAVE").get(null)!!,
            )
        }.getOrNull()
    }

    fun backlight(context: Context): Int? {
        val api = api(context) ?: return null
        return runCatching { api.get.invoke(api.manager) as Int }.getOrNull()?.takeIf { it in 1..100 }
    }

    fun setBacklight(context: Context, percent: Int) {
        val api = api(context) ?: return
        val ok = runCatching {
            api.set.invoke(api.manager, api.current, percent, api.save) == true && api.get.invoke(api.manager) as Int == percent
        }.getOrDefault(false)
        if (!ok) failed = true
    }
}

private object SkyworthPicture {
    private class Api(val api: Any, val get: java.lang.reflect.Method, val set: java.lang.reflect.Method)
    @Volatile private var failed = false
    private var cached: Api? = null

    fun isSkyworth(context: Context): Boolean =
        android.os.Build.MANUFACTURER.equals("Skyworth", ignoreCase = true) ||
            android.os.Build.BRAND.equals("Skyworth", ignoreCase = true) ||
            runCatching { context.packageManager.getPackageInfo("com.tianci.system", 0) }.isSuccess

    @Synchronized
    private fun api(context: Context): Api? {
        if (failed) return null
        cached?.let { return it }
        return runCatching {
            val paths = listOf(
                "/system/app/SkySystemService/SkySystemService.apk",
                "/system/app/SkySetting/SkySetting.apk",
            ).filter { java.io.File(it).exists() }
            check(paths.isNotEmpty()) { "No Tianci system APK found" }
            val dexPath = paths.joinToString(":")
            val loader = dalvik.system.PathClassLoader(dexPath, context.classLoader)
            val clazz = Class.forName("com.tianci.system.api.TCHotelApi", true, loader)
            val instance = runCatching {
                clazz.getMethod("getInstance", Context::class.java).invoke(null, context.applicationContext)
            }.getOrNull() ?: clazz.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(context.applicationContext)
            val get = clazz.getMethod("getBacklightAdjust")
            val set = clazz.getMethod("setBacklightAdjust", Int::class.javaPrimitiveType)
            Api(instance, get, set).also {
                cached = it
                android.util.Log.i("SkyworthPicture", "TCHotelApi initialized successfully from $dexPath")
            }
        }.getOrElse { e ->
            android.util.Log.w("SkyworthPicture", "API initialization failed: ${(e.cause ?: e).javaClass.simpleName}")
            failed = true
            null
        }
    }
    fun backlight(context: Context): Int? {
        if (!isSkyworth(context)) return null
        val a = api(context) ?: return null
        return runCatching {
            val v = a.get.invoke(a.api) as Int
            v.takeIf { it in 1..100 }
        }.getOrNull()
    }

    fun setBacklight(context: Context, percent: Int) {
        val a = api(context) ?: return
        runCatching { a.set.invoke(a.api, percent.coerceIn(1, 100)) }
    }
}
