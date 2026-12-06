// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.exec

import java.net.HttpURLConnection
import java.net.URL

data class HttpResponse(val code: Int, val body: String, val headers: Map<String, String>)

interface HttpClient {
    fun request(method: String, url: String, headers: Map<String, String> = emptyMap(),
                body: String? = null, timeoutMs: Int = 30_000): HttpResponse
}

/** java.net based client: works on Android and on the JVM, no extra dependency. */
class UrlConnectionHttp(private val maxBodyBytes: Int = 2_000_000) : HttpClient {
    override fun request(method: String, url: String, headers: Map<String, String>, body: String?,
                         timeoutMs: Int): HttpResponse {
        val u = URL(url)
        require(u.protocol == "http" || u.protocol == "https") { "only http(s) URLs are supported" }
        val c = u.openConnection() as HttpURLConnection
        try {
            c.requestMethod = method.uppercase()
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null && method.uppercase() !in setOf("GET", "HEAD")) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val bytes = stream?.use { s ->
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (buf.size() < maxBodyBytes) {
                    val n = s.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                }
                buf.toByteArray()
            } ?: ByteArray(0)
            val hdrs = c.headerFields.filterKeys { it != null }.mapValues { it.value.joinToString(", ") }
            return HttpResponse(code, String(bytes, Charsets.UTF_8), hdrs)
        } finally {
            c.disconnect()
        }
    }
}
