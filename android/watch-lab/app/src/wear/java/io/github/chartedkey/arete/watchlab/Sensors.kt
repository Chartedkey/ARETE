package io.github.chartedkey.arete.watchlab

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.health.services.client.HealthServices
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DataTypeAvailability
import androidx.health.services.client.data.DeltaDataType
import androidx.health.services.client.getCapabilities
import androidx.health.services.client.unregisterMeasureCallback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant

internal fun now() = Receipt(Instant.now(), SystemClock.elapsedRealtime())
internal fun Context.isGranted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

internal interface SensorObserver {
    fun points(points: List<Point>, receipt: Receipt)
    fun event(code: String)
    fun failure(code: String, error: Throwable? = null)
}

internal interface SensorHandle {
    suspend fun flush(trace: SdkFlushTrace) {}
    suspend fun close()
}

internal interface SensorSource {
    suspend fun capabilities(): List<Capability>
    suspend fun start(observer: SensorObserver): SensorHandle
}

internal class SensorFailure(val code: String, cause: Throwable? = null) : Exception(code, cause)

internal val samsungTypes = linkedMapOf(
    "HR + IBI" to setOf("HEART_RATE_CONTINUOUS"),
    "Акселерометр" to setOf("ACCELEROMETER_CONTINUOUS", "ACCELEROMETER"),
    "EDA" to setOf("EDA_CONTINUOUS"),
    "PPG" to setOf("PPG_CONTINUOUS", "PPG_ON_DEMAND", "PPG_GREEN", "PPG_RED", "PPG_IR"),
    "Температура кожи" to setOf("SKIN_TEMPERATURE", "SKIN_TEMPERATURE_ON_DEMAND", "SKIN_TEMPERATURE_CONTINUOUS"),
    "Температура среды (в SkinTemperature)" to setOf("SKIN_TEMPERATURE", "SKIN_TEMPERATURE_ON_DEMAND", "SKIN_TEMPERATURE_CONTINUOUS"),
    "SpO₂" to setOf("SPO2", "SPO2_ON_DEMAND"),
    "ЭКГ" to setOf("ECG", "ECG_ON_DEMAND"),
    "BIA" to setOf("BIA", "BIA_ON_DEMAND"),
    "MF-BIA" to setOf("MF_BIA_ON_DEMAND"),
    "Потеря пота" to setOf("SWEAT_LOSS")
)

internal class WearServicesSource(private val context: Context) : SensorSource {
    private val client get() = HealthServices.getClient(context)

    override suspend fun capabilities(): List<Capability> = listOf(
        probe("ЧСС · Measure") { DataType.HEART_RATE_BPM in client.measureClient.getCapabilities().supportedDataTypesMeasure },
        probe("ЧСС · Passive") { DataType.HEART_RATE_BPM in client.passiveMonitoringClient.getCapabilities().supportedDataTypesPassiveMonitoring },
        probe("ЧСС · Exercise") {
            val capabilities = client.exerciseClient.getCapabilities()
            capabilities.supportedExerciseTypes.any {
                DataType.HEART_RATE_BPM in capabilities.getExerciseTypeCapabilities(it).supportedDataTypes
            }
        },
        Capability("Health Services", "IBI", CapabilityState.UNSUPPORTED)
    )

    private suspend fun probe(label: String, query: suspend () -> Boolean): Capability {
        val state = try {
            when (withTimeoutOrNull(4_000) { query() }) {
                true -> CapabilityState.SUPPORTED
                false -> CapabilityState.UNSUPPORTED
                null -> CapabilityState.FAILED
            }
        } catch (_: SecurityException) {
            CapabilityState.PERMISSION_DENIED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            CapabilityState.FAILED
        }
        return Capability("Health Services", label, state)
    }

    override suspend fun start(observer: SensorObserver): SensorHandle {
        val measure = client.measureClient
        val pending = kotlinx.coroutines.CompletableDeferred<Unit>()
        val callback = object : MeasureCallback {
            override fun onRegistered() { pending.complete(Unit) }
            override fun onRegistrationFailed(throwable: Throwable) {
                pending.completeExceptionally(SensorFailure("measure_registration_failed", throwable))
            }

            override fun onAvailabilityChanged(dataType: DeltaDataType<*, *>, availability: Availability) {
                when (availability) {
                    DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY -> observer.event("off_body")
                    DataTypeAvailability.AVAILABLE -> observer.event("sensor_available")
                    DataTypeAvailability.UNAVAILABLE -> observer.event("sensor_unavailable")
                }
            }

            override fun onDataReceived(data: DataPointContainer) {
                val receipt = now()
                observer.points(data.getData(DataType.HEART_RATE_BPM).map { point ->
                    Point(point.timeDurationFromBoot.toMillis(), "elapsed_since_boot_ms",
                        point.value.takeIf(Double::isFinite), null)
                }, receipt)
            }
        }
        try {
            measure.registerMeasureCallback(DataType.HEART_RATE_BPM, callback)
            if (withTimeoutOrNull(6_000) { pending.await(); true } != true) throw SensorFailure("measure_timeout")
        } catch (error: Throwable) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                withTimeoutOrNull(3_000) { runCatching { measure.unregisterMeasureCallback(DataType.HEART_RATE_BPM, callback) } }
            }
            throw error
        }
        return object : SensorHandle {
            override suspend fun close() { measure.unregisterMeasureCallback(DataType.HEART_RATE_BPM, callback) }
        }
    }
}

internal fun Context.bleCapabilities(): Capability {
    if (!packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
        return Capability("Android", "Bluetooth LE", CapabilityState.UNSUPPORTED)
    }
    val granted = Build.VERSION.SDK_INT < 31 || isGranted(Manifest.permission.BLUETOOTH_CONNECT)
    return Capability("Android", "Bluetooth LE",
        if (granted) CapabilityState.SUPPORTED else CapabilityState.PERMISSION_DENIED,
        "Без поиска и подключения к датчикам")
}
