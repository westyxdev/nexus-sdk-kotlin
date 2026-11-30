package dev.westyx.nexus.openfeature

import dev.openfeature.sdk.ErrorCode
import dev.openfeature.sdk.Reason
import dev.openfeature.sdk.Value
import dev.westyx.nexus.NexusClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Unit tests for [NexusProvider].
 *
 * MockK controls the [NexusClient] in-memory state without starting an HTTP
 * server. Each test configures a client accessor and asserts the provider's
 * [dev.openfeature.sdk.ProviderEvaluation] fields.
 */
class NexusProviderTest {

    private val client: NexusClient = mockk()
    private val provider = NexusProvider(client)

    // -------------------------------------------------------------------------
    // Metadata
    // -------------------------------------------------------------------------

    @Test
    fun `metadata returns the Nexus name`() {
        assertEquals("Nexus", provider.getMetadata().name)
    }

    // -------------------------------------------------------------------------
    // Boolean / flag
    // -------------------------------------------------------------------------

    @Test
    fun `getBooleanEvaluation - flag active - returns true with STATIC reason`() {
        every { client.findFlag("dark-mode") } returns true
        val result = provider.getBooleanEvaluation("dark-mode", false, null)
        assertEquals(true, result.value)
        assertEquals(Reason.STATIC.toString(), result.reason)
        assertEquals("true", result.variant)
        assertNull(result.errorCode)
    }

    @Test
    fun `getBooleanEvaluation - flag inactive - returns false, not the default`() {
        every { client.findFlag("new-ui") } returns false
        val result = provider.getBooleanEvaluation("new-ui", true, null)
        assertEquals(false, result.value)
        assertEquals(Reason.STATIC.toString(), result.reason)
        assertNull(result.errorCode)
    }

    @Test
    fun `getBooleanEvaluation - flag absent - FLAG_NOT_FOUND with the default`() {
        // The distinction this asserts is the point of findFlag: without it,
        // "absent" and "off" were the same boolean and every miss looked like a
        // deliberate false.
        every { client.findFlag("no-such-flag") } returns null
        val result = provider.getBooleanEvaluation("no-such-flag", true, null)
        assertEquals(true, result.value)
        assertEquals(Reason.DEFAULT.toString(), result.reason)
        assertEquals(ErrorCode.FLAG_NOT_FOUND, result.errorCode)
    }

    // -------------------------------------------------------------------------
    // String
    // -------------------------------------------------------------------------

    @Test
    fun `getStringEvaluation - found string - returns the value`() {
        every { client.getJson("greeting") } returns JsonPrimitive("hello")
        val result = provider.getStringEvaluation("greeting", "default", null)
        assertEquals("hello", result.value)
        assertEquals(Reason.STATIC.toString(), result.reason)
        assertEquals("hello", result.variant)
        assertNull(result.errorCode)
    }

    @Test
    fun `getStringEvaluation - key absent - FLAG_NOT_FOUND`() {
        every { client.getJson("no-key") } returns null
        val result = provider.getStringEvaluation("no-key", "default", null)
        assertEquals("default", result.value)
        assertEquals(Reason.DEFAULT.toString(), result.reason)
        assertEquals(ErrorCode.FLAG_NOT_FOUND, result.errorCode)
    }

    @Test
    fun `getStringEvaluation - numeric value - TYPE_MISMATCH`() {
        every { client.getJson("max-items") } returns JsonPrimitive(42)
        val result = provider.getStringEvaluation("max-items", "default", null)
        assertEquals("default", result.value)
        assertEquals(Reason.ERROR.toString(), result.reason)
        assertEquals(ErrorCode.TYPE_MISMATCH, result.errorCode)
    }

    @Test
    fun `getStringEvaluation - object value - TYPE_MISMATCH`() {
        every { client.getJson("payload") } returns JsonObject(mapOf("mode" to JsonPrimitive("dark")))
        val result = provider.getStringEvaluation("payload", "default", null)
        assertEquals("default", result.value)
        assertEquals(ErrorCode.TYPE_MISMATCH, result.errorCode)
    }

    // -------------------------------------------------------------------------
    // Double
    // -------------------------------------------------------------------------

    @Test
    fun `getDoubleEvaluation - found number - returns the value`() {
        every { client.getJson("threshold") } returns JsonPrimitive(3.14)
        val result = provider.getDoubleEvaluation("threshold", 0.0, null)
        assertEquals(3.14, result.value, 0.001)
        assertEquals(Reason.STATIC.toString(), result.reason)
        assertNull(result.errorCode)
    }

    @Test
    fun `getDoubleEvaluation - integer coerced to double`() {
        every { client.getJson("max-items") } returns JsonPrimitive(42)
        val result = provider.getDoubleEvaluation("max-items", 0.0, null)
        assertEquals(42.0, result.value, 0.001)
        assertEquals(Reason.STATIC.toString(), result.reason)
    }

