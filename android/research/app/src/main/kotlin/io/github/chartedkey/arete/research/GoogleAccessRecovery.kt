package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.core.AccountRef
import io.github.chartedkey.arete.research.core.ConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex

/** Foreground/network callbacks can arrive together. Never queue a second retry behind the first. */
internal class GoogleAccessRecovery(
    private val access: () -> GoogleAccess,
    private val restore: suspend () -> GoogleAccess,
    private val elapsedMillis: () -> Long,
) {
    private val gate = Mutex()
    private var nextAttempt = 0L

    suspend fun recover(force: Boolean, networkChanged: Boolean = false): GoogleAccess? {
        if (!gate.tryLock()) return null
        try {
            val current = access()
            if (current == GoogleAccess.RESTORING) return null
            if (!force && (current !in setOf(GoogleAccess.TEMPORARY_FAILURE, GoogleAccess.PLAY_SERVICES_UNAVAILABLE) ||
                    (!networkChanged && elapsedMillis() < nextAttempt))) return null
            val result = try {
                restore()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                GoogleAccess.TEMPORARY_FAILURE
            }
            nextAttempt = if (result == GoogleAccess.TEMPORARY_FAILURE || result == GoogleAccess.PLAY_SERVICES_UNAVAILABLE)
                elapsedMillis() + 30_000L else 0L
            return result
        } finally {
            gate.unlock()
        }
    }
}

// Apply to the latest screen state after suspension. The grant owner has already been verified.
internal fun ScreenState.withRestoredGoogle(owner: AccountRef?): ScreenState {
    if (owner == null) return this
    return copy(connections = connections.map {
        if (it.provider == GOOGLE_HEALTH && it.account == owner && it.state == ConnectionState.AUTH_REQUIRED)
            it.copy(state = ConnectionState.CONNECTED) else it
    })
}
