package io.github.chartedkey.arete.research.connectors

import io.github.chartedkey.arete.research.core.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RegistryTest {
    @Test fun acceptsDifferentNumbersOfAdaptersIncludingASeventh() {
        for (size in listOf(0, 1, 2, 3, 6)) {
            val registry = AdapterRegistry(demoAdapters().take(size))
            assertEquals(size, registry.descriptors.size)
            assertEquals(size > 0, registry.find(ProviderId("demo-1")) != null)
        }
        val seventh = DemoAdapter(ProviderId("extra"), "Дополнительный", 7)
        val registry = AdapterRegistry(demoAdapters() + seventh)
        assertSame(seventh, registry.find(ProviderId("extra")))
    }

    @Test fun stableDevicesAreScopedToConnectionAndCursorIsTyped() = runTest {
        val adapter = demoAdapters().first()
        val first = Connection(ConnectionId("a"), adapter.descriptor.provider, AccountRef("a"), "A", ConnectionState.CONNECTED)
        val second = first.copy(id = ConnectionId("b"), account = AccountRef("b"))
        assertEquals(2, adapter.devices(first).size)
        assertEquals(adapter.devices(first).map(Device::ref), adapter.devices(second).map(Device::ref))
        assertNotEquals(adapter.devices(first), adapter.devices(second))
        val initial = (adapter.read(first, null) as PageResult.Received).page
        val following = (adapter.read(first, initial.nextCursor) as PageResult.Received).page
        assertNull(following.nextCursor)
        assertNull(following.measurements.single().samples.last().value)
        assertEquals(PageResult.Failed(SourceFailure.InvalidCursor), adapter.read(first, "bad"))
        assertEquals(PageResult.Failed(SourceFailure.NotConnected), adapter.read(first.copy(state = ConnectionState.DISCONNECTED), null))
    }
}
