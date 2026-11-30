package dev.westyx.nexus

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The file-secret contract, measured rather than read.
 *
 * `Files.write` and `File.writeText` take no mode at all, so a JVM
 * implementation that looks correct produces whatever the process umask allows -
 * `0664` on a typical machine. Only reading the permissions back off the
 * materialised file proves otherwise, which is what these tests do.
 */
class FileSecretTest {

    private val fileSecret = """"tls.key": {"value": "PRIVATE-MATERIAL", "version": 1, "type": "file", "source": "service"}"""

    @Test
    fun `a materialised file secret is owner-read-write only, inside an owner-only directory`() = runTest {
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(syncBody(secrets = fileSecret)))
        val path = Path.of(client.getSecretFilePath("tls.key"))

        assertEquals("PRIVATE-MATERIAL", Files.readString(path))
        assumePosix(path) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(path),
                "the secret file must be 0600 from the moment it exists",
            )
            assertEquals(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
                Files.getPosixFilePermissions(path.parent),
                "the containing directory must be 0700",
            )
        }
        client.close()
    }

    @Test
    fun `the filename leaks neither the key name nor the value`() = runTest {
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(syncBody(secrets = fileSecret)))
        val path = client.getSecretFilePath("tls.key")
        // The path reaches application logs, environment variables and process
        // listings, so both halves are hashed.
        assertFalse(path.contains("tls.key"), "the key name is in the path: $path")
        assertFalse(path.contains("PRIVATE-MATERIAL"), "the value is in the path: $path")
        client.close()
    }

    @Test
    fun `close() removes the files and the directory`() = runTest {
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine(syncBody(secrets = fileSecret)))
        val path = Path.of(client.getSecretFilePath("tls.key"))
        val directory = path.parent
        assertTrue(Files.exists(path))

        client.close()

        assertFalse(Files.exists(path), "the secret file survived close()")
        assertFalse(Files.exists(directory), "the secret directory survived close()")
    }

    @Test
    fun `a client with no file secrets creates no directory at all`() = runTest {
        val before = tempDirectoryCount()
        val client = NexusClient.create(testConfig(), engine = syncOnlyEngine())
        // The default fixture has only a text secret.
        assertEquals(before, tempDirectoryCount(), "a client with no file secrets must leave nothing behind")
        client.close()
    }

    @Test
    fun `a secret dropped from the snapshot has its file removed`() = runTest {
        var call = 0
        val engine = MockEngine { _ ->
            call++
            val secrets = if (call == 1) fileSecret else ""
            respond(syncBody(secrets = secrets), HttpStatusCode.OK, jsonHeaders)
        }
        val client = NexusClient.create(testConfig(), engine = engine)
        val path = Path.of(client.getSecretFilePath("tls.key"))
        assertTrue(Files.exists(path))

        client.sync()

        assertFalse(Files.exists(path), "a secret no longer in the snapshot must not be left on disk")
        client.close()
    }

    @Test
    fun `two clients holding the same secret get separate files`() = runTest {
        val first = NexusClient.create(testConfig(), engine = syncOnlyEngine(syncBody(secrets = fileSecret)))
        val second = NexusClient.create(testConfig(), engine = syncOnlyEngine(syncBody(secrets = fileSecret)))
        val firstPath = Path.of(first.getSecretFilePath("tls.key"))
        val secondPath = Path.of(second.getSecretFilePath("tls.key"))

        assertFalse(
            firstPath == secondPath,
            "a shared path would let whichever client is disposed first unlink the other's secret",
        )

        first.close()
        assertTrue(Files.exists(secondPath), "closing one client must not remove the other's file")
        second.close()
    }

    private fun tempDirectoryCount(): Int {
        val tmp = Path.of(System.getProperty("java.io.tmpdir"))
        return Files.newDirectoryStream(tmp, "nexus-secrets-*").use { it.count() }
    }

    private inline fun assumePosix(path: Path, block: () -> Unit) {
        if (path.fileSystem.supportedFileAttributeViews().contains("posix")) block()
    }
}
