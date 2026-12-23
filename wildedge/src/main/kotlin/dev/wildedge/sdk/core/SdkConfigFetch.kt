package dev.wildedge.sdk

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.TimeUnit

private const val TIMEOUT_MS = 5_000
private const val MAX_BYTES = 1_048_576
private val projectUuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")

// Rebuild the public URL so the ingestion secret, query and fragment never reach the request.
internal fun configEndpoint(dsn: URI): URL? {
    val scheme = dsn.scheme?.lowercase()
    val key = dsn.path.orEmpty().trimStart('/').substringBefore('/').lowercase()
    if (scheme != "http" && scheme != "https") return null
    if (dsn.host == null || !projectUuid.matches(key)) return null
    return URI(scheme, null, dsn.host, dsn.port, "/api/sdk-configs/$key", null, null).toURL()
}

@Suppress("TooGenericExceptionCaught")
internal fun fetchConfig(url: URL, rules: SdkConfigSchema): ConfigFetch {
    fun failure(error: SdkConfigError) = ConfigFetch(rules.defaults, error = error)

    return try {
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", Config.SDK_VERSION)
            if (connection.responseCode !in HttpURLConnection.HTTP_OK until HttpURLConnection.HTTP_MULT_CHOICE) {
                return failure(SdkConfigError.HTTP_STATUS)
            }
            if (connection.contentLength > MAX_BYTES) return failure(SdkConfigError.RESPONSE_TOO_LARGE)
            val bytes = connection.inputStream.use { it.readConfig() }
                ?: return failure(SdkConfigError.RESPONSE_TOO_LARGE)
            rules.settings(bytes)
        } finally {
            connection.disconnect()
        }
    } catch (_: Exception) {
        // Network and platform failures must never escape into the host app.
        failure(SdkConfigError.NETWORK)
    }
}

// Also enforce the limit for chunked and transparently decompressed responses.
private fun InputStream.readConfig(): ByteArray? {
    val start = System.nanoTime()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        if (count > MAX_BYTES - output.size()) return null
        if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= TIMEOUT_MS) {
            throw java.net.SocketTimeoutException()
        }
        output.write(buffer, 0, count)
    }
}
