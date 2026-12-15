package io.github.chartedkey.arete.research.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

data class TrainingKey(val source: SourceId, val externalId: String)

data class PhysicalTraining(val id: String)

enum class TrainingOrigin { PROVIDER_SUMMARY, PROVIDER_DETAIL, ORIGINAL }
enum class TrainingMethod { RECORDED, DEVICE_ESTIMATE, USER_REPORTED }
enum class TrainingStatus { PENDING, AVAILABLE, PARTIAL, MISSING, DENIED, ERROR, INVALID }

enum class TrainingTimeBasis { START_TIME, ELAPSED_TIME, MESSAGE_TIMESTAMP, SET_DURATION, SESSIONS, LAPS, RECORDS }

data class TrainingTime(
    val instant: Instant?,
    val local: LocalDateTime?,
    val offset: ZoneOffset?,
    val basis: TrainingTimeBasis? = null,
) {
    val date: LocalDate? get() = local?.toLocalDate() ?: instant?.atOffset(ZoneOffset.UTC)?.toLocalDate()
}

/** FIT Activity clock pairs define a fixed offset, not a geographical zone or offset transitions. */
fun List<TrainingTime>.fitOffsetAt(time: Instant): ZoneOffset? {
    val anchored = filter { it.instant?.epochSecond == time.epochSecond }.mapNotNull { it.offset }
    return anchored.ifEmpty { mapNotNull { it.offset } }.distinct().singleOrNull()
}

data class TrainingValue(val metric: String, val value: Double, val unit: String, val method: TrainingMethod) {
    init { require(value.isFinite()) }
}

data class TrainingPoint(val time: Instant, val values: List<TrainingValue>)

data class TrainingSegment(
    val kind: String,
    val start: Instant?,
    val end: Instant?,
    val code: String?,
    val values: List<TrainingValue>,
    val categories: List<Int?> = emptyList(),
    val subtypes: List<Int?> = emptyList(),
    val messageTimestamp: Instant? = null,
    val startBasis: TrainingTimeBasis? = null,
    val endBasis: TrainingTimeBasis? = null,
)

data class TrainingDocument(
    val type: String? = null,
    val start: TrainingTime? = null,
    val end: TrainingTime? = null,
    val device: DeviceRef? = null,
    val values: List<TrainingValue> = emptyList(),
    val points: List<TrainingPoint> = emptyList(),
    val segments: List<TrainingSegment> = emptyList(),
    val fileCreatorModelCode: String? = null,
    val activityClocks: List<TrainingTime> = emptyList(),
    val sourceAttribution: OriginAttribution? = null,
    /** Provider may report a date without any start time or UTC offset. */
    val calendarDate: LocalDate? = null,
)

data class TrainingProviderRecord(val data: TrainingDocument, val original: Original, val normalizer: String)

data class TrainingSummary(val id: String, val data: TrainingDocument, val sourceRecord: TrainingProviderRecord? = null)

data class TrainingOriginal(val digest: String, val size: Long, val mediaType: String)

data class TrainingRevisionRef(val origin: TrainingOrigin, val part: String, val revision: Long)

data class TrainingRevision(
    val ref: TrainingRevisionRef,
    val original: TrainingOriginal?,
    val decoder: String?,
    val recordedAt: Instant,
    val hasData: Boolean,
    val cleanedOriginalDigest: String?,
    val current: Boolean,
)

data class TrainingVersion(
    val metadata: TrainingRevision,
    val data: TrainingDocument?,
) {
    val origin get() = metadata.ref.origin
    val revision get() = metadata.ref.revision
    val original get() = metadata.original
}

data class TrainingEntry(
    val key: TrainingKey,
    val provider: ProviderId,
    val source: Source,
    val physicalTraining: PhysicalTraining?,
    val type: String?,
    val date: LocalDate?,
    val summary: TrainingStatus,
    val detail: TrainingStatus,
    val original: TrainingStatus,
    val processed: TrainingStatus,
)
