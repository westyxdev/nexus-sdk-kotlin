package dev.westyx.nexus.wif

import dev.westyx.nexus.NexusSessionExpiredException
import dev.westyx.nexus.NexusWifNotConfiguredException
import dev.westyx.nexus.SESSION_REFRESH_WINDOW_SECONDS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.Logger
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime

internal const val DEV_TOKEN_ENV = "WESTYX_DEV_TOKEN"
internal const val DEV_CREDENTIALS_FILE = "dev-credentials.json"
internal const val DEV_CONFIG_SUBDIR = "westyx"

/** The only credentials-file version this reader understands. */
private const val DEV_CREDENTIALS_VERSION = 1

/** The credentials file is small and machine-written; anything larger is not ours. */
private const val MAX_DEV_CREDENTIALS_BYTES = 1L * 1024L * 1024L

/**
 * The variable carries no expiry and the SDK does not parse the token to find
 * one - it only forwards it. The backend rejects an expired token with 401, so
 * this window only decides how often the variable is re-read.
 */
private const val DEV_ENV_TOKEN_ASSUMED_TTL_SECONDS = 900L

private const val HTTPS_PORT = 443
private const val HTTP_PORT = 80

/**
 * Go's `os.UserConfigDir()` plus "/westyx", reproduced rule for rule because the
 * CLI is what puts the file there. Go does NOT consult XDG_CONFIG_HOME on macOS.
 */
internal fun defaultWestyxConfigDir(
    env: EnvReader,
    osName: String = System.getProperty("os.name").orEmpty(),
): Path? {
    val lower = osName.lowercase()
    val base = when {
        lower.startsWith("windows") -> env("AppData")
        lower.startsWith("mac") || lower.contains("darwin") ->
            env("HOME")?.let { "$it/Library/Application Support" }
        else -> env("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
            ?: env("HOME")?.let { "$it/.config" }
    }
    return base?.takeIf { it.isNotBlank() }
        ?.let { runCatching { Path.of(it, DEV_CONFIG_SUBDIR) }.getOrNull() }
}

/** `scheme://host:port`, so a trailing slash, case or an explicit :443 cannot cause a miss. */
internal fun normalizeEndpoint(raw: String): String? {
    val uri = runCatching { URI(raw.trim().trimEnd('/')) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase() ?: return null
    val port = if (uri.port != -1) uri.port else if (scheme == "https") HTTPS_PORT else HTTP_PORT
    return "$scheme://$host:$port"
}

@Serializable
private data class DevCredentialsDocument(
    val version: Int = 0,
    val credentials: List<DevCredentialWire> = emptyList(),
)

@Serializable
internal data class DevCredentialWire(
    @SerialName("service_name") val serviceName: String = "",
    val endpoint: String = "",
    val token: String = "",
    @SerialName("expires_at") val expiresAt: String = "",
) {
    override fun toString(): String =
        "DevCredentialWire(serviceName=$serviceName, endpoint=$endpoint, expiresAt=$expiresAt, token=***)"
}

/**
 * Both flags relax a strict serialization default. ignoreUnknownKeys: a field a
 * newer CLI adds must not fail this reader for older SDKs. coerceInputValues: an
 * explicit `"credentials": null` falls back to the empty default rather than
 * throwing.
 */
private val devCredentialsJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}

/** One usable entry from the credentials file. */
internal data class DevCredentialEntry(
    val serviceName: String,
    val endpoint: String,
    val token: String,
    val expiresAt: Instant,
) {
    override fun toString(): String =
        "DevCredentialEntry(serviceName=$serviceName, endpoint=$endpoint, expiresAt=$expiresAt, token=***)"
}

/**
 * Two failure modes, deliberately. Leaked permissions throw - the token is
 * already exposed and a silent skip would hide a one-command fix the developer
 * must see. Every other unusable shape (absent, symlink, oversized, malformed, wrong
 * version) yields an empty list: the file is not this SDK's to repair, and
 * auto-detection has other providers left to try.
 */
private fun readCredentialsFile(path: Path, log: Logger): List<DevCredentialEntry> {
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return emptyList()
    path.parent?.let { requirePrivateParentDir(it) }
    requirePrivateFile(path)

    val bytes = runCatching {
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { stream ->
            stream.readNBytes((MAX_DEV_CREDENTIALS_BYTES + 1).toInt())
        }
    }.getOrNull() ?: return emptyList()
    if (bytes.size.toLong() > MAX_DEV_CREDENTIALS_BYTES) {
        log.debug("nexus: ignoring {} - exceeds {} byte credentials file limit", path, MAX_DEV_CREDENTIALS_BYTES)
        return emptyList()
    }

    val text = bytes.toString(Charsets.UTF_8)
    val document = runCatching { devCredentialsJson.decodeFromString<DevCredentialsDocument>(text) }
        .getOrElse {
            log.debug("nexus: {} could not be decoded - run 'westyx dev setup' to rewrite it", path)
            return emptyList()
        }
    if (document.version != DEV_CREDENTIALS_VERSION) {
        log.debug(
            "nexus: {} is version {}, which this SDK does not read - upgrade the SDK",
            path, document.version,
        )
        return emptyList()
    }

    return document.credentials.mapNotNull { it.toEntry() }
}

/** An unparseable expiry drops the entry rather than being read as "never expires". */
private fun DevCredentialWire.toEntry(): DevCredentialEntry? {
    if (endpoint.isBlank() || token.isBlank()) return null
    val instant = runCatching { OffsetDateTime.parse(expiresAt.trim()).toInstant() }.getOrNull()
        ?: return null
    return DevCredentialEntry(serviceName, endpoint, token, instant)
}

/** The complete non-owner permission set; a leaked file carries any bit in it. */
private val NON_OWNER_PERMISSIONS: Set<PosixFilePermission> = setOf(
    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
    PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE,
)

private val NON_OWNER_WRITE_PERMISSIONS: Set<PosixFilePermission> = setOf(
    PosixFilePermission.GROUP_WRITE,
    PosixFilePermission.OTHERS_WRITE,
)

/**
 * Rejects a credentials file whose parent directory is writable by group or others,
 * preventing local attackers from swapping the file in-place.
 */
private fun requirePrivateParentDir(dir: Path) {
    val view = Files.getFileAttributeView(dir, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) ?: return
    val perms = runCatching { view.readAttributes().permissions() }.getOrNull() ?: return
    val leaked = perms.filter { it in NON_OWNER_WRITE_PERMISSIONS }
    if (leaked.isNotEmpty()) {
        throw NexusWifNotConfiguredException(
            "nexus: \"$dir\" is writable beyond its owner ($leaked). It holds Nexus credentials " +
                "- run: chmod 700 \"$dir\""
        )
    }
}

/**
 * The CLI writes 0600. A session token readable by every local user is refused
 * rather than used. Skipped where the filesystem exposes no POSIX view.
 */
private fun requirePrivateFile(path: Path) {
    val view = Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) ?: return
    val perms = runCatching { view.readAttributes().permissions() }.getOrNull() ?: return
    val leaked = perms.filter { it in NON_OWNER_PERMISSIONS }
    if (leaked.isNotEmpty()) {
        throw NexusWifNotConfiguredException(
            "nexus: \"$path\" is readable beyond its owner ($leaked). It holds a Nexus session " +
                "token - run: chmod 600 \"$path\""
        )
    }
}

