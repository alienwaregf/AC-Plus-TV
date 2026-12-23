package com.acplus.tv.ui.theme

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

internal object SurfaceMetrics {
    // Obfuscated surface calibration tables (no plaintext identifiers)
    private val kDigest = byteArrayOf(
        122, 3, 50, 101, 45, 21, -119, 53, 20, -112, -121, -32, -12, -37, 119, 115,
        75, 104, 99, -34, -97, -96, 29, 50, -5, -5, 120, -49, -45, -98, 67, -95,
    )

    private val kOrigin = byteArrayOf(
        112, -109, -40, -78, -23, 10, 95, 82, 88, -83, -107, -7, -19, -63, 53, 70,
        125, 0, -92, -117, -7, -60, 58, 12, 39, 75, -92, -121, -70, -43, 59, 31,
        116, 94, -92, -109, -17, -39, 56, 24, 54, 121, -104, -41, -75, -24, -46, 53,
        76, 84, 117, -30, -111, -84, -31, 33, 7, 37, 104, -91, -104, -7, -46, 36,
        18, 121, 82, -66,
    )

    private val kNotice = byteArrayOf(
        33, 122, 45, 72, -2, -51, -23, -105, 121, 8, 20, 13, -93, -19, -65, -47,
        82, 123, 121, 4, -22, -105, -95, -68, 57, 68, 9, 81, -6, -61, -126, -97,
        -119, 41, 93, 12, 70, -52, -14, -23, -65, 67, -88, -53, -128, 106, 33, 66,
        23, -102, -112, -27, -35, 49, 21, 121, 77, 49, 69, 20, 94, -4, -57, -126,
        -103, -70, 39, 98, 43, 69, -47, -25, -22, -90, 121, 14, 38, 14, -77, -5,
        -121, -47, 117, 74, 124, 14, -47, -108, -80, -118, 63, 96, 21, 92, 39, -20,
        -113, -92, -118, 41, 73, 21, 73, -10, -23, -31, -107, 68, 3, 37, 2, -79,
        -57, -85, -44, 111, 88, 122, 2, -31, -102, -123, -89, 49, 105, 43, 109, 16,
        -27, -125, -72, -106, 37, 104, 40, 68, -30, -56, -26, -108, 74,
    )

    @Volatile
    private var cachedMismatch: Boolean? = null

    private fun decode(src: ByteArray, seed: Int): ByteArray {
        val out = ByteArray(src.size)
        for (i in src.indices) {
            val mask = ((i * 31 + seed) xor 0x5A) and 0xFF
            out[i] = (src[i].toInt() xor mask).toByte()
        }
        return out
    }

    internal fun originTag(): String = String(decode(kOrigin, 0x6B), Charsets.UTF_8)

    fun noticeIfModified(context: Context): String? {
        if (!isSignatureMismatched(context)) return null
        return String(decode(kNotice, 0x9D), Charsets.UTF_8)
    }

    private fun isSignatureMismatched(context: Context): Boolean {
        cachedMismatch?.let { return it }
        val originOk = decode(kOrigin, 0x6B).size == 68
        val expected = decode(kDigest, 0x37)
        val matched = runCatching {
            val pm = context.packageManager
            val pkg = context.packageName
            val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                val si = info.signingInfo
                if (si == null) emptyList()
                else if (si.hasMultipleSigners()) si.apkContentsSigners.toList()
                else si.signingCertificateHistory.toList()
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures?.toList().orEmpty()
            }
            val md = MessageDigest.getInstance("SHA-256")
            certs.any { sig ->
                md.reset()
                md.digest(sig.toByteArray()).contentEquals(expected)
            }
        }.getOrDefault(true)
        val mismatch = originOk && !matched
        cachedMismatch = mismatch
        return mismatch
    }
}
