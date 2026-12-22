package com.tracewayapp.symbols

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

object TracewaySymbols {
    /** Traceway Cloud: where mappings go unless `traceway.url` names a self-hosted server. */
    const val DEFAULT_URL = "https://cloud.tracewayapp.com"

    private val CRLF = "\r\n".toByteArray(Charsets.US_ASCII)

    data class Part(
        val field: String,
        val filename: String?,
        val contentType: String?,
        val bytes: ByteArray? = null,
        val file: File? = null,
    ) {
        init {
            require((bytes != null) xor (file != null)) { "Part requires exactly one of bytes or file" }
        }

        internal val contentLength: Long get() = bytes?.size?.toLong() ?: file!!.length()

        internal fun openStream(): InputStream =
            if (bytes != null) ByteArrayInputStream(bytes) else file!!.inputStream()

        internal fun writeTo(out: OutputStream) {
            if (bytes != null) {
                out.write(bytes)
            } else {
                file!!.inputStream().use { it.copyTo(out) }
            }
        }
    }

    fun deriveProguardUuid(seed: String): String =
        UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString()

    fun textPart(field: String, value: String) = Part(field, null, null, bytes = value.toByteArray(Charsets.UTF_8))

    fun filePart(field: String, file: File, contentType: String) =
        Part(field, file.name, contentType, file = file)

    private fun sanitizeHeader(value: String): String =
        value.replace("\r", "").replace("\n", "").replace("\"", "%22")

    private fun partHeader(boundary: String, p: Part): ByteArray {
        val sb = StringBuilder()
        sb.append("--").append(boundary).append("\r\n")
        sb.append("Content-Disposition: form-data; name=\"").append(sanitizeHeader(p.field)).append('"')
        if (p.filename != null) sb.append("; filename=\"").append(sanitizeHeader(p.filename)).append('"')
        sb.append("\r\n")
        if (p.contentType != null) sb.append("Content-Type: ").append(sanitizeHeader(p.contentType)).append("\r\n")
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun closingBoundary(boundary: String): ByteArray = "--$boundary--\r\n".toByteArray(Charsets.UTF_8)

    internal fun multipartContentLength(boundary: String, parts: List<Part>): Long {
        var total = 0L
        for (p in parts) {
            total += partHeader(boundary, p).size
            total += p.contentLength
            total += CRLF.size
        }
        total += closingBoundary(boundary).size
        return total
    }

    private fun multipartInputStream(boundary: String, parts: List<Part>): InputStream {
        val factories = ArrayList<() -> InputStream>(parts.size * 3 + 1)
        for (p in parts) {
            val header = partHeader(boundary, p)
            factories.add { ByteArrayInputStream(header) }
            factories.add { p.openStream() }
            factories.add { ByteArrayInputStream(CRLF) }
        }
        val closing = closingBoundary(boundary)
        factories.add { ByteArrayInputStream(closing) }
        return object : InputStream() {
            private var index = 0
            private var current: InputStream? = null

            private fun ensureOpen(): InputStream? {
                while (current == null && index < factories.size) {
                    current = factories[index++]()
                }
                return current
            }

            override fun read(): Int {
                val buf = ByteArray(1)
                return if (read(buf, 0, 1) == -1) -1 else buf[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (true) {
                    val s = ensureOpen() ?: return -1
                    val n = s.read(b, off, len)
                    if (n >= 0) return n
                    s.close()
                    current = null
                }
            }

            override fun close() {
                current?.close()
                current = null
                index = factories.size
            }
        }
    }

    fun writeMultipartBody(boundary: String, parts: List<Part>, out: OutputStream) {
        for (p in parts) {
            out.write(partHeader(boundary, p))
            p.writeTo(out)
            out.write(CRLF)
        }
        out.write(closingBoundary(boundary))
    }

    fun buildMultipartBody(boundary: String, parts: List<Part>): ByteArray {
        val out = ByteArrayOutputStream()
        writeMultipartBody(boundary, parts, out)
        return out.toByteArray()
    }

    /** The server [configured] names (`traceway.url`), or Traceway Cloud when it is absent or blank. */
    fun resolveUrl(configured: String?): String = configured?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_URL

    fun uploadEndpoint(url: String): String {
        val raw = url.trim().substringBefore('#').substringBefore('?')
        val absolute = if ("://" in raw) raw else {
            val authority = raw.substringBefore('/')
            val host = if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':')
            val local = host.lowercase() in setOf("localhost", "127.0.0.1", "10.0.2.2", "[::1]")
            (if (local) "http://" else "https://") + raw
        }
        val uri = URI(absolute)
        require(uri.scheme.lowercase() in setOf("http", "https") && !uri.rawAuthority.isNullOrEmpty() && uri.toURL().host.isNotEmpty()) {
            "Traceway symbol upload requires an HTTP(S) server URL"
        }
        val origin = "${uri.scheme}://${uri.rawAuthority}"
        val path = uri.rawPath.trimEnd('/')
        val endpoint = "/api/symbols/upload"
        if (path.endsWith(endpoint)) return origin + path
        val prefix = if (path.endsWith("/api/report")) path.removeSuffix("/api/report") else path.removeSuffix("/api")
        return origin + prefix.trimEnd('/') + endpoint
    }

    data class UploadResult(val status: Int, val body: String)

    private val httpClient: HttpClient by lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
    }

    fun upload(endpoint: String, token: String, parts: List<Part>): UploadResult {
        val boundary = "----traceway" + UUID.randomUUID().toString().replace("-", "")
        val contentLength = multipartContentLength(boundary, parts)

        val bodyPublisher = HttpRequest.BodyPublishers.fromPublisher(
            HttpRequest.BodyPublishers.ofInputStream { multipartInputStream(boundary, parts) },
            contentLength,
        )
        val request = HttpRequest.newBuilder(URI(endpoint))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(bodyPublisher)
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
        return UploadResult(response.statusCode(), response.body() ?: "")
    }
}
