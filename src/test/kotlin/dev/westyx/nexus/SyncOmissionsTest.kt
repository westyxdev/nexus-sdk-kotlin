package dev.westyx.nexus

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The server leaves out a secret that has no value and a config whose secret reference does not
 * resolve, and reports both in a top-level `errors` array.
 */
class SyncOmissionsTest {
    private val omissions = """
        {"synced_at":"2026-10-03T08:01:00Z","key_type":"sk","service_kind":"backend",
         "errors":[
          {"code":"config_unresolved_secret","resource_type":"config","key":"greeting","secret":"db.url","detail":"not delivered"},
          {"code":"secret_not_set","resource_type":"secret","key":"db.url","detail":"no value yet"}]}
    """.trimIndent()

    @Test
    fun `omitted values are dropped and the errors array is accepted`() = runTest {
        var calls = 0
        val engine = MockEngine { request ->
            if (!request.isSync()) return@MockEngine respond("", HttpStatusCode.NotFound)
            calls += 1
            jsonOk(if (calls == 1) syncBody() else omissions)
        }
        val client = NexusClient.create(testConfig(), engine = engine)
        try {
            assertEquals("postgres://...", client.getSecret("db.url"))
            assertEquals("hello", client.getString("greeting", ""))

            client.sync()

            assertFailsWith<NexusSecretNotFoundException> { client.getSecret("db.url") }
            assertEquals("fallback", client.getString("greeting", "fallback"))
        } finally {
            client.close()
        }
    }
}
