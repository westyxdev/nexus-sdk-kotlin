package dev.westyx.nexus.openfeature

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration

/** What one `evaluate-ab` round trip looks like to the memo. */
internal typealias Evaluate = suspend (
    keys: List<String>,
    userId: String,
    attributes: Map<String, String>,
) -> Map<String, Boolean>

/**
 * Caches `evaluate-ab` results per `(targetingKey, attributes)` pair with O(1) LRU eviction.
 *
 * @param now injectable clock, so the tests can advance time without sleeping.
 */
internal class TargetingMemo(
    private val ttl: Duration,
    private val maxKeys: Int,
    private val addonSuppression: Duration,
    private val now: () -> Long = System::currentTimeMillis,
    private val evaluateDeadlineMs: Long = DEFAULT_EVALUATE_DEADLINE_MS,
) : Closeable {
    private class Entry(val values: Map<String, Boolean>, val expiresAt: Long)

    // Access-order LRU map guarded by ReentrantLock: O(1) lookup, store, and eviction without virtual-thread pinning.
    private val cacheLock = ReentrantLock()
    private val entries = LinkedHashMap<String, Entry>(INITIAL_MAP_CAPACITY, LOAD_FACTOR, true)
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Map<String, Boolean>>>()
    private val fetchScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val closed = AtomicBoolean(false)

    /** Instant until which `evaluate-ab` is not called; null when not suppressed. */
    private val addonMissingUntil = AtomicReference<Long?>(null)

    /** Instant until which a switched-off environment is not called; null when not held. */
    private val environmentHeldUntil = AtomicReference<Long?>(null)

    /** Instant until which a locked service (HTTP 423) is not called; null when not held. */
    private val serviceLockedUntil = AtomicReference<Long?>(null)

    /**
     * Looks a flag up in a live entry for `(targetingKey, attributes)`, or null when absent/expired.
     */
    fun lookup(
        targetingKey: String,
        flagKey: String,
        attributes: Map<String, String> = emptyMap(),
    ): Boolean? {
        val cacheKey = cacheKey(targetingKey, attributes)
        return cacheLock.withLock {
            val entry = entries[cacheKey] ?: return@withLock null
            if (now() > entry.expiresAt) {
                entries.remove(cacheKey)
                return@withLock null
            }
            entry.values[flagKey]
        }
    }

    /**
     * Whether a recent answer reported the AB Testing add-on inactive, so the provider should
     * serve the snapshot without a request.
     */
    fun addonSuppressed(): Boolean {
        val until = addonMissingUntil.get() ?: return false
        return now() < until
    }

    /** Starts a suppression window after an add-on-not-available answer. */
    fun suppressAddon() {
        addonMissingUntil.set(now() + addonSuppression.inWholeMilliseconds)
    }

    /**
     * Clears the suppression. Called on any success - clearing on success rather than only
     * letting the window lapse is what stops the suppression behaving like a latch.
     */
    fun clearAddonSuppression() {
        addonMissingUntil.set(null)
        environmentHeldUntil.set(null)
        serviceLockedUntil.set(null)
    }

    /** Whether a recent answer said the service is locked (HTTP 423), so nothing is sent. */
    fun serviceLockedHeld(): Boolean {
        val until = serviceLockedUntil.get() ?: return false
        return now() < until
    }

    /** Holds targeted evaluations after HTTP 423; true when no active hold was running. */
    fun holdServiceLocked(): Boolean {
        val currentTime = now()
        val prev = serviceLockedUntil.getAndSet(currentTime + addonSuppression.inWholeMilliseconds)
        return prev == null || currentTime >= prev
    }

    /** Whether a recent answer said the environment is switched off, so nothing is sent. */
    fun environmentHeld(): Boolean {
        val until = environmentHeldUntil.get() ?: return false
        return now() < until
    }

    /** Starts a hold after a switched-off-environment answer; true when no active hold was running. */
    fun holdEnvironment(): Boolean {
        val currentTime = now()
        val prev = environmentHeldUntil.getAndSet(currentTime + addonSuppression.inWholeMilliseconds)
        return prev == null || currentTime >= prev
    }

    /** Replaces one `(targetingKey, attributes)` entry, evicting the eldest entry in O(1) when full. */
    fun store(
        targetingKey: String,
        values: Map<String, Boolean>,
        attributes: Map<String, String> = emptyMap(),
    ) {
        val cacheKey = cacheKey(targetingKey, attributes)
        cacheLock.withLock {
            entries[cacheKey] = Entry(values, now() + ttl.inWholeMilliseconds)
            while (entries.size > maxKeys) {
                val eldest = entries.entries.iterator()
                if (!eldest.hasNext()) break
                eldest.next()
                eldest.remove()
            }
        }
    }

    /** Entry count, for the test asserting the memo stays bounded. */
    fun size(): Int = cacheLock.withLock { entries.size }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        fetchScope.cancel()
    }

    /**
     * Runs `evaluate-ab` for one `(targetingKey, attributes)` pair, or awaits the call another caller
     * already started for the same pair. Running the shared work on [fetchScope] isolates individual
     * waiter cancellation from other coalesced callers.
     */
    suspend fun fetchOnce(
        targetingKey: String,
        keys: List<String>,
        attributes: Map<String, String>,
        evaluate: Evaluate,
    ): Map<String, Boolean> {
        if (closed.get()) throw CancellationException("TargetingMemo is closed")
        // An empty snapshot makes no network call and must not clear holds or poison the cache.
        if (keys.isEmpty()) return emptyMap()

        val cacheKey = cacheKey(targetingKey, attributes)
        val fresh = CompletableDeferred<Map<String, Boolean>>()
        val existing = inFlight.putIfAbsent(cacheKey, fresh)
        if (existing != null) return existing.await()

        val job = fetchScope.launch {
            try {
                val values = withTimeout(evaluateDeadlineMs) {
                    evaluateAll(keys, targetingKey, attributes, evaluate)
                }
                clearAddonSuppression()
                store(targetingKey, values, attributes)
                // Remove before completing so waking waiters never re-coalesce onto this deferred.
                inFlight.remove(cacheKey, fresh)
                fresh.complete(values)
            } catch (t: Throwable) {
                inFlight.remove(cacheKey, fresh)
                fresh.completeExceptionally(t)
                if (t is Error) throw t
            } finally {
                inFlight.remove(cacheKey, fresh)
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                inFlight.remove(cacheKey, fresh)
                fresh.completeExceptionally(cause)
            }
        }

        return fresh.await()
    }

    /**
     * Evaluates every key for one user, splitting at the backend's per-call cap.
     *
     * A failure in any chunk fails the whole call. Merging a successful chunk with a missing
     * one would hand back a targeted answer for some flags and a stale one for others inside a
     * single evaluation, while the reason code claimed both were targeted.
     */
    private suspend fun evaluateAll(
        keys: List<String>,
        targetingKey: String,
        attributes: Map<String, String>,
        evaluate: Evaluate,
    ): Map<String, Boolean> {
        if (keys.isEmpty()) return emptyMap()
        if (keys.size <= MAX_KEYS_PER_REQUEST) return evaluate(keys, targetingKey, attributes)

        val merged = LinkedHashMap<String, Boolean>(keys.size)
        keys.chunked(MAX_KEYS_PER_REQUEST).forEach { chunk ->
            merged.putAll(evaluate(chunk, targetingKey, attributes))
        }
        return merged
    }

    internal companion object {
        /** The backend's documented cap for one `evaluate-ab` call. */
        const val MAX_KEYS_PER_REQUEST: Int = 200

        /** Overall deadline across all chunks in a single [fetchOnce] evaluation. */
        const val DEFAULT_EVALUATE_DEADLINE_MS: Long = 30_000L

        private const val INITIAL_MAP_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f

        /**
         * Canonical length-prefixed SHA-256 cache key over `(targetingKey, sorted attributes)`.
         * Every attribute is hashed so two contexts differing in any attribute never share a cache slot.
         */
        fun cacheKey(targetingKey: String, attributes: Map<String, String>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            fun updateLengthPrefixed(bytes: ByteArray) {
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
                digest.update(bytes)
            }
            updateLengthPrefixed(targetingKey.toByteArray(Charsets.UTF_8))
            for (k in attributes.keys.sorted()) {
                updateLengthPrefixed(k.toByteArray(Charsets.UTF_8))
                updateLengthPrefixed((attributes[k] ?: "").toByteArray(Charsets.UTF_8))
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
