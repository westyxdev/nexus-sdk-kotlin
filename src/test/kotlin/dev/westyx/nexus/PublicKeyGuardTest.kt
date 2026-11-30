package dev.westyx.nexus

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The secret-access guard must refuse a public key by EITHER signal: the `wxp_`
 * prefix or the backend's sync-reported `key_type`. Trusting only the prefix
 * would let a public key issued without it reach secret material.
 */
class PublicKeyGuardTest {

    @Test
    fun `a pk key_type from sync refuses secret access even without the wxp_ prefix`() = runTest {
        // Backend (wxs_) prefix, but the server classifies the key as public.
        val engine = syncOnlyEngine(
            syncBody(
                keyType = "pk",
                secrets = """"db.url": {"value": "postgres://leak", "version": 1, "type": "text", "source": "service"}""",
            ),
        )
        val client = NexusClient.createInternal(testConfig(apiKey = "wxs_test"), engine = engine)
        try {
            assertFailsWith<NexusPublicKeyException> { client.getSecret("db.url") }
            assertFailsWith<NexusPublicKeyException> { client.getSecretFilePath("db.url") }
            assertFailsWith<NexusPublicKeyException> { client.setSecret("db.url", "v") }
            assertFailsWith<NexusPublicKeyException> { client.deleteSecret("db.url") }
            assertFailsWith<NexusPublicKeyException> { client.deleteSecretVersion("db.url", 1) }
        } finally {
            client.close()
        }
    }

    @Test
    fun `a wxp_ prefix refuses secret access even when the server reports sk`() = runTest {
        val client = NexusClient.createInternal(
            testConfig(apiKey = "wxp_test"),
            engine = syncOnlyEngine(syncBody(keyType = "sk")),
        )
        try {
            assertFailsWith<NexusPublicKeyException> { client.getSecret("db.url") }
        } finally {
            client.close()
        }
    }

    @Test
    fun `a backend key with an sk key_type still reads secrets`() = runTest {
        val client = NexusClient.createInternal(
            testConfig(apiKey = "wxs_test"),
            engine = syncOnlyEngine(
                syncBody(
                    keyType = "sk",
                    secrets = """"db.url": {"value": "postgres://ok", "version": 1, "type": "text", "source": "service"}""",
                ),
            ),
        )
        try {
            kotlin.test.assertEquals("postgres://ok", client.getSecret("db.url"))
        } finally {
            client.close()
        }
    }
}
