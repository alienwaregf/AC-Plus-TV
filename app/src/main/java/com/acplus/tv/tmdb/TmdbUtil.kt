package com.acplus.tv.tmdb

import com.acplus.tv.settings.AerialSettings
import com.acplus.tv.settings.TmdbLanguage

/**
 * Small shared TMDB helpers: the poster/logo language chain and the
 * v3/v4 key check.
 */
object TmdbUtil {

    /**
     * Exact include_image_language query value (within TMDB's 5-language cap,
     * including "null" for language-less backdrops).
     */
    fun includeImageLanguages(preferred: TmdbLanguage = AerialSettings.tmdbLanguage): String = when (preferred) {
        TmdbLanguage.ZhHans, TmdbLanguage.ZhHant -> "zh,en,null"
        TmdbLanguage.En -> "en,null"
        TmdbLanguage.Ja -> "ja,en,null"
        TmdbLanguage.Ko -> "ko,en,null"
        TmdbLanguage.Ar -> "ar,en,null"
    }

    fun includePosterLanguages(preferred: TmdbLanguage = AerialSettings.tmdbLanguage): String = when (preferred) {
        TmdbLanguage.ZhHans, TmdbLanguage.ZhHant -> "zh,en"
        TmdbLanguage.En -> "en"
        TmdbLanguage.Ja -> "ja,en"
        TmdbLanguage.Ko -> "ko,en"
        TmdbLanguage.Ar -> "ar,en"
    }

    /**
     * Strict exact poster/logo language preference driven by the TV's system language:
     * - ZhHans: zh-CN -> zh-SG -> zh-HK -> zh-TW -> en-US
     * - ZhHant: zh-HK -> zh-TW -> zh-CN -> zh-SG -> en-US
     * - En:     en-US -> en
     * - Ja:     ja-JP -> ja -> en-US -> en
     * - Ko:     ko-KR -> ko -> en-US -> en
     * - Ar:     ar-SA -> ar -> en-US -> en
     */
    fun posterRank(
        lang: String,
        region: String,
        preferred: TmdbLanguage = AerialSettings.tmdbLanguage,
    ): Int? {
        val l = lang.trim().lowercase()
        if (l.isEmpty() || l == "null") return null
        val r = region.trim().uppercase().takeUnless { it.isEmpty() || it == "NULL" }
        val tag = if (r != null) "$l-$r" else l
        val chain = when (preferred) {
            TmdbLanguage.ZhHans -> listOf("zh-CN", "zh-SG", "zh-HK", "zh-TW", "en-US")
            TmdbLanguage.ZhHant -> listOf("zh-HK", "zh-TW", "zh-CN", "zh-SG", "en-US")
            TmdbLanguage.En -> listOf("en-US", "en")
            TmdbLanguage.Ja -> listOf("ja-JP", "ja", "en-US", "en")
            TmdbLanguage.Ko -> listOf("ko-KR", "ko", "en-US", "en")
            TmdbLanguage.Ar -> listOf("ar-SA", "ar", "en-US", "en")
        }
        val idx = chain.indexOf(tag)
        return if (idx >= 0) idx else null
    }

    /**
     * A TMDB v4 key is a JWT, which always starts with "eyJ";
     * v3 keys are 32 hex characters. v4 keys go in the
     * Authorization header, v3 keys in the api_key query parameter.
     */
    fun isV4Key(key: String): Boolean = key.startsWith("eyJ")

    fun apiBase(): String =
        "${AerialSettings.tmdbApiProxy.ifBlank { "https://api.themoviedb.org" }}/3"

    fun imageBase(size: String): String =
        "${AerialSettings.tmdbImageProxy.ifBlank { "https://image.tmdb.org" }}/t/p/$size"

    fun providerBase(): String =
        "${AerialSettings.tmdbImageProxy.ifBlank { "https://media.themoviedb.org" }}/t/p/h60"
}
