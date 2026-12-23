package dev.wildedge.sdk

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URL
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class SdkConfig(private var endpoint: URL? = null, private val debug: Boolean = false) {
    private val lock = ReentrantLock()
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
        lock.withLock {
            generation++
            schema = next
            current = next.defaults
        }
        return true
    }

    suspend fun read(defaultsOnly: Boolean): Pair<ConfigObject, Boolean> {
        val (url, rules, id) = lock.withLock {
            val url = endpoint
            val rules = schema
            if (defaultsOnly || url == null || rules == null) return defaults to false
            Triple(url, rules, ++generation)
        }

        val remote = withContext(Dispatchers.IO) { fetchConfig(url, rules) }
        return lock.withLock {
            // A newer read, schema change or close takes precedence over this response.
            if (id != generation) return defaults to false
            if (debug && remote == null) Log.w("wildedge", "SDK config refresh failed. Using bundled defaults.")
            current = remote ?: defaults
            current to (remote != null)
        }
    }

    fun close() = lock.withLock {
        generation++
        endpoint = null
        current = defaults
    }
}
