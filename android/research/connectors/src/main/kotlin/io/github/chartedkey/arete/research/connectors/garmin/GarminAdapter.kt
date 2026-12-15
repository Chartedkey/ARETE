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

enum class GarminEndpoint(val ranged: Boolean) {
    SLEEP(true), HRV_SUMMARY(true), HRV_SERIES(false), HEART(false), DAILY(true), BATTERY(true), OXYGEN(false);

    val metricIds: List<MetricId> by lazy { GarminMetric.entries.filter { it.endpoint == this }.map { it.definition.id } }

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
    suspend fun requestCount(id: ConnectionId): Long = session(id).requestCount

    suspend fun trainingPage(connection: Connection, first: LocalDate, last: LocalDate, offset: Int):
            GarminTrainingResult<List<TrainingSummary>> = trainingRequest(connection) {
        require(first <= last && offset >= 0)
        val path = "/activitylist-service/activities/search/activities?start=$offset&limit=$GARMIN_ACTIVITY_PAGE_SIZE" +
            "&startDate=$first&endDate=$last"
        get(path).let { response ->
            if (response.status == 204) GarminTrainingResult.Data(emptyList())
            else response.trainingResult { it.parseActivityPage() }
        }
    }

    suspend fun trainingDetail(connection: Connection, id: String): GarminTrainingResult<TrainingProviderRecord> =
        trainingRequest(connection) {
            requireActivityId(id)
            get("/activity-service/activity/$id").trainingResult { it.parseActivityDetail(id) }
        }

    suspend fun trainingFile(connection: Connection, id: String, target: java.io.File, maxBytes: Long, etag: String?,
                             diagnostic: (FitDownloadDiagnostic) -> Unit = {}):
            GarminTrainingResult<GarminDownloaded> = trainingRequest(connection) {
        requireActivityId(id)
        download("/download-service/files/activity/$id", target, maxBytes, etag, diagnostic)
            .trainingResult { GarminDownloaded(it.etag) }
    }

    private suspend fun <T> trainingRequest(connection: Connection, request: suspend GarminAuthorization.() -> GarminTrainingResult<T>):
            GarminTrainingResult<T> {
        if (connection.provider != GARMIN_PROVIDER || connection.state != ConnectionState.CONNECTED) {
            return GarminTrainingResult.Interrupted(SourceFailure.NotConnected)
        }
        return try {
            session(connection.id).request()
        } catch (failure: GarminFailure) {
            GarminTrainingResult.Interrupted(failure.problem)
        }
    }

    override suspend fun read(connection: Connection, cursor: String?): PageResult {
        val position = GarminCursor.decode(cursor) ?: return PageResult.Failed(SourceFailure.InvalidCursor)
        return fetch(connection, GarminRequest(position.endpoint, position.date, position.date), position.end, legacyPath = true).let {
            if (it is PageResult.Received) it.copy(page = it.page.copy(nextCursor = position.next()?.encode())) else it
        }
    }

    suspend fun fetch(connection: Connection, request: GarminRequest, asOf: LocalDate): PageResult =
        fetch(connection, request, asOf, legacyPath = false)

    private suspend fun fetch(connection: Connection, request: GarminRequest, asOf: LocalDate, legacyPath: Boolean): PageResult {
        if (connection.provider != GARMIN_PROVIDER || connection.state != ConnectionState.CONNECTED) {
            return PageResult.Failed(SourceFailure.NotConnected)
        }
        var http: Int? = null
        fun status(availability: Availability) = PageResult.Received(
            ResearchPage(emptyList(), emptyList(), request.metrics.associateWith { availability }, null,
                dailyCoverage = request.coverage(availability, asOf)), httpStatus = http
        )
        return try {
            val response = session(connection.id).get(if (legacyPath) request.endpoint.path(request.first) else request.path())
            http = response.status
            when (response.status) {
                200 -> {
                    val body = response.body?.takeUnless(String::isBlank)?.let { JSONTokener(it).nextValue() }
                    if (body == null || body == JSONObject.NULL || body is JSONObject || body is JSONArray) {
                        PageResult.Received(normalizeGarminResponse(request, body, asOf, response.sensitiveValues, legacyPath),
                            httpStatus = response.status)
                    } else status(Availability.ERROR)
                }
                204 -> PageResult.Received(
                    normalizeGarminResponse(request, null, asOf, legacyPath = legacyPath, httpStatus = 204),
                    httpStatus = response.status,
                )
                403 -> status(Availability.DENIED)
                429 -> PageResult.Failed(SourceFailure.RateLimited(response.retryAt?.epochSecond))
                501 -> status(Availability.UNSUPPORTED)
                else -> status(Availability.ERROR)
            }
        } catch (_: JSONException) {
            status(Availability.ERROR)
        } catch (failure: GarminFailure) {
            PageResult.Failed(failure.problem)
        }
    }
}
