package dev.westyx.nexus

import dev.westyx.nexus.wif.WifProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WifProviderEnumTest {

    @Test
    fun `every entry carries its exact wire string`() {
        // Asserted against a literal map rather than derived, so a typo in a new
        // entry fails here instead of at a customer.
        assertEquals(
            mapOf(
                WifProvider.KUBERNETES to "kubernetes",
                WifProvider.AWS to "aws",
                WifProvider.AWS_IAM to "aws_iam",
                WifProvider.GCP to "gcp",
                WifProvider.AZURE to "azure",
                WifProvider.DEVELOPER to "developer",
                WifProvider.AUTO to "auto",
            ),
            WifProvider.entries.associateWith { it.wire },
        )
    }

    @Test
    fun `toString is the wire value`() {
        WifProvider.entries.forEach { assertEquals(it.wire, it.toString()) }
    }

    @Test
    fun `fromWire round-trips every entry`() {
        WifProvider.entries.forEach { assertEquals(it, WifProvider.fromWire(it.wire)) }
    }

    @Test
    fun `fromWire returns null for anything else`() {
        listOf("gcp-v2", "", "AWS_IAM", "AwsIam", " aws").forEach {
            assertNull(WifProvider.fromWire(it), "fromWire(\"$it\")")
        }
    }

    @Test
    fun `the identifier is the mechanical SCREAMING_SNAKE of the wire value`() {
        // Error messages and stack traces print the identifier, so a reader must
        // be able to map it back to the wire value without a table.
        WifProvider.entries.forEach { assertEquals(it.wire.uppercase(), it.name) }
    }

    @Test
    fun `no two entries share a wire value`() {
        assertEquals(
            WifProvider.entries.size,
            WifProvider.entries.map { it.wire }.toSet().size,
        )
    }
}
