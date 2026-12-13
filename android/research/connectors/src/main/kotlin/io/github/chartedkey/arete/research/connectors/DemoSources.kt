package io.github.chartedkey.arete.research.connectors

import io.github.chartedkey.arete.research.core.*
import java.time.LocalDate
import java.time.ZoneId

private val hrv = MetricDefinition(MetricId("hrv"), "Вариабельность пульса", UnitCode("ms"), ValueKind.SCALAR)
private val heartRate = MetricDefinition(MetricId("heart_rate"), "Частота пульса", UnitCode("bpm"), ValueKind.SERIES)

fun demoAdapters(): List<SourceAdapter> = (1..6).map { number ->
    DemoAdapter(ProviderId("demo-$number"), "Демо $number", number)
}

class DemoAdapter(provider: ProviderId, label: String, private val variant: Int) : SourceAdapter {
    override val descriptor = AdapterDescriptor(provider, label, listOf(hrv, heartRate))

    override fun devices(connection: Connection): List<Device> = listOf(
        Device(connection.id, DeviceRef("watch"), "Демо-часы", "fixture"),
        Device(connection.id, DeviceRef("sensor"), "Демо-датчик", "fixture"),
    )

    override suspend fun read(connection: Connection, cursor: String?): PageResult {
        if (connection.state != ConnectionState.CONNECTED) return PageResult.Failed(SourceFailure.NotConnected)
        if (cursor != null && cursor != "series") return PageResult.Failed(SourceFailure.InvalidCursor)
        val night = NightWindow.endingOn(LocalDate.of(2026, 12, 12), ZoneId.of("Europe/Moscow"))
        val time = night.start.plusSeconds(12 * 3600)
        val interval = ObservedInterval(time, startOffset = night.zone.rules.getOffset(time),
            localDate = night.wakeDate, zone = night.zone)
        val original = Original("fixture", "text/plain", "synthetic ${descriptor.provider.value} ${cursor ?: "summary"}".toByteArray())
        val page = if (cursor == null) {
            val method = when (variant % 3) {
                1 -> Method.RMSSD
                2 -> Method.SDNN
                else -> Method.UNKNOWN
            }
            ResearchPage(
                listOf(Measurement("hrv", 1, hrv.id, hrv.canonicalUnit, interval,
                    Provenance(DeviceRef("watch"), "demo", null, method), 36.0 + variant, originalKey = original.key)),
                listOf(original), mapOf(hrv.id to Availability.AVAILABLE), "series",
            )
        } else {
            ResearchPage(
                listOf(Measurement("hr", 1, heartRate.id, heartRate.canonicalUnit,
                    interval.copy(endExclusive = time.plusSeconds(60)),
                    Provenance(DeviceRef("sensor"), "demo", "synthetic", Method.UNKNOWN), null,
                    samples = listOf(Sample(time, 55.0 + variant), Sample(time.plusSeconds(30), null)),
                    originalKey = original.key)),
                listOf(original), mapOf(heartRate.id to Availability.PARTIAL), null,
            )
        }
        return PageResult.Received(page)
    }
}
