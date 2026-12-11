package io.github.chartedkey.arete.watchlab

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SdkFlushTest {
    @Test fun completionBeforeDataKeepsListenerAliveDuringBoundedGrace() = runTest {
        val trace = SdkFlushTrace { _, _, _ -> }
        val sdk = SdkFlush({ testScheduler.currentTime }, 400, 75, 150)
        sdk.completed() // A completion before the request cannot satisfy it.
        launch {
            delay(10)
            sdk.completed()
            delay(20)
            sdk.delivered(testScheduler.currentTime, 3)
            sdk.completed() // This must not produce another request or reset the wait.
        }
        sdk.run(trace) { true }
        val snapshot = trace.json()
        assertEquals(FlushResult.COMPLETION_OBSERVED, trace.result)
        assertEquals(1, snapshot.getInt("attempts"))
        assertEquals(10, snapshot.getLong("completionLatencyMs"))
        assertEquals(1, snapshot.getInt("unexpectedCompletions"))
        assertEquals(1, snapshot.getInt("duplicateCompletions"))
        assertEquals(3L, snapshot.getLong("deliveredPointsDuringRequest"))
        assertEquals(1, snapshot.getInt("dataCallbacksAfterCompletion"))
        assertEquals(105L, testScheduler.currentTime)
    }

    @Test fun synchronousDataBeforeCompletionIsCounted() = runTest {
        val trace = SdkFlushTrace { _, _, _ -> }
        val sdk = SdkFlush({ testScheduler.currentTime }, 400, 75, 150)
        sdk.run(trace) {
            sdk.delivered(testScheduler.currentTime, 4)
            sdk.completed()
            true
        }
        val snapshot = trace.json()
        assertEquals(FlushResult.COMPLETION_OBSERVED, trace.result)
        assertEquals(1, snapshot.getInt("dataCallbacksBeforeCompletion"))
        assertEquals(0, snapshot.getInt("dataCallbacksAfterCompletion"))
        assertEquals(4L, snapshot.getLong("deliveredPointsDuringRequest"))
    }

    @Test fun emptyFlushMayCompleteWithoutAnyDataCallback() = runTest {
        val trace = SdkFlushTrace { _, _, _ -> }
        val sdk = SdkFlush({ testScheduler.currentTime }, 400, 75, 150)
        sdk.run(trace) { sdk.completed(); true }
        assertEquals(FlushResult.COMPLETION_OBSERVED, trace.result)
        assertEquals(0, trace.json().getInt("dataCallbacksBeforeCompletion"))
        assertEquals(0, trace.json().getInt("dataCallbacksAfterCompletion"))
        assertEquals(0, trace.json().getInt("emptyDataCallbacks"))
    }

    @Test fun falseErrorAndTimeoutHaveDifferentResults() = runTest {
        val rejected = SdkFlushTrace { _, _, _ -> }
        SdkFlush({ testScheduler.currentTime }, 400, 75, 150).run(rejected) { false }
        assertEquals(FlushResult.REJECTED, rejected.result)
        assertFalse(rejected.json().getBoolean("returnedAccepted"))
        assertEquals(0L, testScheduler.currentTime)

        val timed = SdkFlushTrace { _, _, _ -> }
        val sdk = SdkFlush({ testScheduler.currentTime }, 400, 75, 150)
        sdk.run(timed) { sdk.delivered(0, 0); true }
        assertEquals(FlushResult.TIMEOUT, timed.result)
        assertTrue(timed.json().isNull("completionElapsedMs"))
        assertEquals(1, timed.json().getInt("emptyDataCallbacks"))
        assertEquals(400L, testScheduler.currentTime)
        sdk.completed() // Late callbacks are logged without changing the timeout result.
        assertEquals(FlushResult.TIMEOUT, timed.result)
        assertEquals(400L, timed.json().getLong("completionElapsedMs"))

        val failure = SdkFlushTrace { _, _, _ -> }
        SdkFlush({ testScheduler.currentTime }).run(failure) { error("SDK rejected operation") }
        assertEquals(FlushResult.ERROR, failure.result)
        assertTrue(failure.json().isNull("returnedAccepted"))
    }

    @Test fun repeatedBatchesCannotExtendGraceIndefinitely() = runTest {
        val trace = SdkFlushTrace { _, _, _ -> }
        val sdk = SdkFlush({ testScheduler.currentTime }, 400, 75, 150)
        launch {
            repeat(8) {
                delay(25)
                sdk.delivered(testScheduler.currentTime, 2)
            }
        }
        sdk.run(trace) { sdk.completed(); true }
        assertEquals(FlushResult.GRACE_LIMIT, trace.result)
        assertEquals(150L, testScheduler.currentTime)
    }
}
