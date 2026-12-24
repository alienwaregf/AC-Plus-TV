package com.acplus.tv.tmdb

import com.acplus.tv.settings.AerialSettings
import com.acplus.tv.settings.TmdbLanguage

/**
 * Shared TMDB helpers: single source of truth for poster/logo/trailer language
 * ranking, query language lists, proxy URLs, and v3/v4 key detection.
 */
object TmdbUtil {

    private fun normalizeLang(lang: String): String =
        lang.trim().substringBefore('-').lowercase().takeUnless { it.isEmpty() || it == "null" }.orEmpty()

    /**
     * Exact include_image_language query value (within TMDB's 5-language cap,
     * including "null" for language-less backdrops).
     */
    fun includeImageLanguages(
        originalLanguage: String = "",
        preferred: TmdbLanguage = AerialSettings.tmdbLanguage,
    ): String {
        val list = LinkedHashSet<String>()
        val orig = normalizeLang(originalLanguage)
        when (preferred) {
            TmdbLanguage.ZhHans, TmdbLanguage.ZhHant -> {
                list += "zh"
                if (orig.isNotEmpty()) list += orig
                list += "en"
            }
            TmdbLanguage.En -> list += "en"
            TmdbLanguage.Ja -> { list += "ja"; list += "en" }
            TmdbLanguage.Ko -> { list += "ko"; list += "en" }
            TmdbLanguage.Ar -> { list += "ar"; list += "en" }
        }
        list += "null"
        return list.take(5).joinToString(",")
    }

    fun includePosterLanguages(
        originalLanguage: String = "",
        preferred: TmdbLanguage = AerialSettings.tmdbLanguage,
    ): String {
        val list = LinkedHashSet<String>()
        val orig = normalizeLang(originalLanguage)
        when (preferred) {
            TmdbLanguage.ZhHans, TmdbLanguage.ZhHant -> {
                list += "zh"
                if (orig.isNotEmpty()) list += orig
                list += "en"
            }
            TmdbLanguage.En -> list += "en"
            TmdbLanguage.Ja -> { list += "ja"; list += "en" }
            TmdbLanguage.Ko -> { list += "ko"; list += "en" }
            TmdbLanguage.Ar -> { list += "ar"; list += "en" }
        }
        return list.take(5).joinToString(",")
    }

    fun includeVideoLanguages(
        originalLanguage: String = "",
        preferred: TmdbLanguage = AerialSettings.tmdbLanguage,
    ): String {
        val tag = preferred.tmdbTag
        val baseLang = tag.substringBefore('-').lowercase()
        val orig = normalizeLang(originalLanguage)
        val list = LinkedHashSet<String>()
        if (preferred == TmdbLanguage.ZhHans || preferred == TmdbLanguage.ZhHant) {
            if (preferred == TmdbLanguage.ZhHans) list += "zh-CN"
            list += "zh"
            if (orig.isNotEmpty()) list += orig
            list += "en-US"
            list += "en"
        } else {
            list += tag
            list += baseLang
            if (orig.isNotEmpty()) list += orig
            list += "en"
        }
        return list.take(5).joinToString(",")
    }

    /**
     * Unified TMDB poster / logo language priority driven by the TV's system language:
     * - ZhHans: zh-CN -> zh -> originalLanguage -> en-US
     * - ZhHant: zh -> originalLanguage -> en-US
     * - En:     en-US -> en
     * - Ja:     ja-JP -> ja -> en-US -> en
     * - Ko:     ko-KR -> ko -> en-US -> en
     * - Ar:     ar-SA -> ar -> en-US -> en
     */
    fun posterRank(
        lang: String,
        region: String,
        originalLanguage: String = "",
        preferred: TmdbLanguage = AerialSettings.tmdbLanguage,
    ): Int? {
        val l = lang.trim().lowercase()
        if (l.isEmpty() || l == "null") return null
        val r = region.trim().uppercase().takeUnless { it.isEmpty() || it == "NULL" }
        val orig = normalizeLang(originalLanguage)
        return when (preferred) {
            TmdbLanguage.ZhHans -> when {
                l == "zh" && r == "CN" -> 0
                l == "zh" -> 1
                orig.isNotEmpty() && l == orig -> 2
                l == "en" && r == "US" -> 3
                else -> null
            }
            TmdbLanguage.ZhHant -> when {
                l == "zh" -> 0
                orig.isNotEmpty() && l == orig -> 1
                l == "en" && r == "US" -> 2
                else -> null
            }
            TmdbLanguage.En -> when {
                l == "en" && r == "US" -> 0
                l == "en" -> 1
                else -> null
            }
            TmdbLanguage.Ja -> when {
                l == "ja" && r == "JP" -> 0
                l == "ja" -> 1
                l == "en" && r == "US" -> 2
                l == "en" -> 3
                else -> null
            }
            TmdbLanguage.Ko -> when {
                l == "ko" && r == "KR" -> 0
                l == "ko" -> 1
                l == "en" && r == "US" -> 2
                l == "en" -> 3
                else -> null
            }
            TmdbLanguage.Ar -> when {
                l == "ar" && r == "SA" -> 0
                l == "ar" -> 1
                l == "en" && r == "US" -> 2
                l == "en" -> 3
                else -> null
            }
        }
    }

    /**
     * Unified TMDB trailer language priority:
     * - ZhHans: zh-CN -> zh -> originalLanguage -> en-US -> en -> any
     * - ZhHant: zh -> originalLanguage -> en-US -> en -> any
     * - Other:  sysExact -> sysLang -> originalLanguage -> en-US -> en -> any
     */
    fun trailerRank(
        lang: String,
        region: String,
        originalLanguage: String = "",
        preferred: TmdbLanguage = AerialSettings.tmdbLanguage,
    ): Int {
        if (preferred == TmdbLanguage.ZhHans || preferred == TmdbLanguage.ZhHant) {
            posterRank(lang, region, originalLanguage, preferred)?.let { return it }
            val l = lang.trim().lowercase()
            return if (l == "en") 4 else 5
        }
        val l = lang.trim().lowercase()
        val r = region.trim().uppercase().takeUnless { it.isEmpty() || it == "NULL" }
        val sysLang = preferred.tmdbTag.substringBefore('-').lowercase()
        val sysRegion = preferred.tmdbTag.substringAfter('-', "").uppercase()
        val orig = normalizeLang(originalLanguage)
        return when {
            l == sysLang && sysRegion.isNotEmpty() && r == sysRegion -> 0
            l == sysLang -> 1
            orig.isNotEmpty() && l == orig -> 2
            l == "en" && r == "US" -> 3
            l == "en" -> 4
            else -> 5
        }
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