    @Test
    fun `getDoubleEvaluation - key absent - FLAG_NOT_FOUND`() {
        every { client.getJson("no-key") } returns null
        val result = provider.getDoubleEvaluation("no-key", -1.0, null)
        assertEquals(-1.0, result.value, 0.001)
        assertEquals(ErrorCode.FLAG_NOT_FOUND, result.errorCode)
    }

    @Test
    fun `getDoubleEvaluation - string value - TYPE_MISMATCH`() {
        every { client.getJson("greeting") } returns JsonPrimitive("hello")
        val result = provider.getDoubleEvaluation("greeting", 0.0, null)
        assertEquals(0.0, result.value, 0.001)
        assertEquals(ErrorCode.TYPE_MISMATCH, result.errorCode)
    }

    // -------------------------------------------------------------------------
    // Integer
    // -------------------------------------------------------------------------

    @Test
    fun `getIntegerEvaluation - found integer - returns the value`() {
        every { client.getJson("max-items") } returns JsonPrimitive(42)
        val result = provider.getIntegerEvaluation("max-items", 0, null)
        assertEquals(42, result.value)
        assertEquals(Reason.STATIC.toString(), result.reason)
        assertNull(result.errorCode)
    }

    @Test
    fun `getIntegerEvaluation - a fractional value is a TYPE_MISMATCH, not a truncated Int`() {
        // 3.9 is not 3. Narrowing it while reporting a successful static
        // resolution hands the caller a wrong number with nothing to indicate it -
        // the same reasoning the out-of-range case below already followed.
        every { client.getJson("threshold") } returns JsonPrimitive(3.9)
        val result = provider.getIntegerEvaluation("threshold", 0, null)
        assertEquals(0, result.value)
        assertEquals(Reason.ERROR.toString(), result.reason)
        assertEquals(ErrorCode.TYPE_MISMATCH, result.errorCode)
    }

    @Test
    fun `getIntegerEvaluation - a whole-numbered value is an integer`() {
        // JSON has one number type, so 8.0 is the integer 8.
        every { client.getJson("limit") } returns JsonPrimitive(8.0)
        val result = provider.getIntegerEvaluation("limit", 0, null)
        assertEquals(8, result.value)
        assertEquals(Reason.STATIC.toString(), result.reason)
        assertEquals("8", result.variant)
        assertNull(result.errorCode)
    }

    @Test
    fun `getIntegerEvaluation - a value beyond Int range is a TYPE_MISMATCH, not a saturated Int`() {
        // Returning Int.MAX_VALUE here is a wrong answer presented as a
        // successful evaluation, and the caller has no way to tell.
        every { client.getJson("snowflake-id") } returns JsonPrimitive(9007199254740993L)
        val result = provider.getIntegerEvaluation("snowflake-id", -1, null)
        assertEquals(-1, result.value)
        assertEquals(ErrorCode.TYPE_MISMATCH, result.errorCode)
    }

    @Test
    fun `getIntegerEvaluation - key absent - FLAG_NOT_FOUND`() {
        every { client.getJson("no-key") } returns null
        val result = provider.getIntegerEvaluation("no-key", -1, null)
        assertEquals(-1, result.value)
        assertEquals(ErrorCode.FLAG_NOT_FOUND, result.errorCode)
    }

    @Test
    fun `getIntegerEvaluation - string value - TYPE_MISMATCH`() {
        every { client.getJson("greeting") } returns JsonPrimitive("hello")
        val result = provider.getIntegerEvaluation("greeting", 0, null)
        assertEquals(0, result.value)
        assertEquals(ErrorCode.TYPE_MISMATCH, result.errorCode)
    }

    // -------------------------------------------------------------------------
    // Object
    // -------------------------------------------------------------------------

    @Test
    fun `getObjectEvaluation - string config - returns a string Value`() {
        every { client.getJson("greeting") } returns JsonPrimitive("hello")
        val result = provider.getObjectEvaluation("greeting", Value(""), null)
        assertEquals(Reason.STATIC.toString(), result.reason)
        assertNull(result.errorCode)
        assertEquals("hello", result.value.asString())
    }

    @Test
    fun `getObjectEvaluation - boolean config - returns a boolean Value`() {
        every { client.getJson("flag-as-config") } returns JsonPrimitive(true)
        val result = provider.getObjectEvaluation("flag-as-config", Value(false), null)
        assertEquals(Reason.STATIC.toString(), result.reason)
        assertEquals(true, result.value.asBoolean())
    }

    @Test
    fun `getObjectEvaluation - object config - returns a structured Value`() {
        every { client.getJson("payload") } returns JsonObject(
            mapOf(
                "mode" to JsonPrimitive("dark"),
                "retries" to JsonPrimitive(3),
                "nested" to JsonObject(mapOf("enabled" to JsonPrimitive(true))),
            )
        )
        val result = provider.getObjectEvaluation("payload", Value(""), null)
        assertEquals(Reason.STATIC.toString(), result.reason)
        assertNull(result.errorCode)

        // A serialized JSON string would type-check but push the parsing back onto
        // the application, and asStructure() would be null for every composite.
        val structure = assertNotNull(result.value.asStructure(), "expected a structured Value")
        assertEquals("dark", structure.getValue("mode").asString())
        assertEquals(3, structure.getValue("retries").asInteger())
        assertEquals(
            true,
            assertNotNull(structure.getValue("nested").asStructure()).getValue("enabled").asBoolean(),
        )
    }

