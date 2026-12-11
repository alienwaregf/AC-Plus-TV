package com.acplus.tv.system

import android.content.Context

internal object HisenseLaserPanel {
    const val LEVEL_MAX = 10

    private const val BACKLIGHT_MODE_CUSTOM = 0

    private val tvManager by lazy { runCatching { Class.forName("com.jamdeo.tv.TvManager") }.getOrNull() }

    @Volatile
    private var cached: Any? = null

    private fun pictureManager(context: Context): Any? {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val cls = tvManager ?: return null
            val pm = runCatching {
                val tv = cls.getMethod("getInstance").invoke(null) ?: return null
                tv.javaClass.getMethod("getPictureManager", Context::class.java)
                    .invoke(tv, context.applicationContext)
            }.getOrNull() ?: return null
            cached = pm
            return pm
        }
    }

    private fun method(on: Any, name: String, vararg args: Class<*>): java.lang.reflect.Method? =
        runCatching { on.javaClass.getMethod(name, *args) }.getOrNull()

    /**
     * The raw 0..10 level, or null where this set does not answer as a laser one. Looked up on
     * every call rather than once: just after boot the picture service may not be bound yet, and a
     * set taken for one without a laser level would keep no slider all day.
     */
    private fun rawLevel(context: Context): Int? {
        val pm = pictureManager(context) ?: return null

        // The laser light path's own call: present on laser sets, absent on the others.
        if (method(pm, "getLaserOverLapOrCL0Mode") == null) return null

        val level = runCatching { method(pm, "getCustomBacklight")?.invoke(pm) as? Int }.getOrNull()

        return level?.takeIf { it in 0..LEVEL_MAX }.also { if (it != null) active = true }
    }

    @Volatile
    var active: Boolean = false
        private set

    fun usable(context: Context): Boolean = rawLevel(context) != null

    fun level(context: Context): Float? = rawLevel(context)?.let { it / LEVEL_MAX.toFloat() }

    fun step(current: Float, direction: Int): Float {
        val now = Math.round(current * LEVEL_MAX)
        val next = (now + if (direction > 0) 1 else -1).coerceIn(0, LEVEL_MAX)
        return next / LEVEL_MAX.toFloat()
    }

    /** Writes [level], choosing the custom picture mode first so the preset does not drop it. */
    fun setLevel(context: Context, level: Float) {
        val pm = pictureManager(context) ?: return

        val target = Math.round(level.coerceIn(0f, 1f) * LEVEL_MAX)
        val int = Int::class.javaPrimitiveType ?: return

        runCatching {
            method(pm, "setBacklightMode", int)?.invoke(pm, BACKLIGHT_MODE_CUSTOM)
            method(pm, "setCustomBacklight", int)?.invoke(pm, target)
        }
    }

}
