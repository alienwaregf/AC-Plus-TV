package com.acplus.tv.tmdb

/**
 * Small shared TMDB helpers: the poster/logo language chain and the
 * v3/v4 key check. Both used to be copied in several places and had
 * already drifted apart in comments; they live here once now.
 */
object TmdbUtil {

    /**
     * Poster/logo language preference: zh-CN -> zh-SG -> zh-HK -> zh-TW ->
     * en-US -> ja-JP, matched exactly (a poster tagged with only the
     * language and no region does not count as any of these).
     * Any other language (including other Chinese) is skipped.
     */
    fun posterRank(lang: String, region: String): Int? = when {
        lang == "zh" && region == "CN" -> 0
        lang == "zh" && region == "SG" -> 1
        lang == "zh" && region == "HK" -> 2
        lang == "zh" && region == "TW" -> 3
        lang == "en" && region == "US" -> 4
        lang == "ja" && region == "JP" -> 5
        else -> null
    }

    /**
     * A TMDB v4 key is a JWT, which always starts with "eyJ";
     * v3 keys are 32 hex characters. v4 keys go in the
     * Authorization header, v3 keys in the api_key query parameter.
     */
    fun isV4Key(key: String): Boolean = key.startsWith("eyJ")
}