    @Test
    fun `getObjectEvaluation - array config - returns a list Value`() {
        every { client.getJson("regions") } returns JsonArray(
            listOf(JsonPrimitive("eu-central-1"), JsonPrimitive("eu-west-1"))
        )
        val result = provider.getObjectEvaluation("regions", Value(""), null)
        val list = assertNotNull(result.value.asList(), "expected a list Value")
        assertEquals(listOf("eu-central-1", "eu-west-1"), list.map { it.asString() })
    }

    @Test
    fun `getObjectEvaluation - key absent - FLAG_NOT_FOUND`() {
        every { client.getJson("no-key") } returns null
        val result = provider.getObjectEvaluation("no-key", Value("fallback"), null)
        assertEquals(ErrorCode.FLAG_NOT_FOUND, result.errorCode)
        assertEquals("fallback", result.value.asString())
    }

    // -------------------------------------------------------------------------
    // Object - numeric exactness
    // -------------------------------------------------------------------------

    @Test
    fun `getObjectEvaluation - an integer beyond Int range is its exact decimal text, nested too`() {
        every { client.getJson("payload") } returns JsonObject(
            mapOf(
                "tenant" to JsonPrimitive("acme"),
                "snowflake" to JsonPrimitive(9007199254740993L),
                "nested" to JsonObject(mapOf("id" to JsonPrimitive(9007199254740993L))),
            )
        )
        val result = provider.getObjectEvaluation("payload", Value(""), null)
        assertEquals(Reason.STATIC.toString(), result.reason)
        assertNull(result.errorCode)

        // A Double slot would hold 9007199254740992 - a different number reported
        // as a success. The decimal text is the only lossless slot Value has.
        val structure = assertNotNull(result.value.asStructure(), "expected a structured Value")
        assertEquals("acme", structure.getValue("tenant").asString())
        assertEquals("9007199254740993", structure.getValue("snowflake").asString())
        assertEquals(
            "9007199254740993",
            assertNotNull(structure.getValue("nested").asStructure()).getValue("id").asString(),
        )
    }

    @Test
    fun `getObjectEvaluation - an out-of-range integer inside an array is its exact decimal text`() {
        every { client.getJson("ids") } returns JsonArray(
            listOf(JsonPrimitive(3), JsonPrimitive(9007199254740993L))
        )
        val result = provider.getObjectEvaluation("ids", Value(""), null)
        val list = assertNotNull(result.value.asList(), "expected a list Value")
        assertEquals(3, list[0].asInteger())
        assertEquals("9007199254740993", list[1].asString())
    }

    @Test
    fun `getObjectEvaluation - an integer beyond Int but exact in a Double is still decimal text`() {
        // 5_000_000_000 fits a Double exactly, and it is a string anyway: the
        // discriminator is the Value type's 32-bit integer slot, not what a Double
        // happens to represent - the same rule as the .NET and Spring Boot bridges.
        every { client.getJson("payload") } returns JsonObject(
            mapOf("count" to JsonPrimitive(5_000_000_000L))
        )
        val result = provider.getObjectEvaluation("payload", Value(""), null)
        val structure = assertNotNull(result.value.asStructure(), "expected a structured Value")
        assertEquals("5000000000", structure.getValue("count").asString())
    }

    @Test
    fun `getObjectEvaluation - ordinary integers and fractional numbers are unchanged`() {
        every { client.getJson("payload") } returns JsonObject(
            mapOf(
                "retries" to JsonPrimitive(3),
                "ratio" to JsonPrimitive(0.25),
            )
        )
        val result = provider.getObjectEvaluation("payload", Value(""), null)
        val structure = assertNotNull(result.value.asStructure(), "expected a structured Value")
        assertEquals(3, structure.getValue("retries").asInteger())
        assertEquals(0.25, structure.getValue("ratio").asDouble())
    }

    @Test
    fun `the scalar and composite paths differ on purpose for an out-of-range integer`() {
        // getIntegerEvaluation answers TYPE_MISMATCH: the caller asked for an Int
        // and cannot have one. getObjectEvaluation carries the exact decimal text:
        // the object exists and failing the whole structure over one field would
        // lose the rest of it. Both are deliberate - do not unify them.
        every { client.getJson("snowflake-id") } returns JsonPrimitive(9007199254740993L)
        val scalar = provider.getIntegerEvaluation("snowflake-id", 0, null)
        assertEquals(ErrorCode.TYPE_MISMATCH, scalar.errorCode)

        every { client.getJson("payload") } returns JsonObject(
            mapOf("id" to JsonPrimitive(9007199254740993L))
        )
        val composite = provider.getObjectEvaluation("payload", Value(""), null)
        assertNull(composite.errorCode)
        val structure = assertNotNull(composite.value.asStructure(), "expected a structured Value")
        assertEquals("9007199254740993", structure.getValue("id").asString())
    }
}
