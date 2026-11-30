package dev.westyx.nexus

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A credential-bearing request must never chase a redirect to another origin: the
 * client would resend the API key / session JWT to the redirect target. The API
 * and stream clients therefore refuse redirects, the same guard the metadata
 * client already carries.
 */
class RedirectPolicyTest {

    private companion object {
        const val CREDENTIAL = "wxs_secret_value"
        const val ORIGIN = "api.westyx.dev"
        const val ELSEWHERE = "evil.example"
    }

    private fun redirectingEngine(seen: MutableList<Pair<String, String?>>) = MockEngine { request ->
        seen += request.url.host to request.headers["X-Nexus-API-Key"]
        if (request.url.host == ORIGIN) {
            respond(
                "",
                HttpStatusCode.Found,
                headersOf(HttpHeaders.Location, "https://$ELSEWHERE/stolen"),
            )
        } else {
            respond("ok", HttpStatusCode.OK)
        }
    }

    @Test
    fun `the API client does not follow a cross-origin redirect and does not leak the credential`() = runTest {
        val seen = mutableListOf<Pair<String, String?>>()
        val client = buildApiClient(redirectingEngine(seen))
        val response = client.get("https://$ORIGIN/v1/sync") { header("X-Nexus-API-Key", CREDENTIAL) }
        client.close()

        assertEquals(HttpStatusCode.Found, response.status, "the redirect must surface, not be chased")
        assertEquals(1, seen.size, "exactly one request was issued: $seen")
        assertTrue(seen.none { it.first == ELSEWHERE }, "the request reached the redirect target: $seen")
    }

    @Test
    fun `the stream client does not follow a cross-origin redirect and does not leak the credential`() = runTest {
        val seen = mutableListOf<Pair<String, String?>>()
        val client = buildStreamClient(redirectingEngine(seen))
        val response = client.get("https://$ORIGIN/v1/stream") { header("X-Nexus-API-Key", CREDENTIAL) }
        client.close()

        assertEquals(HttpStatusCode.Found, response.status, "the redirect must surface, not be chased")
        assertEquals(1, seen.size, "exactly one request was issued: $seen")
        assertTrue(seen.none { it.first == ELSEWHERE }, "the request reached the redirect target: $seen")
    }
}
