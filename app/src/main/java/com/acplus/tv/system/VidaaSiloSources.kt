package com.acplus.tv.system

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.acplus.tv.R
import java.io.File

internal object VidaaSiloSources {
    private const val TAG = "AerialVidaaSources"
    private const val CONFIG = "/system/etc/silo_config.xml"
    // Shared with HisenseSources: one silo switch protocol, one copy of the constants.
    const val SWITCH_ACTION = "com.jamdeo.tv.policy.SILO_SWITCH_EVENT"
    const val SOURCE_EXTRA = "silo_input_src_id"
    private const val ID_PREFIX = "vidaa:"
    private const val LIVE_TV = 257

    private val HDMI_IDS = mapOf(1 to 1281, 2 to 1282)

    private val physical = Regex("<physical_inputs>(.*?)</physical_inputs>", RegexOption.DOT_MATCHES_ALL)
    private val silo = Regex("<silo\\s+name=\"([^\"]+)\"[^>]*>(.*?)</silo>", RegexOption.DOT_MATCHES_ALL)
    private val type = Regex("<type>\\s*([A-Z_]+)\\s*</type>")
    private val input = Regex("<input>\\s*HDMI\\s*(\\d+)\\s*</input>", RegexOption.IGNORE_CASE)

    fun load(context: Context): List<TvSource> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) return emptyList()
        if (runCatching { context.packageManager.getPackageInfo("com.hisense.tv.tiletransition", 0) }.isSuccess) return emptyList()
        val file = File(CONFIG)
        if (!file.canRead()) return emptyList()
        val xml = runCatching { file.readText() }.onFailure { Log.w(TAG, "could not read $CONFIG", it) }.getOrNull() ?: return emptyList()
        val block = physical.find(xml)?.groupValues?.get(1) ?: return emptyList()
        val current = lastSource()
        val hdmi = silo.findAll(block).mapNotNull { m ->
            val body = m.groupValues[2]
            if (type.find(body)?.groupValues?.get(1) != "HDMI") return@mapNotNull null
            val number = input.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val id = HDMI_IDS[number] ?: return@mapNotNull null
            source(id, "HDMI $number", SourceKind.Hdmi, current)
        }.distinctBy { it.id }.sortedBy { it.label }.toList()
        if (hdmi.isEmpty()) return emptyList()
        return hdmi + source(LIVE_TV, context.getString(R.string.input_live_tv), SourceKind.Tuner, current)
    }

    private fun source(id: Int, label: String, kind: SourceKind, current: Int) = TvSource(
        id = "$ID_PREFIX$id",
        label = label,
        kind = kind,
        connected = kind == SourceKind.Hdmi && current == id,
        deviceName = null,
        intent = Intent(SWITCH_ACTION).putExtra(SOURCE_EXTRA, id),
    )

    fun open(context: Context, intent: Intent): Boolean {
        if (intent.action != SWITCH_ACTION || intent.`package` != null || intent.component != null ||
            intent.getIntExtra(SOURCE_EXTRA, 0) !in HDMI_IDS.values + LIVE_TV) return false
        if (!File(CONFIG).canRead()) {
            Log.w(TAG, "silo config is not readable; not claiming the source switch worked")
            return false
        }
        context.sendBroadcast(Intent(intent))
        return true
    }

    private fun lastSource(): Int = SystemProbe.prop("persist.sys.last_source")?.toIntOrNull() ?: 0
}
