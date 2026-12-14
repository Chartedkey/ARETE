package io.github.chartedkey.arete.research

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.garmin.*
import io.github.chartedkey.arete.research.core.*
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
                val saved = repository.checkpoint(source)
                assertEquals("garmin2/1", saved?.nextCursor)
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
}
