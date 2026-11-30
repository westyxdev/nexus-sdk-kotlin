package dev.westyx.nexus

import kotlinx.coroutines.CancellationException
import org.slf4j.Logger
import java.time.Instant

/**
 * The single place a [NexusObserver] callback is ever invoked.
 *
 * A consumer callback is arbitrary code running on the SDK's stream coroutine.
 * Left unguarded, one that throws would cancel that coroutine and stop live
 * updates for the rest of the process's life - with nothing written anywhere to
 * say why. Every call therefore goes through [dispatch], which
 *
 *  - **absorbs** the exception so SDK control flow is unaffected, and
 *  - **reports** it through the SDK logger at warn level, naming the callback.
 *
 * Both halves are required by the OpenTelemetry error-handling specification;
 * absorbing without reporting is the failure mode this class exists to prevent.
 *
 * [CancellationException] is rethrown untouched: it is how structured
 * concurrency propagates cancellation, not an observer fault, and swallowing it
 * would make [NexusClient.close] unable to stop the stream.
 *
 * The methods are named `notifyX` rather than `onX` on purpose. It lets
 * `ObserverGuardTest` assert - by plain textual scan, without resolving
 * receivers - that no `onX` hook name appears anywhere in the source outside
 * [NexusObserver] and this file. A guard that can be bypassed silently is a
 * convention; this one is checked by the build.
 */
internal class ObserverDispatch(
    private val delegate: NexusObserver,
    private val log: Logger,
) {
    fun notifyConnected(): Unit = dispatch("onConnected") { delegate.onConnected() }

    fun notifyDisconnected(cause: Throwable?): Unit =
        dispatch("onDisconnected") { delegate.onDisconnected(cause) }

    fun notifyEvent(name: String): Unit = dispatch("onEvent") { delegate.onEvent(name) }

    fun notifyReconnectAttempt(attempt: Int): Unit =
        dispatch("onReconnectAttempt") { delegate.onReconnectAttempt(attempt) }

    fun notifyFallback(reason: String): Unit = dispatch("onFallback") { delegate.onFallback(reason) }

    fun notifyQuarantined(reason: String, expiresAt: Instant): Unit =
        dispatch("onQuarantined") { delegate.onQuarantined(reason, expiresAt) }

    fun notifyBillingOverdue(): Unit = dispatch("onBillingOverdue") { delegate.onBillingOverdue() }

    private inline fun dispatch(callback: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("nexus: observer callback {} threw and was absorbed", callback, e)
        }
    }
}
