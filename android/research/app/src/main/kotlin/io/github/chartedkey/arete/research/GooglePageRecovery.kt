package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.googlehealth.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** One extra attempt for an interrupted manual plan, only on a newly validated network. */
internal class GooglePageRecovery(
    private val networkChanges: StateFlow<Long>,
    private val allowed: () -> Boolean,
    private val timeoutMillis: Long = 60_000,
) {
    private var used = false

    suspend fun fetch(waiting: (HealthFailure) -> Unit, request: suspend () -> HealthPageResponse): HealthPageResponse {
        val before = networkChanges.value
        try {
            return request()
        } catch (failure: HealthFailure) {
            if (used || failure.http.network == null || failure.http.network == HealthNetworkIssue.TLS ||
                failure.reason !in setOf(HealthReason.NETWORK, HealthReason.BODY_READ)) throw failure
            used = true
            waiting(failure)
            withTimeoutOrNull(timeoutMillis) {
                networkChanges.first { it != before && allowed() }
            } ?: throw failure
            currentCoroutineContext().ensureActive()
            if (!allowed()) throw failure
            return request()
        }
    }
}
