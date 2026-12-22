package dev.westyx.nexus

import dev.westyx.nexus.wif.EnvReader
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The endpoint from `WESTYX_SERVICE_ENDPOINT` when [NexusConfig.baseUrl] is empty. */
class ServiceEndpointTest {

    private val requested = mutableListOf<String>()

    private val engine = MockEngine { request ->
        requested += request.url.toString()
        respond(syncBody(), HttpStatusCode.OK, jsonHeaders)
    }

    @Test
    fun `the variable supplies the endpoint, trimmed and without its trailing slash`() = runTest {
        create(config(), envOf("  https://env.westyx.dev/  ")).close()
        assertEquals(listOf("https://env.westyx.dev/v1/sync"), requested)
    }

    @Test
    fun `a blank field counts as empty`() = runTest {
        create(config(baseUrl = "   "), envOf("https://env.westyx.dev")).close()
        assertEquals(listOf("https://env.westyx.dev/v1/sync"), requested)
    }

    @Test
    fun `the field wins over the variable`() = runTest {
        create(config(baseUrl = "https://field.westyx.dev"), envOf("https://env.westyx.dev")).close()
        assertEquals(listOf("https://field.westyx.dev/v1/sync"), requested)
    }

    @Test
    fun `the variable is not read when the field is set`() = runTest {
        val env: EnvReader = { name ->
            if (name == NexusConfig.SERVICE_ENDPOINT_ENV) error("read $name") else null
        }
        create(config(baseUrl = "https://field.westyx.dev"), env).close()
    }

    @Test
    fun `neither source names both`() = runTest {
        val ex = assertFailsWith<NexusConfigException> { create(config(), envOf(null)) }
        assertContains(ex.message.orEmpty(), "pass it in NexusConfig or set WESTYX_SERVICE_ENDPOINT")
    }

    @Test
    fun `a blank variable counts as unset`() = runTest {
        val ex = assertFailsWith<NexusConfigException> { create(config(), envOf("   ")) }
        assertContains(ex.message.orEmpty(), "is required")
    }

    @Test
    fun `an invalid variable names the variable`() = runTest {
        val ex = assertFailsWith<NexusConfigException> { create(config(), envOf("svc.westyx.dev")) }
        assertContains(ex.message.orEmpty(), "\"WESTYX_SERVICE_ENDPOINT\": \"svc.westyx.dev\" is not a valid URL")
    }

    @Test
    fun `a plain http variable names the variable`() = runTest {
        val ex = assertFailsWith<NexusConfigException> { create(config(), envOf("http://svc.westyx.dev")) }
        assertContains(ex.message.orEmpty(), "\"WESTYX_SERVICE_ENDPOINT\": must use https")
    }

    @Test
    fun `a plain http field names the field`() = runTest {
        val ex = assertFailsWith<NexusConfigException> {
            create(config(baseUrl = "http://svc.westyx.dev"), envOf("https://env.westyx.dev"))
        }
        assertContains(ex.message.orEmpty(), "\"baseUrl\": must use https")
    }

    @Test
    fun `http on loopback from the variable is accepted`() = runTest {
        create(config(), envOf("http://localhost:8080")).close()
        assertEquals(listOf("http://localhost:8080/v1/sync"), requested)
    }

    @Test
    fun `a config needs no endpoint argument`() {
        assertEquals("", NexusConfig(apiKey = "wxs_test").baseUrl)
    }

    private suspend fun create(config: NexusConfig, env: EnvReader): NexusClient =
        NexusClient.createInternal(config, engine = engine, env = env)

    private fun config(baseUrl: String = ""): NexusConfig =
        NexusConfig(baseUrl = baseUrl, apiKey = "wxs_test", logger = RecordingLogger())

    private fun envOf(endpoint: String?): EnvReader =
        { name -> if (name == NexusConfig.SERVICE_ENDPOINT_ENV) endpoint else null }
}
