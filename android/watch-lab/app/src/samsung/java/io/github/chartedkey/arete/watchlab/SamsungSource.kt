package io.github.chartedkey.arete.watchlab

import android.Manifest
import android.content.Context
import com.samsung.android.service.health.tracking.ConnectionListener
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.HealthTrackerException
import com.samsung.android.service.health.tracking.HealthTrackingService
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.HealthTrackerType
import com.samsung.android.service.health.tracking.data.ValueKey.HeartRateSet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

internal class SamsungSource(private val context: Context) : SensorSource {
    override suspend fun capabilities(): List<Capability> {
        val connection = Connection(context)
        return try {
            connection.connect()
            val supported = connection.service.trackingCapability.supportHealthTrackerTypes.map { it.name }.toSet()
            val version = connection.service.trackingCapability.version
            samsungTypes.map { (label, trackerTypes) ->
                val detail = if (label.startsWith("Температура среды")) "Поле поддержанного трекера, измерение не проверено"
                    else "Health Sensor Service $version"
                Capability("Samsung", label, if (trackerTypes.any(supported::contains)) CapabilityState.SUPPORTED
                    else CapabilityState.UNSUPPORTED, detail)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val state = when (error) {
                is SecurityException -> CapabilityState.PERMISSION_DENIED
                is SensorFailure -> if (error.code == "service_not_installed") CapabilityState.UNSUPPORTED else CapabilityState.FAILED
                else -> CapabilityState.FAILED
            }
            samsungTypes.keys.map { Capability("Samsung", it, state, (error as? SensorFailure)?.code) }
        } finally {
            connection.close()
        }
    }

    override suspend fun start(observer: SensorObserver): SensorHandle {
        if (!context.isGranted(Manifest.permission.BODY_SENSORS)) throw SensorFailure("body_permission_denied")
        val connection = Connection(context, observer)
        var tracker: HealthTracker? = null
        try {
            connection.connect()
            if (HealthTrackerType.HEART_RATE_CONTINUOUS !in connection.service.trackingCapability.supportHealthTrackerTypes) {
                throw SensorFailure("hr_ibi_unsupported")
            }
            val assigned = connection.service.getHealthTracker(HealthTrackerType.HEART_RATE_CONTINUOUS)
            tracker = assigned
            val flush = SdkFlush({ now().elapsed })
            val callbackGate = SensorCallbackGate()
            val reportedAfterRelease = AtomicBoolean()
            assigned.setEventListener(object : HealthTracker.TrackerEventListener {
                override fun onDataReceived(data: List<DataPoint>) {
                    val receipt = now()
                    val accepted = callbackGate.deliver {
                        try {
                            flush.delivered(receipt.elapsed, data.size)
                            observer.points(data.map { point ->
                                Point(point.timestamp, "sdk_timestamp_ms", point.getValue(HeartRateSet.HEART_RATE),
                                    point.getValue(HeartRateSet.HEART_RATE_STATUS),
                                    point.getValue(HeartRateSet.IBI_LIST)?.toList(),
                                    point.getValue(HeartRateSet.IBI_STATUS_LIST)?.toList())
                            }, receipt)
                        } catch (error: Exception) {
                            observer.failure("samsung_callback_error", error)
                        }
                    }
                    if (!accepted && reportedAfterRelease.compareAndSet(false, true)) {
                        observer.event("samsung_data_callback_after_release")
                    }
                }

                override fun onFlushCompleted() { callbackGate.deliver { flush.completed() } }

                override fun onError(error: HealthTracker.TrackerError) {
                    callbackGate.deliver {
                        observer.failure(when (error) {
                            HealthTracker.TrackerError.SDK_POLICY_ERROR -> "samsung_sdk_policy"
                            HealthTracker.TrackerError.PERMISSION_ERROR -> "samsung_permission_error"
                        })
                    }
                }
            })
            return object : SensorHandle {
                override suspend fun flush(trace: SdkFlushTrace) = flush.run(trace, assigned::flush)

                override suspend fun close() {
                    try {
                        try { assigned.unsetEventListener() } finally { connection.close() }
                    } finally {
                        // Accept callbacks already entering the adapter until listener release returns.
                        callbackGate.seal()
                    }
                }
            }
        } catch (error: Throwable) {
            try { tracker?.unsetEventListener() } finally { connection.close() }
            throw error
        }
    }

    private class Connection(context: Context, private val observer: SensorObserver? = null) : ConnectionListener {
        private val connected = CompletableDeferred<Unit>()
        private val closing = AtomicBoolean()
        val service = HealthTrackingService(this, context)

        suspend fun connect() {
            service.connectService()
            if (withTimeoutOrNull(8_000) { connected.await(); true } != true) throw SensorFailure("samsung_connect_timeout")
        }

        fun close() {
            if (closing.compareAndSet(false, true)) service.disconnectService()
        }

        override fun onConnectionSuccess() { connected.complete(Unit) }

        override fun onConnectionEnded() {
            if (closing.get()) return
            val failure = SensorFailure("samsung_disconnected")
            if (!connected.completeExceptionally(failure)) observer?.failure(failure.code)
        }

        override fun onConnectionFailed(error: HealthTrackerException) {
            val code = when (error.errorCode) {
                HealthTrackerException.PACKAGE_NOT_INSTALLED -> "service_not_installed"
                HealthTrackerException.OLD_PLATFORM_VERSION -> "service_upgrade_required"
                else -> "samsung_connection_failed"
            }
            if (!connected.completeExceptionally(SensorFailure(code, error))) observer?.failure(code, error)
        }
    }
}
