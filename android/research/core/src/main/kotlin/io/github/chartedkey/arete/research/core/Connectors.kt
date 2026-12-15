package io.github.chartedkey.arete.research.core

data class AdapterDescriptor(val provider: ProviderId, val label: String, val metrics: List<MetricDefinition>)

sealed interface SourceFailure {
    data object NotConnected : SourceFailure
    data object AuthorizationRequired : SourceFailure
    data object Unsupported : SourceFailure
    data object InvalidCursor : SourceFailure
    data object Transport : SourceFailure
    data class RateLimited(val retryAtEpochSeconds: Long?) : SourceFailure
}

sealed interface PageResult {
    data class Received(val page: ResearchPage, val httpStatus: Int? = null) : PageResult
    data class Failed(val failure: SourceFailure) : PageResult
}

interface SourceAdapter {
    val descriptor: AdapterDescriptor
    fun devices(connection: Connection): List<Device>
    suspend fun read(connection: Connection, cursor: String?): PageResult
}

/** Adapter identity is independent from the number of registered connections and physical devices. */
class AdapterRegistry(adapters: Iterable<SourceAdapter>) {
    private val byProvider = buildMap {
        for (adapter in adapters) {
            require(put(adapter.descriptor.provider, adapter) == null) { "Duplicate provider ID" }
        }
    }

    val descriptors: List<AdapterDescriptor> get() = byProvider.values.map { it.descriptor }

    fun find(provider: ProviderId): SourceAdapter? = byProvider[provider]
}
