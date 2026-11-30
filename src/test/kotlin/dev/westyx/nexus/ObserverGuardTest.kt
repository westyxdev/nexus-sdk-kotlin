package dev.westyx.nexus

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Enforces that every observer callback goes through [ObserverDispatch].
 *
 * A guard nothing prevents you from bypassing is a convention, not a guarantee -
 * so this walks the main source set and fails the build if an `onX` hook name
 * appears anywhere outside the observer interface itself and the dispatcher.
 *
 * The check is deliberately **receiver-blind**: it matches the hook name wherever
 * it occurs rather than resolving which object it was called on. That is simpler
 * and strictly stricter, and it is the reason the dispatcher's own methods are
 * named `notifyX` - a same-named wrapper would have made the check unenforceable.
 */
class ObserverGuardTest {

    private companion object {
        val HOOK_NAMES = listOf(
            "onConnected",
            "onDisconnected",
            "onEvent",
            "onReconnectAttempt",
            "onFallback",
            "onQuarantined",
            "onBillingOverdue",
        )

        /** The interface that declares the hooks, and the one guard that calls them. */
        val ALLOWED_FILES = setOf("NexusObserver.kt", "ObserverDispatch.kt")

        val MAIN_SOURCE_DIR = File("src/main/kotlin")
    }

    @Test
    fun `no source file outside the dispatcher mentions an observer hook name`() {
        val sources = mainSources()
        assertTrue(sources.isNotEmpty(), "found no Kotlin sources under ${MAIN_SOURCE_DIR.path}")

        val violations = mutableListOf<String>()
        for (file in sources) {
            if (file.name in ALLOWED_FILES) continue
            val text = file.readText()
            for (hook in HOOK_NAMES) {
                text.lineSequence().forEachIndexed { index, line ->
                    if (line.contains(hook)) {
                        violations += "${file.path}:${index + 1} mentions \"$hook\": ${line.trim()}"
                    }
                }
            }
        }

        if (violations.isNotEmpty()) {
            fail(
                "Observer hooks must only be invoked through ObserverDispatch, which absorbs and reports a " +
                    "throwing callback. Route these through it (and use its notifyX methods):\n" +
                    violations.joinToString("\n")
            )
        }
    }

    @Test
    fun `the dispatcher covers every hook the interface declares`() {
        val dispatcher = mainSources().single { it.name == "ObserverDispatch.kt" }.readText()
        val missing = HOOK_NAMES.filterNot { dispatcher.contains("delegate.$it(") }
        assertEquals(
            emptyList(), missing,
            "ObserverDispatch does not forward these hooks, so nothing guards them: $missing",
        )
    }

    private fun mainSources(): List<File> =
        MAIN_SOURCE_DIR.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
}
