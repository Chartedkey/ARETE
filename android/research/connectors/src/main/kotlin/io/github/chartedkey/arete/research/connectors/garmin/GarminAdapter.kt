package io.github.chartedkey.arete.research.connectors.garmin

import io.github.chartedkey.arete.research.core.*
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

val GARMIN_PROVIDER = ProviderId("garmin.personal")

internal enum class GarminEndpoint {
    SLEEP, HRV_SUMMARY, HRV_SERIES, HEART, DAILY, BATTERY, OXYGEN;

    fun path(date: LocalDate): String = when (this) {
        SLEEP -> "/sleep-service/sleep/dailySleep?date=$date"
        HRV_SUMMARY -> "/hrv-service/hrv/daily/$date/$date"
        HRV_SERIES -> "/hrv-service/hrv/$date"
        HEART -> "/wellness-service/wellness/dailyHeartRate?date=$date"
        DAILY -> "/usersummary-service/v2/dailysummaries?startDate=$date&endDate=$date"
        BATTERY -> "/wellness-service/wellness/bodyBattery/reports/daily?startDate=$date&endDate=$date"
        OXYGEN -> "/wellness-service/wellness/daily/spo2acclimation/$date"
    }
}

/** Personal API health resources are date-based. The cursor pages over bounded date requests. */
@ConsistentCopyVisibility
data class GarminCursor internal constructor(
    val start: LocalDate, val end: LocalDate, val date: LocalDate, internal val endpoint: GarminEndpoint,
) {
    val totalRequests: Long get() = (end.toEpochDay() - start.toEpochDay() + 1) * GarminEndpoint.entries.size
    val completedRequests: Long get() = (end.toEpochDay() - date.toEpochDay()) * GarminEndpoint.entries.size + endpoint.ordinal

    fun encode(): String = "v1/$start/$end/$date/${endpoint.name}"

    internal fun next(): GarminCursor? = when {
        endpoint != GarminEndpoint.entries.last() -> copy(endpoint = GarminEndpoint.entries[endpoint.ordinal + 1])
        date > start -> copy(date = date.minusDays(1), endpoint = GarminEndpoint.entries.first())
        else -> null
    }

    companion object {
        val earliest: LocalDate = LocalDate.of(1900, 1, 1)

        fun start(first: LocalDate, last: LocalDate): GarminCursor {
            require(first in earliest..last)
            return GarminCursor(first, last, last, GarminEndpoint.entries.first())
        }

        fun decode(encoded: String?): GarminCursor? = runCatching {
            val parts = encoded?.split('/') ?: return null
            require(parts.size == 5 && parts[0] == "v1")
            val start = LocalDate.parse(parts[1])
            val end = LocalDate.parse(parts[2])
            val date = LocalDate.parse(parts[3])
            require(start >= earliest && date in start..end)
            GarminCursor(start, end, date, GarminEndpoint.valueOf(parts[4]))
        }.getOrNull()
    }
}

class GarminAdapter internal constructor(
    private val vault: (ConnectionId) -> GarminCredentials,
    private val transport: GarminTransport,
    private val now: () -> Instant,
    private val pause: suspend (Long) -> Unit,
) : SourceAdapter {
    constructor(vault: (ConnectionId) -> GarminCredentials) : this(vault, GarminHttpsTransport(), Instant::now, { kotlinx.coroutines.delay(it) })

    override val descriptor = AdapterDescriptor(GARMIN_PROVIDER, "Garmin", GarminMetric.entries.map { it.definition })
    override fun devices(connection: Connection): List<Device> = emptyList()
    private val sessions = mutableMapOf<ConnectionId, GarminAuthorization>()
    private val sessionLock = Mutex()

    private suspend fun session(id: ConnectionId) = sessionLock.withLock {
        sessions.getOrPut(id) { GarminAuthorization(transport, vault(id), now, pause) }
    }

    suspend fun authorize(id: ConnectionId, key: String) = session(id).connect(key)
    suspend fun forget(id: ConnectionId) = session(id).disconnect()

    override suspend fun read(connection: Connection, cursor: String?): PageResult {
        if (connection.provider != GARMIN_PROVIDER || connection.state != ConnectionState.CONNECTED) {
            return PageResult.Failed(SourceFailure.NotConnected)
        }
        val position = GarminCursor.decode(cursor) ?: return PageResult.Failed(SourceFailure.InvalidCursor)
        val metrics = GarminMetric.entries.filter { it.endpoint == position.endpoint }
        val next = position.next()?.encode()
        fun status(availability: Availability) = PageResult.Received(
            ResearchPage(emptyList(), emptyList(), metrics.associate { it.definition.id to availability }, next)
        )
        return try {
            val response = session(connection.id).get(position.endpoint.path(position.date))
            when (response.status) {
                200 -> {
                    val body = response.body?.takeUnless(String::isBlank)?.let { JSONTokener(it).nextValue() }
                    if (body == null || body == JSONObject.NULL || body is JSONObject || body is JSONArray) {
                        PageResult.Received(normalizeGarmin(position, body, response.sensitiveValues))
                    } else status(Availability.ERROR)
                }
                204, 404 -> status(Availability.EMPTY)
                403 -> status(Availability.DENIED)
                429 -> PageResult.Failed(SourceFailure.RateLimited(response.retryAt?.epochSecond))
                else -> status(Availability.ERROR)
            }
        } catch (_: JSONException) {
            status(Availability.ERROR)
        } catch (failure: GarminFailure) {
            if (failure.problem == SourceFailure.Transport && !failure.duringAuthorization) status(Availability.ERROR)
            else PageResult.Failed(failure.problem)
        }
    }
}
