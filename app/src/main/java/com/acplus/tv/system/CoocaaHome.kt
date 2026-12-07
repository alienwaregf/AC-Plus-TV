package com.acplus.tv.system

import android.content.ComponentName
import android.content.Context
import java.io.File

object CoocaaHome {
    fun launcher(context: Context): ComponentName? {
        val named = "${SystemProbe.prop("persist.service.homepage.pkg").orEmpty()}/${SystemProbe.prop("persist.service.homepage.cls").orEmpty()}"
        return sequenceOf(defaultHomepage(), named)
            .mapNotNull { it?.let(ComponentName::unflattenFromString) }
            .firstOrNull { isLauncher(context, it) }
    }

    fun modeScreen(context: Context): ComponentName? {
        val pkg = SystemProbe.prop("persist.service.homepage.pkg").orEmpty()
        val cls = SystemProbe.prop("persist.service.model.cls").orEmpty()
        if (pkg.isEmpty() || !cls.contains('.')) return null
        return ComponentName(pkg, cls).takeIf { isLauncher(context, it) }
    }

    fun isLauncher(context: Context, component: ComponentName): Boolean =
        component.packageName.isNotEmpty() && component.className.isNotEmpty() &&
            component.packageName != context.packageName &&
            runCatching { context.packageManager.getActivityInfo(component, 0) }.isSuccess

    private fun defaultHomepage(): String? = runCatching {
        val model = SystemProbe.prop("ro.build.skymodel").orEmpty()
        val type = SystemProbe.prop("ro.build.skytype").orEmpty()
        if (model.isEmpty() || type.isEmpty()) return null
        val base = File("/system/pcfg/${model}_$type")
        val panel = SystemProbe.prop("persist.sys.panel_size").orEmpty()
        val param = SystemProbe.prop("third.get.panel.param").orEmpty()
        val dirs = buildList {
            if (panel.isNotEmpty()) {
                if (param.isNotEmpty()) add(File(base, "${panel}_$param"))
                add(File(base, panel))
            }
            add(base)
        }
        val file = dirs.map { File(it, "config/general_config.xml") }.firstOrNull { it.canRead() } ?: return null
        Regex("""name="DEFAULT_HOMEPAGE"\s+value="([^"]+)"""").find(file.readText())?.groupValues?.get(1)
    }.getOrNull()

}
