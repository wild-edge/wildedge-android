package dev.wildedge.sdk

import android.util.Log
import java.net.URL
import java.util.concurrent.CompletableFuture

internal enum class SdkConfigError {
    NETWORK, HTTP_STATUS, RESPONSE_TOO_LARGE, INVALID_RESPONSE, VALIDATION
}

internal class ConfigFetch(val values: ConfigObject, val error: SdkConfigError? = null)

/** Per-client settings. A request can only publish while its generation is current. */
internal class SdkConfig(private var endpoint: URL? = null, private val debug: Boolean = false) {
    private var schema: SdkConfigSchema? = null
    private var generation = 0L

    @Volatile
    var current: ConfigObject = emptyMap()
        private set

    private val defaults get() = schema?.defaults.orEmpty()

    fun setSchema(json: String): Boolean {
        val next = SdkConfigSchema.parse(json)
        if (next == null) {
            if (debug) Log.w("wildedge", "Invalid bundled SDK config schema or defaults. Keeping existing settings.")
            return false
        }
        synchronized(this) {
            generation++
            schema = next
            current = next.defaults
        }
        return true
    }

    @Synchronized
    fun read(defaultsOnly: Boolean): CompletableFuture<Pair<ConfigObject, Boolean>> {
        val url = endpoint
        val rules = schema
        if (defaultsOnly || url == null || rules == null) {
            return CompletableFuture.completedFuture(defaults to false)
        }
        val id = ++generation
        return CompletableFuture.supplyAsync {
            val result = fetchConfig(url, rules)
            synchronized(this) {
                if (id != generation) {
                    defaults to false
                } else {
                    current = result.values
                    if (debug && result.error != null) {
                        Log.w("wildedge", "SDK config refresh failed (${result.error}). Using bundled defaults.")
                    }
                    result.values to (result.error == null)
                }
            }
        }
    }

    @Synchronized
    fun close() {
        generation++
        endpoint = null
        current = defaults
    }
}
