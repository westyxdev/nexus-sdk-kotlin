package dev.westyx.nexus

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf

/** JSON content-type headers, needed by every mocked JSON response. */
internal val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

/**
 * A `/v1/sync` body.
 *
 * Values are parameters so a test can seed the exact secret or config it later
 * asserts on, rather than matching against a literal buried in a fixture.
 */
internal fun syncBody(
    keyType: String = "sk",
    serviceKind: String = "backend",
    configs: String = """"greeting": {"value": "hello", "source": "service"}""",
    secrets: String = """"db.url": {"value": "postgres://...", "version": 1, "type": "text", "source": "service"}""",
    flags: String = """"feature-x": {"is_active": true, "source": "service"}""",
): String = """
    {
      "synced_at": "2024-01-01T00:00:00Z",
      "key_type": "$keyType",
      "service_kind": "$serviceKind",
      "configs": {$configs},
      "secrets": {$secrets},
      "flags": {$flags}
    }
""".trimIndent()

/** A mock engine that serves [body] on `/v1/sync` and 404 elsewhere. */
internal fun syncOnlyEngine(body: String = syncBody()): MockEngine = MockEngine { request ->
    if (request.url.encodedPath == "/v1/sync") {
        respond(body, HttpStatusCode.OK, jsonHeaders)
    } else {
        respond("", HttpStatusCode.NotFound)
    }
}

/** Builds a config for a backend (`wxs_`) key against a test endpoint. */
internal fun testConfig(
    apiKey: String? = "wxs_test",
    observer: NexusObserver = NoopNexusObserver,
    logger: org.slf4j.Logger = RecordingLogger(),
    ttl: kotlin.time.Duration = kotlin.time.Duration.parse("60s"),
    wif: dev.westyx.nexus.wif.WifConfig? = null,
): NexusConfig = NexusConfig(
    baseUrl = "https://test.westyx.dev",
    apiKey = apiKey,
    ttl = ttl,
    wif = wif,
    observer = observer,
    logger = logger,
)

/** Shorthand for a handler that only cares about the request path. */
internal fun MockRequestHandleScope.jsonOk(body: String): HttpResponseData =
    respond(body, HttpStatusCode.OK, jsonHeaders)

/** True when the request targets the sync endpoint. */
internal fun HttpRequestData.isSync(): Boolean = url.encodedPath == "/v1/sync"
