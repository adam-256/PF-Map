package com.pfmap.app.data

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class HttpException(val code: Int, val body: String) : IOException("HTTP $code")

object Http {
    /** Descriptive agent string; Wikimedia and Overpass ask clients to identify themselves. */
    @Volatile var userAgent = "CloudWandering/1.0 (+https://github.com/adam-256/pf-map)"

    fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 20_000): String =
        request("GET", url, null, headers, timeoutMs).toString(Charsets.UTF_8)

    fun getBytes(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 20_000): ByteArray =
        request("GET", url, null, headers, timeoutMs)

    fun post(url: String, body: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 20_000): String =
        request("POST", url, body, mapOf("Content-Type" to "application/json") + headers, timeoutMs).toString(Charsets.UTF_8)

    private fun request(method: String, url: String, body: String?, headers: Map<String, String>, timeoutMs: Int): ByteArray {
        var target = url
        repeat(5) { // follow redirects manually so https->https cross-host hops (GitHub release assets) work
            val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs * 3
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/json, */*")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (body != null) {
                    doOutput = true
                    outputStream.use { it.write(body.toByteArray()) }
                }
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: throw HttpException(code, "redirect without location")
                    target = URL(URL(target), loc).toString()
                    return@repeat
                }
                if (code !in 200..299) {
                    val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    throw HttpException(code, err)
                }
                return conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Too many redirects for $url")
    }
}
