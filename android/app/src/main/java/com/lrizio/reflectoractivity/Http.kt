package com.lrizio.reflectoractivity

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

object Http {
    const val UA = "reflector-activity/0.1 (personal local tool)"

    /** Plain GET that follows redirects (including http -> https, which HttpURLConnection won't do itself). */
    fun get(url: String, timeoutMs: Int): String {
        var u = url
        for (hop in 0 until 5) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", UA)
            try {
                val code = c.responseCode
                if (code in 301..308 && code != 304) {
                    val loc = c.getHeaderField("Location") ?: throw IOException("redirect without location")
                    u = URL(URL(u), loc).toString()
                    continue
                }
                if (code !in 200..299) throw IOException("HTTP $code")
                return c.inputStream.bufferedReader().use { it.readText() }
            } finally { c.disconnect() }
        }
        throw IOException("too many redirects")
    }
}
