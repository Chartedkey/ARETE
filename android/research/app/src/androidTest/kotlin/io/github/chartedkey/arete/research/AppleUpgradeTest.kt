package io.github.chartedkey.arete.research

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class AppleUpgradeTest {
    @Test fun homePairAndFactsSurviveUpdate() {
        // Only the dedicated upgrade run may seed the isolated CI installation.
        val phase = InstrumentationRegistry.getArguments().getString("apple_upgrade") ?: return
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val hash = sha256().digest("synthetic-apple".toByteArray())
        val allowed = setOf(AppleGroup.HEALTH, AppleGroup.FOOD, AppleGroup.WORKOUT)
        val day = "2025-03-04"
        val body = """{"data":{"metrics":[{"name":"step_count","units":"count",
            "data":[{"date":"$day 12:00:00 +0000","qty":42,"source":"Demo"}]}]}}"""
        val pair = ApplePairing(context)
        AppleStore(context, "apple-upgrade-test.db").use { store ->
            if (phase == "seed") {
                assertFalse(pair.active)
                val edit = context.getSharedPreferences("apple.home", Context.MODE_PRIVATE).edit()
                    .putBoolean("http", true).putString("url", SIMPLE_URL).putString("hash", hash.b64())
                allowed.forEach { edit.putBoolean(it.name, true) }
                assertTrue(edit.commit())
                store.ingest(body.byteInputStream(), allowed, false, route = AppleFeed.METRICS)
            } else {
                assertEquals("verify", phase)
                assertEquals(1, store.packets(AppleFeed.METRICS).size)
                val result = store.ingest(body.byteInputStream(), allowed, false, route = AppleFeed.METRICS)
                assertTrue(result.summary.contains("повторов 1"))
            }
            assertTrue(pair.active && pair.simple)
            assertArrayEquals(hash, pair.hash)
            assertEquals(allowed, pair.groups)
            assertEquals(SIMPLE_URL, pair.url)
            store.readableDatabase.rawQuery("SELECT day, metric, origin, qty, state FROM facts", null).use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(day, rows.getString(0))
                assertEquals("step_count", rows.getString(1))
                assertEquals("Demo", rows.getString(2))
                assertEquals(42.0, rows.getDouble(3), 0.0)
                assertEquals(1, rows.getInt(4))
                assertFalse(rows.moveToNext())
            }
            assertTrue(store.history(day, day, false).single().contains("step_count"))
        }
    }
}
