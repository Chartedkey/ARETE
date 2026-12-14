package io.github.chartedkey.arete.research

import android.app.Application
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import io.github.chartedkey.arete.research.connectors.garmin.GarminAdapter
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import io.github.chartedkey.arete.research.update.UpdateEngineOwner
import io.github.chartedkey.arete.research.update.UpdateChannel

class ResearchApplication : Application(), UpdateEngineOwner {
    internal val repository by lazy { RoomResearchRepository.open(this) }
    internal val garminAdapter by lazy { GarminAdapter { id -> GarminKeyStore(this, id) } }
    internal val garminSync by lazy { GarminSync(repository, garminAdapter, updateEngine) }
    override val updateEngine by lazy {
        val channel = UpdateChannel.entries.single { it.wire == BuildConfig.INITIAL_UPDATE_CHANNEL }
        ResearchUpdateEngine(this, repository::validateAfterUpdate, channel)
    }
}
