package io.github.chartedkey.arete.research

import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class AppleStorageTest {
    private val today = LocalDate.of(2025, 6, 12)
    private val all = AppleGroup.entries.toSet()
    private val sample = """{"data":{"metrics":[
        {"name":"step_count","units":"count","data":[
          {"date":"2025-06-12 11:22:33 +0300","qty":1.25,"source":"Synthetic","id":"a"},
          {"date":"2025-06-12 11:22:33 +0300","qty":1.25,"source":"Synthetic","id":"b"}]},
        {"name":"sleep_analysis","units":"hr","data":[
          {"start":"2025-06-11 23:00:00 +0300","end":"2025-06-12 01:00:00 +0300","value":"БДГ","qty":2},
          {"start":"2025-06-12 01:00:00 +0300","end":"2025-06-12 04:00:00 +0300","value":"Deep","qty":3}]},
        {"name":"dietary_water","units":"mL","data":[
          {"date":"2025-06-12 07:00:00 +0300","qty":240,"source":"Waterllama"},
          {"date":"2025-06-12 07:00:00 +0300","qty":30,"source":"Demo","foodType":"Demo"}]}
    ]}}"""

    @Test fun rollbackMergeAndOvernightComparison() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "test-${UUID.randomUUID()}.db"
        try {
            AppleStore(context, name).use { store ->
                val receipt = store.ingest(sample.byteInputStream(), all, true)
                assertFalse(store.hasData())
                assertThrows(IllegalArgumentException::class.java) {
                    store.ingest(sample.byteInputStream(), all, true, "wrong")
                }
                assertThrows(IllegalStateException::class.java) {
                    store.ingest(sample.byteInputStream(), all, false) { false }
                }
                assertFalse(store.hasData())
                store.ingest(sample.byteInputStream(), setOf(AppleGroup.HEALTH), false)
                assertEquals(1, store.deliveries().size)
                store.ingest(sample.byteInputStream(), all, true, receipt.digest)
                store.ingest(sample.byteInputStream(), all, false)
                assertEquals(2, store.deliveries().size)
                fun read(metric: DailyMeasure) = store.column(
                    ComparisonSource(appleConnection, appleSource.id, "Test"), listOf(today), listOf(metric)
                ).cells.getValue(metric).single().values.single()
                assertEquals(2.5, read(DailyMeasure.STEPS), 0.0)
                assertEquals(18000.0, read(DailyMeasure.SLEEP), 0.0)
                assertEquals(10800.0, read(DailyMeasure.DEEP), 0.0)
                assertEquals(240.0, read(DailyMeasure.DRINKS), 0.0)
                assertEquals(30.0, read(DailyMeasure.FOOD_WATER), 0.0)
                store.ingest(sample.replaceFirst("1.25","2.5").byteInputStream(), all, false)
                store.ingest(sample.byteInputStream(), all, false)
                assertEquals(3.75, read(DailyMeasure.STEPS), 0.0)
                assertEquals(7, store.readableDatabase.rawQuery("SELECT count(*) FROM facts", null).use {
                    it.moveToFirst()
                    it.getInt(0)
                })
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
