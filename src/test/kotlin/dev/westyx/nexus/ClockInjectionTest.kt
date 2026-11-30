package dev.westyx.nexus

import kotlinx.coroutines.test.runTest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The injected [Clock] must drive the client's own time reads, not just the
 * credential-file expiry match. A wall-clock `Instant.now()` anywhere inside the
 * client would defeat deterministic testing of the TTL, the session window and
 * the quarantine clamp; the snapshot timestamp is the observable proof that the
 * sync path reads the clock.
 */
class ClockInjectionTest {

    @Test
    fun `the snapshot timestamp comes from the injected clock, not the wall clock`() = runTest {
        val fixed = Instant.parse("2030-01-01T00:00:00Z")
        val client = NexusClient.createInternal(
            testConfig(),
            engine = syncOnlyEngine(),
            clock = Clock.fixed(fixed, ZoneOffset.UTC),
        )
        try {
            assertEquals(fixed, client.syncedAt(), "syncedAt must read the injected clock")
        } finally {
            client.close()
        }
    }
}
