package dev.westyx.nexus

import org.slf4j.Logger
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock

/**
 * Materialises `type=file` secrets on disk and hands the application their paths.
 *
 * The guarantees, and why each one is shaped the way it is:
 *
 *  - **The directory is per client and unguessable.** `Files.createTempDirectory`
 *    produces a random name and, on POSIX, `0700`. Two clients in one process -
 *    or two processes on one host - therefore never share a directory, so one
 *    disposing cannot unlink the other's files.
 *  - **The directory is created on first use, not at construction.** A client
 *    with no file-type secrets leaves nothing behind at all, and a client whose
 *    initial sync fails has nothing to clean up.
 *  - **Files are `0600` from the moment they exist.** The permissions are passed
 *    as a creation attribute, not applied by a `chmod` afterwards - a
 *    chmod-after leaves a window in which the secret sits at the process umask.
 *    Java's `Files.write` accepts no mode at all, which is how the previous
 *    implementation ended up at `0664`.
 *  - **Writes are staged then atomically renamed.** The staging file is created
 *    with `CREATE_NEW`, so it can never be an attacker-planted symlink, and the
 *    rename replaces any existing target - including one left by an earlier
 *    version with looser permissions - rather than writing through it. A reader
 *    holding the path sees either the old file or the new one, never a partial
 *    one.
 *  - **The filename leaks neither the key nor the value.** Both are SHA-256
 *    hashed; the path ends up in application logs, environment variables and
 *    process listings.
 *  - **A JVM shutdown hook removes the directory** when the application exits
 *    without calling [NexusClient.close]. The hook captures only the directory
 *    path, never the client, so it keeps nothing else alive; it is deregistered
 *    by [close] so a process that creates many clients does not accumulate
 *    hooks. A shutdown hook is the right mechanism here - unlike a signal
 *    handler, it does not suppress the JVM's own response to Ctrl-C.
 */
internal class FileSecretStore(private val log: Logger) {

    private val paths = ConcurrentHashMap<String, String>()
    private val lock = ReentrantLock()
    private val filenameKey =
        SecretKeySpec(ByteArray(HMAC_KEY_BYTES).also { SecureRandom().nextBytes(it) }, HMAC_ALGORITHM)

    private var dir: Path? = null
    private var shutdownHook: Thread? = null
    private var closed = false

    /** The absolute path of the file holding [key], or null when there is none. */
    fun pathFor(key: String): String? = paths[key]

    /**
     * Writes every `type=file` secret in [secrets] and removes the files of keys
     * that are no longer present or were rotated to a new value.
     *
     * A single failing write is logged and skipped rather than aborting the sync:
     * the remaining secrets are still worth materialising, and the next sync
     * retries.
     */
    fun apply(secrets: Map<String, SecretEntry>) {
        lock.withLock {
            if (closed) return
            val fileSecrets = secrets.filterValues { it.type == "file" }
            if (fileSecrets.isEmpty()) {
                removeAllExcept(emptySet())
                return
            }
            val target = directoryLocked() ?: return
            for ((key, entry) in fileSecrets) {
                try {
                    val newPath = write(target, key, entry.value)
                    val previousPath = paths.put(key, newPath)
                    if (previousPath != null && previousPath != newPath) {
                        runCatching { Files.deleteIfExists(Path.of(previousPath)) }
                    }
                } catch (e: IOException) {
                    // No key name beyond the keyed hash, and never the value.
                    log.warn("nexus: could not materialise file secret (key hash {})", shortHash(key), e)
                }
            }
            removeAllExcept(fileSecrets.keys)
        }
    }

    /** Deletes every materialised file, the directory, and the shutdown hook. */
    fun close() {
        val toRemove: Path?
        val hook: Thread?
        lock.withLock {
            if (closed) return
            closed = true
            toRemove = dir
            hook = shutdownHook
            dir = null
            shutdownHook = null
            paths.clear()
        }
        hook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
        toRemove?.let { deleteTree(it, log) }
    }

