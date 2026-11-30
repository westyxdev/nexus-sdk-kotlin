package dev.westyx.nexus

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class GetAllConfigsTest {

    @Test
    fun `getAllConfigs returns a defensive copy of all synced configs`() = runTest {
        val configs = """
            "service.name": {"value": "kotlin", "source": "service"},
            "service.limit": {"value": 10, "source": "service"},
            "service.enabled": {"value": true, "source": "service"}
        """.trimIndent()
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(syncBody(configs = configs)))
        client.use {
            val all = it.getAllConfigs()
            assertEquals(3, all.size)
            assertEquals(JsonPrimitive("kotlin"), all["service.name"])
            assertEquals(JsonPrimitive(10), all["service.limit"])
            assertEquals(JsonPrimitive(true), all["service.enabled"])
        }
    }
}
