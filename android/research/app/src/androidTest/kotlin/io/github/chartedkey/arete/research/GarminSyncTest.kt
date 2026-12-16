package io.github.chartedkey.arete.research

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.garmin.*
import io.github.chartedkey.arete.research.core.*
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GarminSyncTest {
    @Test fun changingPeriodAfterAnErrorOnTheFirstRequestStartsTheNewPlan() = runBlocking {
        withHistory {
            val offline = sync { _, _, _ -> PageResult.Failed(SourceFailure.Transport) }
            val failure = runCatching { offline.collect(connection, today) {} }.exceptionOrNull() as GarminFailure
            assertEquals(SourceFailure.Transport, failure.problem)
            val stopped = checkNotNull(repository.checkpoint(source))
            assertEquals("garmin3/${stopped.page}/0", stopped.nextCursor)

            val replacementStart = today.minusDays(1)
            val requests = replacePlan(stopped, replacementStart, GarminSyncMode.INCREMENTAL)
            assertTrue(requests.any { it.first == replacementStart })
        }
    }

    @Test fun changingModeAfterCancellationOfFirstRequestStartsGapCollection() = runBlocking {
        withHistory {
            val start = today.minusDays(1)
            val reached = CompletableDeferred<GarminRequest>()
            val runningSync = sync { _, request, _ ->
                reached.complete(request)
                awaitCancellation()
            }
            kotlinx.coroutines.coroutineScope {
                val running = async { runningSync.collect(connection, start) {} }
                assertEquals(today, reached.await().last)
                running.cancelAndJoin()
            }
            val stopped = checkNotNull(repository.checkpoint(source))
            assertEquals("garmin3/${stopped.page}/0", stopped.nextCursor)
            assertEquals(GarminSyncMode.INCREMENTAL, runningSync.status(connection.id).resumeMode)

            val requests = replacePlan(stopped, start, GarminSyncMode.GAPS)
            assertTrue(requests.all { it.first == start && it.last == start })
        }
    }

    @Test fun changingPeriodAndModeAfterFirstRequest429WaitsForRetryAfter() = runBlocking {
        withHistory {
            val rateKey = "garmin.personal.retryAt"
            val previousRateLimit = repository.setting(rateKey)
            var clock = Instant.now()
            val retryAt = Instant.ofEpochSecond(clock.epochSecond + 120)
            try {
                val limited = sync(now = { clock }) { _, _, _ -> PageResult.Failed(SourceFailure.RateLimited(retryAt.epochSecond)) }
                val failure = runCatching { limited.collect(connection, today.minusDays(2)) {} }.exceptionOrNull() as GarminFailure
                assertEquals(SourceFailure.RateLimited(retryAt.epochSecond), failure.problem)
                val stopped = checkNotNull(repository.checkpoint(source))
                assertEquals("garmin3/${stopped.page}/0", stopped.nextCursor)
                assertEquals(retryAt, limited.status(connection.id).retryAt)

                val start = today.minusDays(1)
                val waiting = sync(now = { clock }) { _, _, _ -> error("Requested Garmin before Retry-After") }
                val beforeDeadline = runCatching {
                    waiting.collect(connection, start, GarminSyncMode.GAPS) {}
                }.exceptionOrNull() as GarminFailure
                assertEquals(failure.problem, beforeDeadline.problem)
                assertEquals(stopped, repository.checkpoint(source))
                assertHistoryPreserved()

                clock = retryAt
                val requests = replacePlan(stopped, start, GarminSyncMode.GAPS, now = { clock })
                assertTrue(requests.all { it.first == start && it.last == start })
            } finally {
                repository.putSetting(rateKey, previousRateLimit ?: Instant.EPOCH.toString())
            }
        }
    }

    @Test fun aStoredLegacyCursorResumesAtItsSavedIndex() = runBlocking {
        withHistory {
            val plan = GarminPlan.create(today, today, GarminSyncMode.INCREMENTAL, emptyList())
            val before = repository.checkpoint(source)
            val saved = repository.savePageWithSettings(source, before,
                ResearchPage(emptyList(), emptyList(), emptyMap(), "garmin2/1"),
                mapOf("garmin.${connection.id.value}.plan" to plan.encode())) as WriteOutcome.Accepted
            val requests = mutableListOf<GarminRequest>()
            val resumed = sync { _, request, date ->
                requests += request
                if (requests.size == 1) assertEquals(saved.checkpoint, repository.checkpoint(source))
                page(request, date)
            }
            resumed.collect(connection, today) {}
            assertEquals(plan.requests.drop(1), requests)
            assertHistoryPreserved()
        }
    }

    private class HistoryFixture(val app: ResearchApplication, val connection: Connection, val source: SourceId) {
        val repository = app.repository
        val today = LocalDate.now()
        private val historicalDate = today.minusDays(10)
        private val metric = app.garminAdapter.descriptor.metrics.first { it.kind == ValueKind.SCALAR }
        private val coverage = DailyCoverage(historicalDate, metric.id, Availability.AVAILABLE)
        private val original = Original("fixture:historical", "application/json", """{"synthetic":true}""".encodeToByteArray())
        private lateinit var expectedHistory: List<HistoryItem>
        private lateinit var expectedDigests: List<String>

        suspend fun seed() {
            repository.register(connection, Source(source, connection.id, connection.label, true), emptyList(),
                app.garminAdapter.descriptor.metrics)
            val fact = Measurement("fixture:daily", 1, metric.id, metric.canonicalUnit,
                ObservedInterval(historicalDate.atStartOfDay().toInstant(java.time.ZoneOffset.UTC), localDate = historicalDate),
                Provenance(null, "Synthetic fixture", null, Method.UNKNOWN), 1.0, originalKey = original.key)
            val page = ResearchPage(listOf(fact), listOf(original), mapOf(metric.id to Availability.AVAILABLE), null,
                retainOriginals = true, assignLocalRevisions = true, dailyCoverage = listOf(coverage))
            assertTrue(repository.savePage(source, null, page) is WriteOutcome.Accepted)
            expectedHistory = repository.history(false).filter { it.source.id == source }
            expectedDigests = repository.sourceOriginalDigests(source)
            assertEquals(1, expectedHistory.size)
            assertEquals(1, expectedDigests.size)
        }

        suspend fun assertHistoryPreserved() {
            assertEquals(expectedHistory, repository.history(false).filter { it.source.id == source })
            assertEquals(expectedDigests, repository.sourceOriginalDigests(source))
            assertArrayEquals(original.bytes, repository.readSourceOriginal(source, expectedDigests.single())?.bytes)
            assertEquals(listOf(coverage), repository.dailyCoverage(source, historicalDate, historicalDate))
        }

        fun sync(now: () -> Instant = Instant::now, fetch: suspend (Connection, GarminRequest, LocalDate) -> PageResult) =
            GarminSync(repository, app.garminAdapter, app.updateEngine, now = now, fetchPage = fetch)

        fun page(request: GarminRequest, asOf: LocalDate) = PageResult.Received(
            ResearchPage(emptyList(), emptyList(), emptyMap(), null,
                dailyCoverage = request.coverage(Availability.EMPTY, asOf))
        )

        suspend fun replacePlan(stopped: Checkpoint, start: LocalDate, mode: GarminSyncMode,
            now: () -> Instant = Instant::now): List<GarminRequest> {
            val requests = mutableListOf<GarminRequest>()
            var firstCheckpoint: Checkpoint? = null
            val replacement = sync(now) { _, request, asOf ->
                requests += request
                val current = checkNotNull(repository.checkpoint(source))
                val page = page(request, asOf)
                if (requests.size == 1) {
                    firstCheckpoint = current
                    assertEquals(stopped.page + 1, current.page)
                    assertEquals("garmin3/${current.page}/0", current.nextCursor)
                    assertNotEquals(stopped.nextCursor, current.nextCursor)

                    val planKey = "garmin.${connection.id.value}.plan"
                    val storedPlan = repository.setting(planKey)
                    assertEquals(WriteOutcome.StaleCheckpoint, repository.savePageWithSettings(source, stopped, page.page,
                        mapOf(planKey to "stale fixture plan")))
                    assertEquals(storedPlan, repository.setting(planKey))
                    assertEquals(WriteOutcome.InvalidPage, repository.savePage(source, current, page.page.copy(nextCursor = current.nextCursor)))
                    assertEquals(current, repository.checkpoint(source))
                    assertHistoryPreserved()
                }
                if (requests.size == 2) {
                    val previous = checkNotNull(firstCheckpoint)
                    assertEquals("garmin3/${previous.page}/1", current.nextCursor)
                    assertEquals(WriteOutcome.StaleCheckpoint, repository.savePage(source, previous, page.page))
                }
                page
            }
            replacement.collect(connection, start, mode) {}
            assertTrue(repository.checkpoint(source)?.complete == true)
            assertTrue(requests.distinct().size == requests.size)
            assertHistoryPreserved()
            return requests
        }
    }

    private suspend fun withHistory(test: suspend HistoryFixture.() -> Unit) = withTimeout(60_000) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResearchApplication
        val id = ConnectionId(UUID.randomUUID().toString())
        val connection = Connection(id, GARMIN_PROVIDER, null, "Synthetic Garmin replacement fixture", ConnectionState.CONNECTED)
        val fixture = HistoryFixture(app, connection, SourceId("garmin.${id.value}"))
        fixture.seed()
        try {
            fixture.test()
        } finally {
            app.repository.disconnect(id)
        }
    }

    @Test fun offlineCancellationAndCompetingSyncKeepTheFirstUncommittedRequest() = runBlocking {
        withTimeout(60_000) {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResearchApplication
            val repository = app.repository
            val id = ConnectionId(UUID.randomUUID().toString())
            val source = SourceId("garmin.${id.value}")
            val connection = Connection(id, GARMIN_PROVIDER, null, "Synthetic Garmin sync fixture", ConnectionState.CONNECTED)
            repository.register(connection, Source(source, id, connection.label, true), emptyList(),
                app.garminAdapter.descriptor.metrics)
            val date = LocalDate.now()
            fun page(request: GarminRequest, today: LocalDate) = PageResult.Received(
                ResearchPage(emptyList(), emptyList(), emptyMap(), null,
                    dailyCoverage = request.coverage(Availability.EMPTY, today))
            )

            try {
                var count = 0
                var failedAt: GarminRequest? = null
                val initial = GarminSync(repository, app.garminAdapter, app.updateEngine) { _, request, today ->
                    if (++count == 1) page(request, today) else {
                        failedAt = request
                        PageResult.Failed(SourceFailure.Transport)
                    }
                }
                val failure = runCatching { initial.collect(connection, date) {} }.exceptionOrNull() as GarminFailure
                assertEquals(SourceFailure.Transport, failure.problem)
                val saved = checkNotNull(repository.checkpoint(source))
                assertEquals("garmin3/${saved.page - 1}/1", saved.nextCursor)
                val reached = CompletableDeferred<GarminRequest>()
                val restarted = GarminSync(repository, app.garminAdapter, app.updateEngine) { _, request, _ ->
                    reached.complete(request)
                    awaitCancellation()
                }
                val running = async { restarted.collect(connection, date) {} }
                assertEquals(failedAt, reached.await())
                assertTrue(runCatching { restarted.collect(connection, date) {} }.exceptionOrNull() is GarminSyncBusy)
                running.cancelAndJoin()
                assertEquals(saved, repository.checkpoint(source))

                val remaining = mutableListOf<GarminRequest>()
                val finalSync = GarminSync(repository, app.garminAdapter, app.updateEngine) { _, request, today ->
                    remaining += request
                    page(request, today)
                }
                finalSync.collect(connection, date) {}
                assertEquals(failedAt, remaining.first())
                assertEquals(6, remaining.size)
                assertTrue(repository.checkpoint(source)?.complete == true)
                val coverage = repository.dailyCoverage(source, date, date)
                assertEquals(app.garminAdapter.descriptor.metrics.size, coverage.size)
                assertTrue(coverage.all { it.provisional && it.status == Availability.EMPTY })
            } finally {
                repository.disconnect(id)
            }
        }
        Unit
    }

    @Test fun scheduledRecheckIsBoundedAndCannotReplaceAnUnfinishedPlan() = runBlocking {
        withHistory {
            val first = today.minusDays(6)
            val last = today.minusDays(4)
            val key = "garmin.${connection.id.value}.start"
            repository.putSetting(key, today.minusDays(30).toString())
            val failed = sync { _, _, _ -> PageResult.Failed(SourceFailure.Transport) }
            assertTrue(runCatching { failed.collect(connection, first, scheduledEnd = last) {} }.isFailure)
            val before = repository.checkpoint(source)
            val requests = mutableListOf<GarminRequest>()
            val resumed = sync { _, request, date ->
                requests += request
                page(request, date)
            }
            assertTrue(runCatching { resumed.collect(connection, today, scheduledEnd = today) {} }.isFailure)
            assertEquals(before, repository.checkpoint(source))
            assertEquals(first, resumed.pending(connection.id)?.first)
            resumed.collect(connection, first, scheduledEnd = last) {}
            assertNull(resumed.pending(connection.id))
            assertEquals(today.minusDays(30).toString(), repository.setting(key))
            assertTrue(requests.isNotEmpty())
            assertTrue(requests.all { it.first >= first && it.last <= last })
            val initial = requests.toList()
            requests.clear()
            resumed.collect(connection, first, scheduledEnd = last) {}
            assertEquals(initial, requests)
            assertHistoryPreserved()
        }
    }
}
