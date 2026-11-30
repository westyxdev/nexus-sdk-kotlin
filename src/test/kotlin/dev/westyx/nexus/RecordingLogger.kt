package dev.westyx.nexus

import org.slf4j.Marker
import org.slf4j.event.Level
import org.slf4j.helpers.LegacyAbstractLogger
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Collections

/**
 * An SLF4J logger that keeps every record, at every level, for assertions.
 *
 * Built on `LegacyAbstractLogger` so the message pattern and the arguments stay
 * separate. That distinction matters: it is what lets a test prove a value is not
 * merely absent from the formatted message but absent from the arguments too - a
 * secret passed as a parameter would still reach any backend the application
 * binds.
 */
internal class RecordingLogger(private val loggerName: String = "test") : LegacyAbstractLogger() {

    data class Record(
        val level: Level,
        val pattern: String?,
        val arguments: List<Any?>,
        val throwable: Throwable?,
        val threadName: String = Thread.currentThread().name,
    ) {
        /** Everything a backend could render for this record, as one string. */
        fun rendered(): String = buildString {
            append(level.name).append(' ').append(pattern)
            arguments.forEach { append(' ').append(it) }
            throwable?.let { t ->
                val writer = StringWriter()
                t.printStackTrace(PrintWriter(writer))
                append(' ').append(writer.toString())
            }
        }
    }

    val records: MutableList<Record> = Collections.synchronizedList(mutableListOf())

    /** Every record's renderable text, joined - the haystack for leak assertions. */
    fun everything(): String = synchronized(records) { records.joinToString("\n") { it.rendered() } }

    override fun getName(): String = loggerName

    override fun getFullyQualifiedCallerName(): String? = null

    override fun handleNormalizedLoggingCall(
        level: Level?,
        marker: Marker?,
        messagePattern: String?,
        arguments: Array<out Any>?,
        throwable: Throwable?,
    ) {
        records.add(
            Record(
                level = level ?: Level.TRACE,
                pattern = messagePattern,
                arguments = arguments?.toList() ?: emptyList(),
                throwable = throwable,
            )
        )
    }

    // Everything is enabled: the leak test must see the most verbose output the
    // SDK is capable of producing.
    override fun isTraceEnabled(): Boolean = true
    override fun isDebugEnabled(): Boolean = true
    override fun isInfoEnabled(): Boolean = true
    override fun isWarnEnabled(): Boolean = true
    override fun isErrorEnabled(): Boolean = true
}
