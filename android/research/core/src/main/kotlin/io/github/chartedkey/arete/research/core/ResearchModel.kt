package io.github.chartedkey.arete.research.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

@JvmInline value class ProviderId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class SourceId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class ConnectionId(val value: String) { init { require(value.isNotBlank()) } }

/** Opaque account reference supplied by the adapter. Credentials never enter the data model. */
@JvmInline value class AccountRef(val value: String) { init { require(value.isNotBlank()) } }

/** Scoped to a connection. An unidentified physical device is represented by null. */
@JvmInline value class DeviceRef(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class MetricId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class UnitCode(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class Method(val value: String) {
    init { require(value.isNotBlank()) }
    companion object {
        val UNKNOWN = Method("unknown")
        val RMSSD = Method("rmssd")
        val SDNN = Method("sdnn")
    }
}

enum class ConnectionState { CONNECTED, DISCONNECTED, AUTH_REQUIRED }
enum class Availability { AVAILABLE, EMPTY, NOT_SYNCED, UNSUPPORTED, DENIED, PARTIAL, ERROR, NOT_REQUESTED }
enum class ValueKind { SCALAR, SERIES }

data class Connection(
    val id: ConnectionId,
    val provider: ProviderId,
    val account: AccountRef?,
    val label: String,
    val state: ConnectionState,
)

data class Source(val id: SourceId, val connectionId: ConnectionId, val label: String, val synthetic: Boolean)

data class Device(val connectionId: ConnectionId, val ref: DeviceRef, val model: String, val evidence: String?)

data class MetricDefinition(
    val id: MetricId,
    val label: String,
    val canonicalUnit: UnitCode,
    val kind: ValueKind,
)

data class Provenance(
    val device: DeviceRef?,
    val originApp: String?,
    val sensor: String?,
    val method: Method,
    val attribution: OriginAttribution? = null,
)

data class OriginAttribution(
    val platform: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    val recordingMethod: String? = null,
    val family: String? = null,
    val sourceRecord: String? = null,
    val created: Instant? = null,
    val updated: Instant? = null,
    val originalRecordHash: String? = null,
    val classification: String? = null,
)

data class ObservedInterval(
    val start: Instant,
    val endExclusive: Instant? = null,
    val startOffset: ZoneOffset? = null,
    val endOffset: ZoneOffset? = null,
    val localDate: LocalDate? = null,
    val zone: ZoneId? = null,
) {
    init { require(endExclusive == null || endExclusive > start) }
}

data class NightWindow(val start: Instant, val endExclusive: Instant, val wakeDate: LocalDate, val zone: ZoneId) {
    operator fun contains(instant: Instant): Boolean = instant >= start && instant < endExclusive

    companion object {
        fun endingOn(wakeDate: LocalDate, zone: ZoneId): NightWindow {
            val boundary = LocalTime.of(18, 0)
            return NightWindow(
                wakeDate.minusDays(1).atTime(boundary).atZone(zone).toInstant(),
                wakeDate.atTime(boundary).atZone(zone).toInstant(), wakeDate, zone,
            )
        }
    }
}

data class Sample(val time: Instant, val value: Double?) {
    init { require(value == null || value.isFinite()) }
}

data class Measurement(
    val recordId: String,
    /** Monotonic upstream version within this source and record. */
    val revision: Long,
    val metricId: MetricId,
    val unit: UnitCode,
    val interval: ObservedInterval,
    val provenance: Provenance,
    val value: Double?,
    val samples: List<Sample> = emptyList(),
    val originalKey: String? = null,
) {
    init {
        require(recordId.isNotBlank() && revision > 0)
        require(value == null || value.isFinite())
        require(samples.zipWithNext().all { (first, next) -> first.time < next.time })
    }
}

data class Original(val key: String, val mediaType: String, val bytes: ByteArray)

/** Coverage is scoped to the source by its page. The date is the vendor calendar date. */
data class DailyCoverage(val date: LocalDate, val metricId: MetricId, val status: Availability, val provisional: Boolean = false)

data class SyncTotals(val requests: Long = 0, val records: Long = 0, val gaps: Long = 0,
    val corrections: Long = 0, val errors: Long = 0)

data class Checkpoint(val page: Long, val nextCursor: String?) {
    init { require(page > 0) }
    val complete: Boolean get() = nextCursor == null
}

data class ResearchPage(
    val measurements: List<Measurement>,
    val originals: List<Original>,
    val availability: Map<MetricId, Availability>,
    val nextCursor: String?,
    val retainOriginals: Boolean = false,
    val assignLocalRevisions: Boolean = false,
    val dailyCoverage: List<DailyCoverage> = emptyList(),
)

data class Observation(val id: String, val occurredAt: Instant, val note: String, val editedAt: Instant? = null)

data class HistoryItem(
    val source: Source,
    val sourceIsConnected: Boolean,
    val measurement: Measurement,
    val originalDigest: String?,
    val receivedAt: Instant,
)

enum class OriginalStatus { AVAILABLE, MISSING, CORRUPT }

sealed interface WriteOutcome {
    data class Accepted(val checkpoint: Checkpoint) : WriteOutcome
    data object StaleCheckpoint : WriteOutcome
    data object Disconnected : WriteOutcome
    data object InvalidPage : WriteOutcome
}

interface ResearchRepository {
    suspend fun register(connection: Connection, source: Source, devices: List<Device>, metrics: List<MetricDefinition>)
    suspend fun connections(): List<Connection>
    suspend fun disconnect(connectionId: ConnectionId)
    suspend fun checkpoint(sourceId: SourceId): Checkpoint?
    suspend fun availability(sourceId: SourceId): Map<MetricId, Availability>
    suspend fun savePage(sourceId: SourceId, expected: Checkpoint?, page: ResearchPage): WriteOutcome
    suspend fun history(latestOnly: Boolean): List<HistoryItem>
    suspend fun inspectOriginal(digest: String): OriginalStatus
    suspend fun saveObservation(observation: Observation)
    suspend fun observations(): List<Observation>
    suspend fun putSetting(key: String, value: String)
    suspend fun setting(key: String): String?
}
