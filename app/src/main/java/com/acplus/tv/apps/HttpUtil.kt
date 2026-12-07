package com.acplus.tv.apps

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Shared HTTP helpers for the Top Shelf subscription fetchers
 * (YoutubeSubs, BilibiliSubs, HuyaSubs) and TopShelf image downloads.
 *
 * Each fetcher used to carry its own copy of openGet / readCapped /
 * the Chrome user agent, and the copies had already drifted apart:
 * TopShelf's readCapped rejects over-size bodies while the fetchers'
 * copies silently truncate. Both behaviours are kept here as two
 * clearly-named functions sharing one read loop.
 */
object HttpUtil {

    /** Desktop Chrome user agent used for JSON/API fetches. */
    const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

    /** GET with 8 s timeouts and the JSON headers every fetcher uses. */
    fun openGet(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
        conn.setRequestProperty("User-Agent", USER_AGENT)
        return conn
    }

    /**
     * Reads at most [max] bytes; stops silently at the cap and returns
     * what was read (truncated result). Subscription fetchers use this:
     * a truncated page just parses as less content.
     */
    fun readCapped(stream: InputStream, max: Int): ByteArray {
        val bytes = readUpTo(stream, max)
        return if (bytes.size > max) bytes.copyOf(max) else bytes
    }

    /**
     * Reads at most [max] bytes; returns null when the stream holds more
     * than [max]. Image downloads use this: an over-size image is rejected
     * outright instead of being kept half-downloaded.
     */
    fun readCappedStrict(stream: InputStream, max: Int): ByteArray? {
        val bytes = readUpTo(stream, max)
        return if (bytes.size > max) null else bytes
    }

    /**
     * Reads up to max + 1 bytes, so callers can tell "over the cap"
     * from "exactly at it" without a second read.
     */
    private fun readUpTo(stream: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total <= max) {
            val n = stream.read(buf, 0, minOf(buf.size, max + 1 - total))
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}
