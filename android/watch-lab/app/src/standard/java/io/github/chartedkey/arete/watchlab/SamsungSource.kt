package io.github.chartedkey.arete.watchlab

import android.content.Context

internal class SamsungSource(@Suppress("UNUSED_PARAMETER") context: Context) : SensorSource {
    override suspend fun capabilities() = samsungTypes.keys.map {
        Capability("Samsung", it, CapabilityState.NOT_TESTED, "SDK отсутствует в сборке")
    }

    override suspend fun start(observer: SensorObserver): SensorHandle = throw SensorFailure("sdk_not_in_build")
}
