package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.core.OriginalStatus
import io.github.chartedkey.arete.research.core.SourceId
import io.github.chartedkey.arete.research.core.TrainingKey
import io.github.chartedkey.arete.research.core.TrainingStatus
import io.github.chartedkey.arete.research.data.TrainingWork
import org.junit.Assert.*
import org.junit.Test

class FitDownloadRequestTest {
    private val ready = TrainingWork(TrainingKey(SourceId("fixture"), "1"), TrainingStatus.AVAILABLE,
        TrainingStatus.AVAILABLE, TrainingStatus.AVAILABLE, "\"etag\"", 1, 1, null, OriginalStatus.AVAILABLE)

    @Test fun missingOrCorruptFitAlwaysRequestsFullBodyEvenWithUnchangedDetailAndEtag() {
        for (status in listOf(null, OriginalStatus.MISSING, OriginalStatus.CORRUPT)) {
            assertEquals(FitDownloadRequest(null), fitDownloadRequest(ready.copy(localOriginals = status), false))
        }
    }

    @Test fun conditionalRequestsAreOnlyUsedForVerifiedOriginalsWithChangedDetail() {
        assertNull(fitDownloadRequest(ready, false))
        assertEquals(FitDownloadRequest("\"etag\""), fitDownloadRequest(ready.copy(detailRevision = 2), false))
        assertEquals(FitDownloadRequest(null), fitDownloadRequest(ready.copy(detailRevision = 2), true))
    }
}
