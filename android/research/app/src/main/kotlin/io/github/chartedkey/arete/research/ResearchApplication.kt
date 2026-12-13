package io.github.chartedkey.arete.research

import android.app.Application
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import io.github.chartedkey.arete.research.update.UpdateEngineOwner

class ResearchApplication : Application(), UpdateEngineOwner {
    internal val repository by lazy { RoomResearchRepository.open(this) }
    override val updateEngine by lazy { ResearchUpdateEngine(this, repository::validateAfterUpdate) }
}
