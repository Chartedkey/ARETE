package io.github.chartedkey.arete.watchlab

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RecorderTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun stopFlushesBoundedQueueAndReleasesListener() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = Journal(folder.newFolder())
            val ticker = AtomicLong()
            val clock = { Receipt(Instant.EPOCH.plusMillis(ticker.get()), ticker.incrementAndGet()) }
            var released = false
            var flushed = false
            lateinit var recorder: Recorder
            val fake = object : SensorSource {
                override suspend fun capabilities() = emptyList<Capability>()
                override suspend fun start(observer: SensorObserver): SensorHandle {
                    repeat(40) { index -> observer.points(listOf(Point(index * 1000L,
                        "sdk_timestamp_ms", 70, 1)), clock()) }
                    recorder.stop()
                    return object : SensorHandle {
                        override suspend fun flush() { flushed = true }
                        override suspend fun close() { released = true }
                    }
                }
            }
            val log = Diagnostics(scope, store.diagnostics, clock)
            var latest = RecordingStatus()
            recorder = Recorder(fake, store, log, clock,
                { Battery(80, false, null, null, null, false, false, 0, 0) },
                { true }, { latest = it })
            recorder.record(Source.SAMSUNG, RecordingPlan.samsung(1))
            val meta = store.read(checkNotNull(store.recent()))
            val stats = meta.getJSONObject("counts")
            assertEquals("COMPLETED", meta.getString("status"))
            assertTrue(flushed && released)
            assertFalse(latest.active)
            assertEquals(16, stats.getInt("storedRows"))
            assertEquals(24, stats.getInt("droppedBeforeWrite"))
            assertEquals(16, stats.getInt("queueHighWaterBatches"))
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test fun delayedCallbackAfterElapsedDeadlineIsSavedWithoutCountingLateIbi() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = Journal(folder.newFolder())
            val elapsed = AtomicLong(1000)
            val clock = { Receipt(Instant.EPOCH.plusMillis(elapsed.get()), elapsed.get()) }
            var released = false
            val fake = object : SensorSource {
                override suspend fun capabilities() = emptyList<Capability>()
                override suspend fun start(observer: SensorObserver): SensorHandle {
                    elapsed.set(70_000)
                    observer.points(listOf(
                        Point(60_999, "elapsed_since_boot_ms", 70, 1, listOf(800), listOf(0)),
                        Point(61_000, "elapsed_since_boot_ms", 70, 1, listOf(801), listOf(0))
                    ), clock())
                    return object : SensorHandle {
                        override suspend fun close() { released = true }
                    }
                }
            }
            Recorder(fake, store, Diagnostics(scope, store.diagnostics, clock), clock,
                { Battery(80, false, null, null, null, false, false, 0, 0) }, { true }, {})
                .record(Source.SAMSUNG, RecordingPlan.samsung(1))
            val session = checkNotNull(store.recent())
            val meta = store.read(session)
            assertEquals("duration_reached", meta.getString("reason"))
            assertEquals(9000L, meta.getLong("deadlineObservationDelayMs"))
            assertEquals(1, meta.getJSONObject("counts").getInt("validWithinWindowHr"))
            assertEquals(0, meta.getJSONObject("counts").getInt("validWithinWindowIbi"))
            assertEquals(2, java.io.File(session, "measurements.jsonl").readLines().size)
            assertTrue(released)
        } finally { scope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun lowBatteryGuardDoesNotStartTheSource() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = Journal(folder.newFolder())
            val clock = { Receipt(Instant.EPOCH, 0L) }
            val fake = object : SensorSource {
                override suspend fun capabilities() = emptyList<Capability>()
                override suspend fun start(observer: SensorObserver): SensorHandle = error("guard did not stop")
            }
            Recorder(fake, store, Diagnostics(scope, store.diagnostics, clock), clock,
                { Battery(15, false, null, null, null, false, false, 0, 0) }, { true }, {})
                .record(Source.SAMSUNG, RecordingPlan.samsung(720))
            val meta = store.read(checkNotNull(store.recent()))
            assertEquals("battery_limit", meta.getString("reason"))
            assertEquals("INTERRUPTED", meta.getString("status"))
        } finally { scope.cancel() }
    }

}