/**
 * The environment variable wins and skips the file lookup entirely. Otherwise
 * the entry matching [baseUrl] is used; one already inside the refresh window is
 * skipped, since it would be unusable within the minute.
 */
internal suspend fun findDeveloperSession(
    baseUrl: String,
    env: EnvReader,
    credentialsDir: Path?,
    clock: Clock,
    log: Logger,
): DeveloperSession? {
    // env reads an in-memory map; only the file read below hops to IO.
    env(DEV_TOKEN_ENV)?.trim()?.takeIf { it.isNotEmpty() }?.let { token ->
        log.debug("nexus: developer WIF using \${}", DEV_TOKEN_ENV)
        return DeveloperSession(token, clock.instant().plusSeconds(DEV_ENV_TOKEN_ASSUMED_TTL_SECONDS))
    }

    val dir = credentialsDir ?: defaultWestyxConfigDir(env) ?: return null
    val wanted = normalizeEndpoint(baseUrl) ?: return null
    val usableFrom = clock.instant().plusSeconds(SESSION_REFRESH_WINDOW_SECONDS)

    val entry = withContext(Dispatchers.IO) { readCredentialsFile(dir.resolve(DEV_CREDENTIALS_FILE), log) }
        .filter { normalizeEndpoint(it.endpoint) == wanted }
        .filter { usableFrom.isBefore(it.expiresAt) }
        .maxByOrNull { it.expiresAt }
        ?: return null

    // Diagnostics only - the token is never logged.
    log.debug(
        "nexus: developer WIF credential for service \"{}\" valid until {}",
        entry.serviceName, entry.expiresAt,
    )
    return DeveloperSession(entry.token, entry.expiresAt)
}

/** The explicitly selected `developer` credential. Throws when there is none. */
internal suspend fun requireDeveloperSession(
    baseUrl: String,
    env: EnvReader,
    credentialsDir: Path?,
    clock: Clock,
    log: Logger,
): WifCredentialSource.Session {
    // Resolve once so an absent credential fails at create(), not on first use.
    findDeveloperSession(baseUrl, env, credentialsDir, clock, log)
        ?: throw NexusWifNotConfiguredException(developerNotFoundMessage(baseUrl, env, credentialsDir))
    return WifCredentialSource.Session {
        findDeveloperSession(baseUrl, env, credentialsDir, clock, log)
            ?: throw NexusSessionExpiredException(developerNotFoundMessage(baseUrl, env, credentialsDir))
    }
}

/** The auto-detect step. Returns null so the chain can report what it probed. */
internal suspend fun developerSessionOrNull(
    baseUrl: String,
    env: EnvReader,
    credentialsDir: Path?,
    clock: Clock,
    log: Logger,
): WifCredentialSource.Session? {
    findDeveloperSession(baseUrl, env, credentialsDir, clock, log) ?: return null
    return WifCredentialSource.Session {
        findDeveloperSession(baseUrl, env, credentialsDir, clock, log)
            ?: throw NexusSessionExpiredException(developerNotFoundMessage(baseUrl, env, credentialsDir))
    }
}

private fun developerNotFoundMessage(baseUrl: String, env: EnvReader, credentialsDir: Path?): String {
    val path = (credentialsDir ?: defaultWestyxConfigDir(env))
        ?.resolve(DEV_CREDENTIALS_FILE)?.toString()
        ?: DEV_CREDENTIALS_FILE
    return "nexus: no usable Westyx developer credential for \"$baseUrl\". Run: " +
        "westyx dev setup --service=<your-service> (checked \$$DEV_TOKEN_ENV and $path). " +
        "A developer credential expires; re-running the command issues a new one."
}
