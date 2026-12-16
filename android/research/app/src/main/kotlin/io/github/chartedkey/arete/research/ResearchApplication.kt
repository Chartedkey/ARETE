package io.github.chartedkey.arete.research

import android.app.Application
import io.github.chartedkey.arete.research.connectors.googlehealth.GoogleHealthAdapter
import io.github.chartedkey.arete.research.connectors.googlehealth.GoogleHealthApi
import java.io.File
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import io.github.chartedkey.arete.research.connectors.garmin.GarminAdapter
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import io.github.chartedkey.arete.research.update.UpdateEngineOwner
import io.github.chartedkey.arete.research.update.UpdateChannel

class ResearchApplication : Application(), UpdateEngineOwner {
    internal val apple by lazy { AppleStore(this) }
    internal val repository by lazy { RoomResearchRepository.open(this) }
    internal val automaticSync by lazy { AutomaticSync(this) }
    internal val garminAdapter by lazy { GarminAdapter { id -> GarminKeyStore(this, id) } }
    internal val garminSync by lazy { GarminSync(repository, garminAdapter, updateEngine) }
    internal val training by lazy { repository.training(File(noBackupFilesDir, "training-originals")) }
    internal val trainingSync by lazy { GarminTrainingSync(repository, training, garminAdapter, garminSync, updateEngine) }
    internal val corosSync by lazy { CorosSync(this) }
    internal val corosStore by lazy { CorosAccountStore(this) }
    internal val coros by lazy {
        io.github.chartedkey.arete.research.connectors.coros.CorosClient(corosStore, BuildConfig.COROS_DOCUMENT.ifEmpty { null })
    }
    internal val googleSession by lazy { GoogleHealthSession(this) }
    internal val googleApi by lazy { GoogleHealthApi(googleSession) }
    internal val googleAdapter by lazy { GoogleHealthAdapter() }
    internal val googleSync by lazy {
        GoogleHealthSync(repository, training, updateEngine, googleSession, googleApi, googleAdapter)
    }
    override val updateEngine by lazy {
        val channel = UpdateChannel.entries.single { it.wire == BuildConfig.INITIAL_UPDATE_CHANNEL }
        ResearchUpdateEngine(this, { repository.validateAfterUpdate() && training.validateOriginals() }, channel)
    }
}
