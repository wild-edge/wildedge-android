package dev.wildedge.sdk

import java.lang.ref.WeakReference
import java.util.concurrent.CompletableFuture

// Custom implementations also get offline defaults, scoped by client identity.
private val offlineConfigs = mutableListOf<Pair<WeakReference<WildEdgeClient>, SdkConfig>>()

private val WildEdgeClient.settings: SdkConfig
    get() = when (this) {
        is WildEdge -> configStore
        is NoopWildEdgeClient -> configStore
        else -> synchronized(offlineConfigs) {
            offlineConfigs.removeAll { it.first.get() == null }
            offlineConfigs.firstOrNull { it.first.get() === this }?.second
                ?: SdkConfig().also { offlineConfigs.add(WeakReference(this) to it) }
        }
    }

/** Entry point for recording on-device ML inference metrics. */
interface WildEdgeClient {
    /** Installs a bundled JSON schema and its defaults. Invalid input returns false and keeps prior settings. */
    fun setConfigSchema(json: String): Boolean = settings.setSchema(json)

    /** Reads the latest settings without fetching. Initially empty until a schema is installed. */
    val currentConfig: Map<String, Any?> get() = settings.current

    /** Fetches once asynchronously, falling back to bundled defaults. Pass [defaultsOnly] to skip the request. */
    fun getConfig(defaultsOnly: Boolean = false): CompletableFuture<Map<String, Any?>> =
        getConfigWithStatus(defaultsOnly).thenApply { it.first }

    /**
     * Returns the settings and whether this call received a valid remote configuration.
     * A failed or skipped request returns the complete bundled defaults and false.
     * A [defaultsOnly] read leaves [currentConfig] unchanged.
     */
    fun getConfigWithStatus(
        defaultsOnly: Boolean = false,
    ): CompletableFuture<Pair<Map<String, Any?>, Boolean>> = settings.read(defaultsOnly)

    /** Registers a model and returns a [ModelHandle] for tracking its lifecycle. */
    fun registerModel(modelId: String, info: ModelInfo): ModelHandle

    /** Records a system-level memory pressure warning. */
    fun trackMemoryWarning(
        level: MemoryWarningLevel,
        memoryAvailableBytes: Long,
        activeModelIds: List<String>,
        triggeredUnload: Boolean,
        unloadedModelId: String? = null,
    )

    /** Wraps [block] in a named trace span and records a span event on completion. */
    fun <T> trace(
        name: String,
        kind: SpanKind = SpanKind.Custom,
        attributes: Map<String, Any?>? = null,
        parent: SpanContext? = null,
        runId: String? = null,
        agentId: String? = null,
        block: (SpanContext) -> T,
    ): T

    /**
     * Opens a span that must be closed manually via [Span.close].
     *
     * Use this when the span needs to outlast a single call frame, e.g. a session span.
     * For everything else, prefer [trace].
     */
    fun openSpan(
        name: String,
        kind: SpanKind = SpanKind.Custom,
        attributes: Map<String, Any?>? = null,
        parent: SpanContext? = null,
        runId: String? = null,
        agentId: String? = null,
    ): Span

    /** Flushes buffered events to the backend, waiting up to [timeoutMs]. */
    fun flush(timeoutMs: Long = Config.DEFAULT_SHUTDOWN_FLUSH_TIMEOUT_MS)

    /** Flushes and shuts down the client, waiting up to [timeoutMs]. */
    fun close(timeoutMs: Long = Config.DEFAULT_SHUTDOWN_FLUSH_TIMEOUT_MS)

    /** Number of events queued and not yet delivered. */
    val pendingCount: Int

    /** Returns a point-in-time snapshot of SDK internal state. */
    val diagnostics: SdkDiagnostics

    /** Factory methods for [WildEdgeClient]. */
    companion object {
        /** Returns a no-op client that silently discards all events. */
        fun noop(): WildEdgeClient = NoopWildEdgeClient()
    }
}
