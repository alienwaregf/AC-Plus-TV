package com.acplus.tv.settings

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Optional Bilibili QR login for unlocking 1080p (qn=80) official trailers in China mode.
 * Encrypted at rest with AndroidKeyStore AES-256-GCM (API 23+); session-only on API 21-22.
 */
object BilibiliLogin {
    private const val TAG = "BilibiliLogin"
    private const val PREFS = "bilibili_login"
    private const val KEY_IV = "iv"
    private const val KEY_DATA = "data"
    private const val KEY_ALIAS = "acplus_bilibili_login"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private val COOKIE_NAMES = setOf(
        "SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5",
        "sid", "buvid3", "b_nut",
    )

    var loggedIn by mutableStateOf(false)
        private set

    private var app: Context? = null
    @Volatile
    private var memoryCookie: String = ""

    @Synchronized
    fun init(context: Context) {
        if (app == null) app = context.applicationContext
        if (memoryCookie.isBlank()) memoryCookie = loadCookie()
        loggedIn = memoryCookie.contains("SESSDATA=")
    }

    @Synchronized
    fun cookieHeader(): String {
        if (memoryCookie.isBlank()) memoryCookie = loadCookie()
        loggedIn = memoryCookie.contains("SESSDATA=")
        return if (loggedIn) memoryCookie else ""
    }

    @Synchronized
    fun logout() {
        memoryCookie = ""
        loggedIn = false
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.clear()?.apply()
    }

    data class QrSession(val url: String, val key: String)

    enum class PollState { Waiting, Scanned, Expired, Success, Error }

    fun createQrSync(): QrSession? = runCatching {
        val (body, _) = httpGet("https://passport.bilibili.com/x/passport-login/web/qrcode/generate")
        val root = JSONObject(body)
        if (root.optInt("code", -1) != 0) return@runCatching null
        val data = root.optJSONObject("data") ?: return@runCatching null
        val url = data.optString("url", "").trim()
        val key = data.optString("qrcode_key", "").trim()
        if (!url.startsWith("https://") || key.isBlank()) null else QrSession(url, key)
    }.onFailure { Log.w(TAG, "QR generate failed: ${it.message}") }.getOrNull()

    fun pollSync(key: String): PollState = runCatching {
        val (body, setCookies) = httpGet(
            "https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=${URLEncoder.encode(key, "UTF-8")}",
        )
        val root = JSONObject(body)
        if (root.optInt("code", -1) != 0) return@runCatching PollState.Error
        val data = root.optJSONObject("data") ?: return@runCatching PollState.Error
        when (data.optInt("code", -1)) {
            86101 -> PollState.Waiting
            86090 -> PollState.Scanned
            86038 -> PollState.Expired
            0 -> {
                val cookie = extractCookie(setCookies, data.optString("url", ""))
                if (cookie.contains("SESSDATA=")) {
                    saveCookie(cookie)
                    PollState.Success
                } else {
                    PollState.Error
                }
            }
            else -> PollState.Error
        }
    }.onFailure { Log.w(TAG, "QR poll failed: ${it.message}") }.getOrDefault(PollState.Error)

    private fun httpGet(url: String): Pair<String, List<String>> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 6_000
        c.readTimeout = 8_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Referer", "https://passport.bilibili.com/login")
        c.setRequestProperty("Accept", "application/json")
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val cookies = c.headerFields.entries
                .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                .flatMap { it.value.orEmpty() }
            return c.inputStream.use { it.readBytes().decodeToString() } to cookies
        } finally {
            c.disconnect()
        }
    }

    private fun extractCookie(setCookies: List<String>, url: String): String {
        val map = LinkedHashMap<String, String>()
        for (header in setCookies) {
            val first = header.substringBefore(";").trim()
            val eq = first.indexOf('=')
            if (eq <= 0) continue
            val name = first.substring(0, eq).trim()
            val value = first.substring(eq + 1).trim()
            if (name in COOKIE_NAMES && value.isNotEmpty()) map[name] = value
        }
        if ("SESSDATA" !in map && url.isNotBlank()) {
            val query = url.substringAfter("?", "")
            for (piece in query.split("&")) {
                val eq = piece.indexOf('=')
                if (eq <= 0) continue
                val name = runCatching { URLDecoder.decode(piece.substring(0, eq), "UTF-8") }.getOrDefault(piece.substring(0, eq))
                val value = runCatching { URLDecoder.decode(piece.substring(eq + 1), "UTF-8") }.getOrDefault("")
                if (name in COOKIE_NAMES && value.isNotEmpty()) map[name] = value
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    @Synchronized
    private fun saveCookie(cookie: String) {
        memoryCookie = cookie
        loggedIn = cookie.contains("SESSDATA=")
        val context = app ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val encrypted = cipher.doFinal(cookie.toByteArray(Charsets.UTF_8))
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .putString(KEY_DATA, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .apply()
        }.onFailure { Log.w(TAG, "cookie store failed: ${it.message}") }
    }

    @Synchronized
    private fun loadCookie(): String {
        val context = app ?: return ""
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return ""
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val iv = prefs.getString(KEY_IV, null) ?: return ""
        val data = prefs.getString(KEY_DATA, null) ?: return ""
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
        }.onFailure {
            Log.w(TAG, "cookie load failed, clearing: ${it.message}")
            prefs.edit().clear().apply()
        }.getOrDefault("")
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}