    private fun removeAllExcept(activeKeys: Set<String>) {
        for (key in paths.keys - activeKeys) {
            paths.remove(key)?.let { path ->
                runCatching { Files.deleteIfExists(Path.of(path)) }
            }
        }
    }

    /** Creates the directory on first use; caller must hold [lock]. */
    private fun directoryLocked(): Path? {
        if (closed) return null
        dir?.let { return it }
        val created = try {
            Files.createTempDirectory("nexus-secrets-", *ownerOnlyDirAttributes())
        } catch (e: IOException) {
            log.warn("nexus: could not create the file-secret directory; getSecretFilePath will not resolve", e)
            return null
        }
        val hook = Thread({ deleteTree(created, log) }, "nexus-file-secrets-cleanup")
        runCatching { Runtime.getRuntime().addShutdownHook(hook) }
            .onSuccess { shutdownHook = hook }
        dir = created
        log.debug("nexus: file-secret directory ready")
        return created
    }

    /**
     * Writes [value] to a `0600` file named after per-client keyed HMACs of key and value,
     * and returns its absolute path.
     *
     * The name is deterministic within this client, so an unchanged secret rewrites the same path
     * and the application's cached path stays valid across syncs, while preventing offline
     * confirmation of low-entropy secret values from the filename.
     */
    private fun write(dir: Path, key: String, value: String): String {
        val target = dir.resolve("nexus-${shortHash(key)}-${shortHash(value)}")
        val attributes = ownerOnlyFileAttributes()
        val staging = Files.createTempFile(dir, "staging-", ".tmp", *attributes)
        try {
            Files.newOutputStream(staging).use { it.write(value.toByteArray(Charsets.UTF_8)) }
            if (attributes.isEmpty()) restrictBestEffort(staging, log)
            Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            runCatching { Files.deleteIfExists(staging) }
            throw e
        }
        return target.toAbsolutePath().toString()
    }

    private fun shortHash(input: String): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM).apply { init(filenameKey) }
        val digest = mac.doFinal(input.toByteArray(Charsets.UTF_8))
        return digest.take(HASH_PREFIX_BYTES).joinToString("") { "%02x".format(it) }
    }

    private companion object {
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val HMAC_KEY_BYTES = 32

        /** 8 bytes of HMAC-SHA256 rendered as 16 hex characters. */
        const val HASH_PREFIX_BYTES = 8

        /**
         * `PosixFilePermissions.asFileAttribute` is only meaningful on a POSIX
         * filesystem; on Windows the attribute list is empty and
         * [restrictBestEffort] narrows the file afterwards instead.
         */
        fun ownerOnlyFileAttributes(): Array<FileAttribute<*>> = posixAttributes(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
        )

        fun ownerOnlyDirAttributes(): Array<FileAttribute<*>> = posixAttributes(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )

        fun posixAttributes(vararg permissions: PosixFilePermission): Array<FileAttribute<*>> =
            if (isPosix) {
                arrayOf(PosixFilePermissions.asFileAttribute(permissions.toSet()))
            } else {
                emptyArray()
            }

        val isPosix: Boolean =
            runCatching { java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix") }
                .getOrDefault(false)

        /** Windows fallback: deny all access except the owner's. */
        fun restrictBestEffort(path: Path, log: Logger) {
            val file = path.toFile()
            runCatching {
                // Every call must run, so the results are collected before the
                // check - a short-circuit would skip later restrictions.
                val applied = listOf(
                    file.setReadable(false, false),
                    file.setWritable(false, false),
                    file.setExecutable(false, false),
                    file.setReadable(true, true),
                    file.setWritable(true, true),
                ).all { it }
                if (!applied) {
                    log.debug("nexus: could not fully restrict file-secret permissions on this filesystem")
                }
            }
        }

        fun deleteTree(root: Path, log: Logger) {
            runCatching {
                if (!Files.exists(root)) return
                Files.walk(root).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { p ->
                        runCatching { Files.deleteIfExists(p) }
                    }
                }
            }.onFailure { log.debug("nexus: file-secret cleanup did not complete", it) }
        }
    }
}
