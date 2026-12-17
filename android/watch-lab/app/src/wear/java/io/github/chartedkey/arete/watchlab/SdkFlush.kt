package io.github.chartedkey.arete.watchlab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal enum class FlushResult {
    NOT_APPLICABLE, SKIPPED_UNSAFE, REJECTED, TIMEOUT, COMPLETION_OBSERVED, GRACE_LIMIT, ERROR, CANCELLED
}

internal class SdkFlushTrace(private val log: (String, JSONObject?, Throwable?) -> Unit) {
    @Volatile var result = FlushResult.NOT_APPLICABLE
    private var requested: Long? = null
    private var returned: Long? = null
    private var accepted: Boolean? = null
    private var completed: Long? = null
    private var duplicateCompletions = 0
    private var unexpectedCompletions = 0
    private var callbacksBeforeCompletion = 0
    private var callbacksAfterCompletion = 0
    private var emptyCallbacks = 0
    private var callbackPoints = 0L
    private var lastCallback: Long? = null

    @Synchronized
    fun request(time: Long) {
        requested = time
        log("sdk_flush_requested", JSONObject().put("elapsedMs", time), null)
    }

    @Synchronized
    fun returned(time: Long, ok: Boolean) {
        returned = time
        accepted = ok
        log("sdk_flush_returned", JSONObject().put("accepted", ok).put("elapsedMs", time), null)
    }

    @Synchronized
    fun completion(time: Long) {
        when {
            requested == null -> unexpectedCompletions++
            completed != null -> duplicateCompletions++
            else -> {
                completed = time
                log("sdk_flush_callback", JSONObject().put("elapsedMs", time), null)
            }
        }
    }

    @Synchronized
    fun data(time: Long, count: Int) {
        if (completed == null) callbacksBeforeCompletion++ else callbacksAfterCompletion++
        if (count == 0) emptyCallbacks++
        callbackPoints += count
        lastCallback = maxOf(time, lastCallback ?: time)
    }

    @Synchronized
    fun unexpected(count: Int) { unexpectedCompletions += count }

    @Synchronized
    fun hasCompletion() = completed != null

    fun finish(value: FlushResult, error: Throwable? = null) {
        result = value
        log("sdk_flush_result", json(), error)
    }

    @Synchronized
    fun json() = JSONObject()
        .put("result", result.name).put("attempts", if (requested == null) 0 else 1)
        .put("requestElapsedMs", requested ?: JSONObject.NULL)
        .put("returnElapsedMs", returned ?: JSONObject.NULL).put("returnedAccepted", accepted ?: JSONObject.NULL)
        .put("returnLatencyMs", returned?.let { end -> requested?.let { end - it } } ?: JSONObject.NULL)
        .put("completionElapsedMs", completed ?: JSONObject.NULL)
        .put("completionLatencyMs", completed?.let { end -> requested?.let { end - it } } ?: JSONObject.NULL)
        .put("duplicateCompletions", duplicateCompletions).put("unexpectedCompletions", unexpectedCompletions)
        .put("dataCallbacksBeforeCompletion", callbacksBeforeCompletion)
        .put("dataCallbacksAfterCompletion", callbacksAfterCompletion)
        .put("emptyDataCallbacks", emptyCallbacks).put("deliveredPointsDuringRequest", callbackPoints)
        .put("lastRequestDataCallbackElapsedMs", lastCallback ?: JSONObject.NULL)
}

internal class SdkFlush(
    private val elapsed: () -> Long,
    private val completionLimitMs: Long = 4_000,
    private val quietMs: Long = 750,
    private val graceLimitMs: Long = 1_500
) {
    private class Request(val trace: SdkFlushTrace) {
        val completed = CompletableDeferred<Unit>()
        val afterCompletion = Channel<Unit>(Channel.CONFLATED)
    }

    // The SDK callback carries no request ID. This listener makes at most one flush request.
    @Volatile private var request: Request? = null
    private var earlyCompletions = 0

    fun delivered(receivedElapsed: Long, count: Int) {
        val current = request ?: return
        current.trace.data(receivedElapsed, count)
        if (count != 0 && current.trace.hasCompletion()) current.afterCompletion.trySend(Unit)
    }

    @Synchronized
    fun completed() {
        val current = request ?: run { earlyCompletions++; return }
        current.trace.completion(elapsed())
        current.completed.complete(Unit)
    }

    @Synchronized
    private fun begin(trace: SdkFlushTrace): Request {
        check(request == null) { "One flush per Samsung listener" }
        trace.request(elapsed())
        trace.unexpected(earlyCompletions)
        return Request(trace).also { request = it }
    }

    suspend fun run(trace: SdkFlushTrace, callSdk: () -> Boolean) {
        val current = begin(trace)
        try {
            val accepted = callSdk()
            trace.returned(elapsed(), accepted)
            if (!accepted) {
                trace.finish(FlushResult.REJECTED)
                return
            }
            if (withTimeoutOrNull(completionLimitMs) { current.completed.await(); true } != true) {
                trace.finish(FlushResult.TIMEOUT)
                return
            }
            // Completion and data use different callbacks and an empty flush has no data callback.
            // Wait for quiet after completion, with a second absolute cap for continuous deliveries.
            val quiet = withTimeoutOrNull(graceLimitMs) {
                while (withTimeoutOrNull(quietMs) { current.afterCompletion.receive() } != null) { /* event-driven */ }
                true
            } == true
            trace.finish(if (quiet) FlushResult.COMPLETION_OBSERVED else FlushResult.GRACE_LIMIT)
        } catch (cancelled: CancellationException) {
            trace.finish(FlushResult.CANCELLED)
            throw cancelled
        } catch (error: Exception) {
            trace.finish(FlushResult.ERROR, error)
        }
    }
}

internal class SensorCallbackGate {
    private var closed = false

    @Synchronized
    fun deliver(action: () -> Unit): Boolean {
        if (closed) return false
        action()
        return true
    }

    @Synchronized
    fun seal() { closed = true }
}
