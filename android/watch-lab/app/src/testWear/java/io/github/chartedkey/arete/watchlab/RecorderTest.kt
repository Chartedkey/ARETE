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
                        override suspend fun flush(trace: SdkFlushTrace) { flushed = true }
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


    @Test fun finalizationDrainsQueueWhileFlushIsWaitingAndKeepsReleaseCallback() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = Journal(folder.newFolder())
            val ticker = AtomicLong(1000)
            val clock = { Receipt(Instant.EPOCH.plusMillis(ticker.get()), ticker.get()) }
            lateinit var recorder: Recorder
            val statuses = mutableListOf<RecordingStatus>()
            val fake = object : SensorSource {
                override suspend fun capabilities() = emptyList<Capability>()
                override suspend fun start(observer: SensorObserver): SensorHandle {
                    repeat(16) { i ->
                        observer.points((0..3).map { Point(1_000L + i * 4 + it,
                            "elapsed_since_boot_ms", 70, 1) }, clock().copy(elapsed = 1100L))
                    }
                    ticker.set(1200)
                    recorder.stop()
                    return object : SensorHandle {
                        override suspend fun flush(trace: SdkFlushTrace) {
                            trace.request(1200)
                            trace.returned(1200, true)
                            kotlinx.coroutines.withContext(Dispatchers.IO) {
                                kotlinx.coroutines.withTimeout(4_000) {
                                    while (!java.io.File(checkNotNull(store.recent()), "measurements.jsonl").isFile) {
                                        kotlinx.coroutines.delay(5)
                                    }
                                }
                            }
                            trace.completion(1201)
                            ticker.set(1210)
                            observer.points(listOf(Point(1199, "elapsed_since_boot_ms", 70, 1)), clock())
                            trace.finish(FlushResult.COMPLETION_OBSERVED)
                        }

                        override suspend fun close() {
                            ticker.set(1220)
                            observer.points(listOf(Point(1200, "elapsed_since_boot_ms", 71, 1)), clock())
                        }
                    }
                }
            }
            recorder = Recorder(fake, store, Diagnostics(scope, store.diagnostics, clock), clock,
                { Battery(80, false, null, null, null, false, false, 0, 0) }, { true }, statuses::add)
            recorder.record(Source.SAMSUNG, RecordingPlan.samsung(1))
            val folder = checkNotNull(store.recent())
            val meta = store.read(folder)
            val tail = meta.getJSONObject("tail")
            assertEquals(66L, tail.getLong("drainedPoints"))
            assertEquals(0L, tail.getLong("droppedDuringFinalization"))
            assertEquals(1200L, tail.getJSONObject("lastDurablePoint").getLong("sensorTimestampMs"))
            assertEquals(1200L, meta.getLong("effectiveEndElapsedMs"))
            assertEquals(65L, meta.getJSONObject("counts").getLong("validWithinWindowHr"))
            assertEquals("TAIL_OBSERVED", meta.getString("finalizationQuality"))
            assertTrue(statuses.any { it.active && it.finalizing })
            assertFalse(statuses.last().active)
            val raw = java.io.File(folder, "measurements.jsonl").readLines()
            assertEquals("AT_OR_AFTER_END", org.json.JSONObject(raw.last()).getString("windowPosition"))
        } finally { scope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun unsafeStopCancelsFlushAndAlwaysClosesTheListener() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = Journal(folder.newFolder())
            val clock = { Receipt(Instant.EPOCH, 0L) }
            var released = false
            lateinit var recorder: Recorder
            val fake = object : SensorSource {
                override suspend fun capabilities() = emptyList<Capability>()
                override suspend fun start(observer: SensorObserver): SensorHandle {
                    recorder.stop()
                    return object : SensorHandle {
                        override suspend fun flush(trace: SdkFlushTrace) {
                            val sdk = SdkFlush({ 0L })
                            sdk.run(trace) {
                                observer.failure("permission_revoked")
                                true
                            }
                        }
                        override suspend fun close() { released = true }
                    }
                }
            }
            recorder = Recorder(fake, store, Diagnostics(scope, store.diagnostics, clock), clock,
                { Battery(80, false, null, null, null, false, false, 0, 0) }, { true }, {})
            recorder.record(Source.SAMSUNG, RecordingPlan.samsung(1))
            val meta = store.read(checkNotNull(store.recent()))
            assertTrue(released)
            assertEquals("permission_revoked", meta.getString("reason"))
            assertEquals("INTERRUPTED", meta.getString("finalizationState"))
            assertEquals("CANCELLED", meta.getJSONObject("tail").getJSONObject("sdkFlush").getString("result"))
        } finally { scope.cancel(); Dispatchers.resetMain() }
    }

}
